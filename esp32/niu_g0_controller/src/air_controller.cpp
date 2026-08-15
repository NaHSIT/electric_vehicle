/**
 * air_controller.cpp
 * 电动车控制系统
 * Air780EG 远程通信控制器（远程命令解析和分块 OTA 升级）
 * @author lql
 * @date 2026.08.05
 *
 * 说明：OTA 仅允许在车辆锁定时开始，并在传输完成后校验 SHA-256 摘要。
 */
#include "air_controller.h"

#include "app_config.h"

#include <esp_system.h>
namespace
{
/** @brief 复制命令并统一转换为大写，便于协议命令不区分大小写。 */
String upperCopy(const String &value)
{
    String result = value;
    result.toUpperCase();
    return result;
}

int hexDigit(char value)
{
    if (value >= '0' && value <= '9') return value - '0';
    if (value >= 'A' && value <= 'F') return value - 'A' + 10;
    if (value >= 'a' && value <= 'f') return value - 'a' + 10;
    return -1;
}
}

/**
 * 初始化 M100 硬件接口。
 * 1. 把 DTR 配置为输出，把 RDY 配置为输入。
 * 2. 让 DTR 处于正常工作电平；RST 按硬件方案保持不接。
 * 3. 清理 UART1，并设置 115200/8N1 与较大的接收缓冲区。
 * 4. 初始化 OTA 的 SHA-256 上下文。
 * 5. 记录 UART 和 RDY 初始状态，供 STATUS 上报使用。
 */
void AirController::preparePins()
{
    // DTR 高电平表示正常工作。
    pinMode(AppConfig::AirDtrPin, OUTPUT);
    digitalWrite(AppConfig::AirDtrPin, HIGH);
    pinMode(AppConfig::AirRdyPin, INPUT);
}

void AirController::begin()
{
    preparePins();
    serial_.end();
    serial_.setRxBufferSize(1024);
    serial_.begin(115200, SERIAL_8N1, AppConfig::AirRxPin, AppConfig::AirTxPin);
    serial_.setTimeout(0);
    mbedtls_sha256_init(&otaSha256_);
    serial_.println("UART1_READY");
    uartReady_ = true;
    moduleReady_ = digitalRead(AppConfig::AirRdyPin) == HIGH;
}

bool AirController::uartReady() const
{
    return uartReady_;
}

bool AirController::moduleReady() const
{
    return moduleReady_ && digitalRead(AppConfig::AirRdyPin) == HIGH;
}

/**
 * @brief 轮询 Air780EG 串口并推进普通命令或 OTA 状态机
 * @note 函数不阻塞主循环，传输超时会自动终止升级
 */
/**
 * 非阻塞轮询 M100 UART。
 * 普通模式按 CR/LF 组装文本行；OTA 模式按已声明的长度接收二进制块。
 * 不使用 readString()，避免因为等待换行而阻塞 BLE 和车辆状态机。
 */
void AirController::update()
{
    moduleReady_ = digitalRead(AppConfig::AirRdyPin) == HIGH;
    // 普通模式按行解析命令；OTA 模式切换到“行头 + 固定长度二进制块”协议。
    if (otaActive_)
    {
        processOtaInput();
        if (millis() - otaLastActivityMs_ > AppConfig::OtaTransferTimeoutMs)
        {
            failOta("TIMEOUT");
        }
        return;
    }

    while (serial_.available() > 0)
    {
        const char character = static_cast<char>(serial_.read());
        if (AppConfig::UartDiagnosticEcho)
        {
            serial_.write(static_cast<uint8_t>(character));
        }
        if (character == '\r' || character == '\n')
        {
            lineBuffer_.trim();
            if (lineBuffer_.length() > 0)
            {
                const String completeLine = lineBuffer_;
                lineBuffer_ = String();
                // 每轮最多投递一条车辆命令，避免单槽命令队列被同一 TCP 包的后续行覆盖。
                parseLine(completeLine);
                return;
            }
            lineBuffer_ = String();
        }
        else if (character >= 32 && character <= 126)
        {
            if (lineBuffer_.length() < 256) lineBuffer_ += character;
            else lineBuffer_ = String();
        }
        else
        {
            // M100 heartbeat may be a binary 0x00. Never let binary noise
            // contaminate the next text command.
            lineBuffer_ = String();
        }
    }
}

/** @brief 根据车辆锁定状态设置 OTA 权限，车辆解锁时立即终止升级。 */
void AirController::setOtaAllowed(bool allowed)
{
    otaAllowed_ = allowed;
    if (otaActive_ && !allowed) failOta("LOCK_REQUIRED");
}

/** @brief 返回 OTA 是否正在传输，供 BLE 模块阻止解锁操作。 */
bool AirController::isOtaActive() const
{
    return otaActive_;
}

/** @brief 解析一行远程命令，并把车辆命令放入待处理队列。 */
/**
 * 解析一条完整的普通模式命令。
 * 命令比较统一转为大写，但 OTA_BEGIN 的原始内容仍传给 beginOta()，
 * 这样版本号和 SHA-256 字符串可以保持原样；成功的车辆命令只进入队列。
 */
void AirController::parseLine(const String &line)
{
    const String command = upperCopy(line);
    if (command.startsWith("OTA_BEGIN ")) beginOta(line);
    else if (command == "OTA_CANCEL")
    {
        if (otaActive_) failOta("CANCELLED");
        else serial_.println("OTA_FAIL NOT_ACTIVE");
    }
    else if (command == "UNLOCK" || command == "REMOTE_UNLOCK") queueCommand(AirCommandType::RemoteUnlock);
    else if (command == "LOCK" || command == "REMOTE_LOCK") queueCommand(AirCommandType::RemoteLock);
    else if (command == "ALARM_ON") queueCommand(AirCommandType::AlarmOn);
    else if (command == "ALARM_OFF") queueCommand(AirCommandType::AlarmOff);
    else if (command == "STATE") queueCommand(AirCommandType::State);
}

/**
 * @brief 校验 OTA_BEGIN 元数据并开始固件写入
 * @param  line OTA_BEGIN 命令行，包含版本、大小和 SHA-256
 * @retval 无
 */
/**
 * 解析 OTA_BEGIN 并打开 OTA 写入。
 * 依次校验锁定权限、版本号、镜像大小和 SHA-256；全部合法后才调用
 * Update.begin()，防止错误命令提前破坏当前固件分区。
 */
void AirController::beginOta(const String &line)
{
    // 校验升级权限和元数据后再打开 OTA 分区，避免锁定状态被远程刷写。
    if (!otaAllowed_)
    {
        serial_.println("OTA_FAIL LOCK_REQUIRED");
        return;
    }

    const int firstSpace = line.indexOf(' ');
    const int secondSpace = line.indexOf(' ', firstSpace + 1);
    const int thirdSpace = line.indexOf(' ', secondSpace + 1);
    if (firstSpace < 0 || secondSpace < 0 || thirdSpace < 0)
    {
        serial_.println("OTA_FAIL BAD_HEADER");
        return;
    }

    const String version = line.substring(firstSpace + 1, secondSpace);
    const String sizeText = line.substring(secondSpace + 1, thirdSpace);
    String sha256 = line.substring(thirdSpace + 1);
    sha256.trim();
    const unsigned long imageSize = sizeText.toInt();
    if (version.length() == 0 || version.length() > 32 || imageSize == 0 ||
        imageSize > AppConfig::OtaMaxImageBytes || !isHexSha256(sha256))
    {
        serial_.println("OTA_FAIL BAD_METADATA");
        return;
    }
    if (!Update.begin(imageSize, U_FLASH))
    {
        serial_.println("OTA_FAIL NO_PARTITION");
        return;
    }

    otaVersion_ = version;
    otaExpectedSha256_ = sha256;
    otaExpectedBytes_ = imageSize;
    otaReceivedBytes_ = 0;
    otaChunkRemaining_ = 0;
    otaHexMode_ = true;
    otaActive_ = true;
    otaLastActivityMs_ = millis();
    mbedtls_sha256_free(&otaSha256_);
    mbedtls_sha256_init(&otaSha256_);
    mbedtls_sha256_starts_ret(&otaSha256_, 0);
    // 新协议只传输 ASCII，避免 M100 透明模式中的二进制转义/缓冲边界破坏固件流。
    serial_.printf("OTA_READY 256 HEX\n");
    Serial.printf("OTA START version=%s size=%lu\n", otaVersion_.c_str(), imageSize);
}

/**
 * 接收 OTA 数据流。
 * 当 otaChunkRemaining_ 大于0时按二进制读取；否则按文本读取下一条
 * OTA_CHUNK 行。每次写入后同时更新接收字节数和 SHA-256，并发送 ACK。
 */
void AirController::processOtaInput()
{
    // 新协议完全按文本行接收，服务器把固件内容编码为十六进制 ASCII。
    if (otaHexMode_)
    {
        while (serial_.available() > 0)
        {
            const char character = static_cast<char>(serial_.read());
            otaLastActivityMs_ = millis();
            if (character == '\n')
            {
                lineBuffer_.trim();
                if (lineBuffer_.length() > 0) processOtaHexLine(lineBuffer_);
                lineBuffer_ = String();
            }
            else if (character != '\r' && character >= 32 && character <= 126 && lineBuffer_.length() < 1024)
            {
                lineBuffer_ += character;
            }
            else if (character < 32 || character > 126)
            {
                failOta("BAD_TEXT");
                return;
            }
        }
        return;
    }
    // OTA 传输过程中逐块写入闪存，同时计算 SHA-256 摘要并返回分块确认响应。
    uint8_t buffer[256];
    while (serial_.available() > 0)
    {
        if (otaChunkRemaining_ > 0)
        {
            const size_t count = min(static_cast<size_t>(serial_.available()), min(otaChunkRemaining_, sizeof(buffer)));
            const size_t readCount = serial_.readBytes(buffer, count);
            if (readCount == 0) return;
            if (Update.write(buffer, readCount) != readCount)
            {
                failOta("FLASH_WRITE");
                return;
            }
            mbedtls_sha256_update_ret(&otaSha256_, buffer, readCount);
            otaReceivedBytes_ += readCount;
            otaChunkRemaining_ -= readCount;
            otaLastActivityMs_ = millis();
            if (otaChunkRemaining_ == 0)
            {
                serial_.printf("OTA_ACK %u\n", static_cast<unsigned>(otaReceivedBytes_));
                if (otaReceivedBytes_ == otaExpectedBytes_)
                {
                    finishOta();
                    return;
                }
            }
            continue;
        }

        const char character = static_cast<char>(serial_.read());
        otaLastActivityMs_ = millis();
        if (character == '\n')
        {
            lineBuffer_.trim();
            if (lineBuffer_.length() > 0) processOtaLine(lineBuffer_);
            lineBuffer_ = String();
        }
        else if (character != '\r' && lineBuffer_.length() < 128) lineBuffer_ += character;
    }
}

/** @brief 解析 OTA 数据块头，校验长度后等待接收对应二进制数据。 */
/**
 * 解析 OTA_CHUNK 行并设置下一段二进制数据的长度。
 * 长度不能为0、不能超过单块上限，也不能超过镜像剩余长度。
 */
void AirController::processOtaHexLine(const String &line)
{
    const String command = upperCopy(line);
    if (command == "OTA_CANCEL")
    {
        failOta("CANCELLED");
        return;
    }
    if (!command.startsWith("OTA_CHUNK_HEX "))
    {
        failOta("EXPECTED_HEX_CHUNK");
        return;
    }

    const int firstSpace = command.indexOf(' ');
    const int secondSpace = command.indexOf(' ', firstSpace + 1);
    if (firstSpace < 0 || secondSpace < 0)
    {
        failOta("BAD_HEX_CHUNK");
        return;
    }
    const size_t chunkSize = static_cast<size_t>(command.substring(firstSpace + 1, secondSpace).toInt());
    const String hex = command.substring(secondSpace + 1);
    if (chunkSize == 0 || chunkSize > 256 || chunkSize > otaExpectedBytes_ - otaReceivedBytes_ || hex.length() != chunkSize * 2)
    {
        failOta("BAD_HEX_CHUNK");
        return;
    }

    uint8_t buffer[256];
    for (size_t index = 0; index < chunkSize; ++index)
    {
        const int high = hexDigit(hex[index * 2]);
        const int low = hexDigit(hex[index * 2 + 1]);
        if (high < 0 || low < 0)
        {
            failOta("BAD_HEX_DATA");
            return;
        }
        buffer[index] = static_cast<uint8_t>((high << 4) | low);
    }
    if (Update.write(buffer, chunkSize) != chunkSize)
    {
        failOta("FLASH_WRITE");
        return;
    }
    mbedtls_sha256_update_ret(&otaSha256_, buffer, chunkSize);
    otaReceivedBytes_ += chunkSize;
    serial_.printf("OTA_ACK %u\n", static_cast<unsigned>(otaReceivedBytes_));
    if (otaReceivedBytes_ == otaExpectedBytes_) finishOta();
}

void AirController::processOtaLine(const String &line)
{
    const String command = upperCopy(line);
    if (command == "OTA_CANCEL")
    {
        failOta("CANCELLED");
        return;
    }
    if (!command.startsWith("OTA_CHUNK "))
    {
        failOta("EXPECTED_CHUNK");
        return;
    }

    const unsigned long chunkSize = command.substring(10).toInt();
    if (chunkSize == 0 || chunkSize > AppConfig::OtaMaxChunkBytes ||
        chunkSize > otaExpectedBytes_ - otaReceivedBytes_)
    {
        failOta("BAD_CHUNK");
        return;
    }
    otaChunkRemaining_ = chunkSize;
}

/**
 * 完成 OTA 并验证镜像。
 * 先结束 SHA-256 计算，再与 OTA_BEGIN 中的摘要比较；只有摘要正确且
 * Update.end(true) 成功时才提交分区并重启，否则进入统一失败处理。
 */
void AirController::finishOta()
{
    // 收齐固件后校验摘要；只有摘要正确才提交分区并重启进入新固件。
    uint8_t digest[32];
    mbedtls_sha256_finish_ret(&otaSha256_, digest);
    String actualSha256;
    actualSha256.reserve(64);
    for (uint8_t byte : digest)
    {
        char hex[3];
        snprintf(hex, sizeof(hex), "%02x", byte);
        actualSha256 += hex;
    }

    if (!actualSha256.equalsIgnoreCase(otaExpectedSha256_) || !Update.end(true))
    {
        failOta("CHECKSUM");
        return;
    }

    otaActive_ = false;
    otaHexMode_ = false;
    mbedtls_sha256_free(&otaSha256_);
    serial_.printf("OTA_OK %s\n", otaVersion_.c_str());
    // 等待 UART 硬件发送完最终确认，避免 ESP32 立即重启导致服务器永远停在“校验中”。
    serial_.flush();
    Serial.printf("OTA COMPLETE version=%s, restarting\n", otaVersion_.c_str());
    delay(250);
    esp_restart();
}

/**
 * 统一处理 OTA 失败。
 * 终止闪存写入、清空接收状态、释放摘要上下文，并向 M100 返回原因，
 * 让下一次普通命令可以从干净状态重新开始。
 */
void AirController::failOta(const char *reason)
{
    // 任一协议或写入错误都中止当前固件写入，并清空 OTA 上下文，等待下一次安全尝试。
    if (otaActive_) Update.abort();
    otaActive_ = false;
    otaHexMode_ = false;
    otaChunkRemaining_ = 0;
    lineBuffer_ = String();
    mbedtls_sha256_free(&otaSha256_);
    serial_.printf("OTA_FAIL %s\n", reason);
    Serial.printf("OTA FAILED: %s\n", reason);
}

/** @brief 检查字符串是否为 64 位十六进制 SHA-256 摘要。 */
bool AirController::isHexSha256(const String &value) const
{
    if (value.length() != 64) return false;
    for (size_t index = 0; index < value.length(); ++index)
    {
        const char character = value[index];
        const bool isHex = (character >= '0' && character <= '9') ||
                           (character >= 'a' && character <= 'f') ||
                           (character >= 'A' && character <= 'F');
        if (!isHex) return false;
    }
    return true;
}

/** @brief 取出一条待处理远程命令，取出后立即清空队列标志。 */
bool AirController::takeCommand(AirCommand &command)
{
    if (pendingCommand_ == AirCommandType::None) return false;
    command.type = pendingCommand_;
    pendingCommand_ = AirCommandType::None;
    return true;
}

/**
 * 向 M100 发送一行透传文本。
 * 文本协议以换行作为一条消息的边界，调用者只需传入不带换行的内容。
 */
void AirController::sendStatus(const char *stateText)
{
    serial_.println(stateText);
}

void AirController::queueCommand(AirCommandType type)
{
    pendingCommand_ = type;
}
