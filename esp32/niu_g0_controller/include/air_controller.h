#pragma once

#include <Arduino.h>
#include <Update.h>
#include <mbedtls/sha256.h>

/**
 * M100 4G/定位模块控制器。
 *
 * 本类只负责三件事：
 * 1. 维护 UART1，接收 M100 的文本行并解析远程命令；
 * 2. 管理 M100 的 DTR、RDY 辅助管脚；RST 不连接；
 * 3. 管理 ESP32 OTA 分块写入和 SHA-256 校验。
 *
 * 本类不直接操作车辆电源、蜂鸣器或继电器。解析成功后只把命令放入
 * pendingCommand_，由 main.cpp 取出后交给 VehicleState 执行。
 */
enum class AirCommandType
{
    None,
    RemoteUnlock,
    RemoteLock,
    AlarmOn,
    AlarmOff,
    State
};

struct AirCommand
{
    AirCommandType type = AirCommandType::None;
};

class AirController
{
public:
    void preparePins();
    // 配置 GPIO、启动 UART1，并建立 OTA 校验上下文。
    void begin();

    // 非阻塞轮询 UART；普通模式解析文本，OTA 模式接收二进制块。
    void update();

    // 根据车辆锁定状态打开或关闭 OTA 权限。
    void setOtaAllowed(bool allowed);
    bool isOtaActive() const;

    // 取出一条待执行的远程命令；取出后命令槽自动清空。
    bool takeCommand(AirCommand &command);

    // 通过 M100 UART 向服务器发送透传文本。
    void sendStatus(const char *stateText);

    // 查询 UART 是否已初始化，以及 M100 RDY 是否为高电平。
    bool uartReady() const;
    bool moduleReady() const;

private:
    void parseLine(const String &line);
    void queueCommand(AirCommandType type);
    void beginOta(const String &line);
    void processOtaInput();
    void processOtaLine(const String &line);
    void processOtaHexLine(const String &line);
    void finishOta();
    void failOta(const char *reason);
    bool isHexSha256(const String &value) const;

    // 使用 ESP32 的 UART1，GPIO 映射在 app_config.h 统一定义。
    HardwareSerial &serial_ = Serial1;

    // 远程命令采用单槽队列；main.cpp 每轮循环尽快消费它。
    AirCommandType pendingCommand_ = AirCommandType::None;
    String lineBuffer_;

    // OTA 元数据、当前分块进度和安全校验状态。
    String otaVersion_;
    String otaExpectedSha256_;
    size_t otaExpectedBytes_ = 0;
    size_t otaReceivedBytes_ = 0;
    size_t otaChunkRemaining_ = 0;
    bool otaActive_ = false;
    bool otaHexMode_ = false;
    bool otaAllowed_ = false;
    bool uartReady_ = false;
    bool moduleReady_ = false;
    unsigned long otaLastActivityMs_ = 0;
    mbedtls_sha256_context otaSha256_;
};
