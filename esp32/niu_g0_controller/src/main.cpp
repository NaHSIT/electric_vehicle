/**
 * ESP32-S3 车辆控制器主调度文件。
 *
 * 本文件只负责“调度”，不负责实现 BLE、M100 UART 或车辆 GPIO 的细节。
 * 每个功能模块在自己的类中维护状态，主循环按照固定顺序轮询并分发事件：
 *
 *   BLE 输入 -> BleController -> BLE 命令队列 ┐
 *                                             ├-> VehicleState -> 执行器 GPIO
 *   M100 UART -> AirController -> 4G 命令队列 ┘
 *
 * 这样做的好处是：
 * 1. 手机通过 BLE 和服务器通过 4G 可以复用同一个车辆状态机；
 * 2. 通信模块不能直接改车辆 GPIO，避免状态互相覆盖；
 * 3. 所有 update() 都是非阻塞轮询，BLE、UART 和蜂鸣器可以同时响应。
 */
#include <Arduino.h>
#include <esp_ota_ops.h>

#include "air_controller.h"
#include "ble_controller.h"
#include "status_led.h"
#include "vehicle_state.h"
#include "wifi_ota_controller.h"

// 全局模块对象：对象之间的依赖关系由构造函数参数表达。
StatusLed statusLed;
VehicleState vehicle(statusLed);
BleController ble;
AirController air;
WifiOtaController wifiOta;

// 下次硬件状态上报的绝对时间戳；0表示设备刚启动、需要立即上报。
static unsigned long nextHardwareStatusMs = 0;

/**
 * 生成并发送硬件健康状态。
 *
 * 逐步流程：
 * 1. 读取当前毫秒计时器，避免使用阻塞式定时器；
 * 2. 判断是否到达下一次上报时间；
 * 3. 从各模块读取只读状态，拼装成稳定的键值文本；
 * 4. 通过 M100 UART 发送，服务器再解析 STATUS 字段。
 */
static void publishHardwareStatus(bool force = false)
{
    // 获取本轮循环的时间，所有状态和 uptime 都使用同一时间点。
    const unsigned long now = millis();

    // 如果尚未到达预定时间，直接返回，不阻塞主循环。
    if (!force && nextHardwareStatusMs != 0 &&
        static_cast<long>(now - nextHardwareStatusMs) < 0)
    {
        return;
    }

    // 设置下一次上报时间为当前时间之后15秒。
    nextHardwareStatusMs = now + 15000UL;

    // 预留足够空间，避免状态字段拼接时截断。
    char status[240];

    // 只读取状态，不在这里修改任何硬件。
    snprintf(
        status,
        sizeof(status),
        "STATUS,firmware=%s,mode=%s,ble=%u,air=%u,rdy=%u,power=%u,small_buzzer=%u,large_relay=%u,find=%u,ota=%u,uptime=%lu",
        AppConfig::FirmwareVersion,
        vehicle.modeText(),
        ble.isConnected() ? 1U : 0U,
        air.uartReady() ? 1U : 0U,
        air.moduleReady() ? 1U : 0U,
        vehicle.vehiclePowerOn() ? 1U : 0U,
        vehicle.smallBuzzerOn() ? 1U : 0U,
        vehicle.largeAlarmOn() ? 1U : 0U,
        vehicle.largeAlarmOn() ? 1U : 0U,
        (air.isOtaActive() || wifiOta.isActive()) ? 1U : 0U,
        now / 1000UL);

    // 通过 M100 发送到服务器；AirController 只负责串口发送。
    air.sendStatus(status);
}

/**
 * 消费 BLE 连接、认证和断开事件。
 *
 * 断开事件不会自动锁车，因为“连接断开”不是用户明确发送的 LOCK 命令。
 * 这样可以避免手机切后台、蓝牙瞬断时车辆突然断电。
 */
static void processBleEvents()
{
    // 定义一个事件变量，takeEvent() 每次最多取出一个待处理事件。
    BleEvent event;

    // 持续消费队列，直到队列为空。
    while (ble.takeEvent(event))
    {
        // 根据事件类型执行对应的业务动作。
        switch (event)
        {
        case BleEvent::Authenticated:
            // 只有首次配对时才从“未配对锁定”转为“已配对锁定”。
            if (vehicle.mode() == VehicleMode::LockedUnpaired)
            {
                vehicle.setLockedPaired();
                publishHardwareStatus(true);
            }

            // 把当前车辆状态通知给 BLE 手机。
            ble.publishState(vehicle.modeText());
            break;

        case BleEvent::AuthenticationFailed:
        case BleEvent::Disconnected:
            // 蓝牙断开不等同于锁车，保留显式命令产生的车辆状态。
            Serial.println("BLE LINK LOST: KEEPING EXPLICIT VEHICLE STATE");
            break;

        case BleEvent::None:
            // None 是保护性枚举值，不执行任何操作。
            break;
        }
    }
}

/**
 * 消费 BLE 命令。
 *
 * BLE 控制器只解析协议并产生命令，本函数才把命令转换成车辆状态变化。
 */
static void processBleCommands()
{
    // 每次从 BLE 队列中取出一条命令。
    BleCommand command;

    // 队列为空时结束本轮处理。
    while (ble.takeCommand(command))
    {
        // 根据命令类型执行白名单内的业务动作。
        switch (command.type)
        {
        case BleCommandType::Lock:
            // 显式 LOCK 才能锁车，并通知手机当前状态。
            vehicle.setLockedPaired();
            ble.publishState(vehicle.modeText());
            publishHardwareStatus(true);
            break;

        case BleCommandType::Unlock:
            // OTA 写入过程中禁止解锁，避免升级中断造成风险。
            if (air.isOtaActive())
            {
                ble.publishState("OTA_IN_PROGRESS");
                break;
            }

            // 认证后的 BLE 用户成为当前车辆控制者。
            vehicle.setBleOwner();
            ble.publishState(vehicle.modeText());
            publishHardwareStatus(true);
            break;

        case BleCommandType::State:
            if (wifiOta.isConnected())
            {
                const String wifiState = String("WIFI_IP:") + wifiOta.ipAddress();
                ble.publishState(wifiState.c_str());
                break;
            }
            // 只查询状态，不修改车辆。
            ble.publishState(vehicle.modeText());
            break;

        case BleCommandType::SetName:
            // 设备名只允许在锁定状态修改，避免行驶中改变身份。
            if (vehicle.mode() == VehicleMode::LockedUnpaired ||
                vehicle.mode() == VehicleMode::LockedPaired)
            {
                ble.setDeviceName(command.value);
            }
            else
            {
                ble.publishState("LOCK_REQUIRED");
            }
            break;

        case BleCommandType::SetPasskey:
            // 配对密码只允许在锁定状态修改。
            if (vehicle.mode() == VehicleMode::LockedUnpaired ||
                vehicle.mode() == VehicleMode::LockedPaired)
            {
                // 格式错误时由 BLE 控制器返回 false，再反馈给手机。
                if (!ble.setPasskey(command.value))
                {
                    ble.publishState("INVALID_PASSKEY");
                }
            }
            else
            {
                ble.publishState("LOCK_REQUIRED");
            }
            break;

        case BleCommandType::ConfigureWifi:
            if (wifiOta.configureHex(command.value)) ble.publishState("WIFI_CONNECTING");
            else ble.publishState("WIFI_CONFIG_FAILED");
            break;

        case BleCommandType::DisconnectWifi:
            wifiOta.stop();
            ble.publishState("WIFI_OFF");
            break;

        case BleCommandType::None:
            // None 是保护性枚举值，不执行任何操作。
            break;
        }
    }
}

/**
 * 消费 M100 通过 UART 传入的远程命令。
 *
 * AirController 只负责把文本转换成 AirCommand；这里负责把命令交给
 * VehicleState，从而确保所有蜂鸣器、继电器和电源动作走同一条路径。
 */
static void processAirCommands()
{
    // 定义一条待处理的 4G 命令。
    AirCommand command;

    // 持续消费直到 AirController 队列为空。
    while (air.takeCommand(command))
    {
        // 根据服务器下发的命令执行车辆动作。
        switch (command.type)
        {
        case AirCommandType::RemoteUnlock:
            // 4G 解锁进入远程借用状态，并启动租借超时。
            if (air.isOtaActive())
            {
                // 升级期间绝不允许车辆上电；先安全终止升级，本次解锁指令不执行。
                air.setOtaAllowed(false);
                publishHardwareStatus(true);
                break;
            }
            vehicle.setRemoteBorrow();
            publishHardwareStatus(true);
            break;

        case AirCommandType::RemoteLock:
            // 4G 锁车进入已配对锁定状态。
            vehicle.setLocked();
            publishHardwareStatus(true);
            break;

            // 有 BLE 连接时使用小蜂鸣器节奏寻车，否则使用大蜂鸣器。
        case AirCommandType::AlarmOn:
            // 4G 远程找车固定开启大蜂鸣器继电器。
            vehicle.startLargeAlarm();
            publishHardwareStatus(true);
            break;

        case AirCommandType::AlarmOff:
            // 关闭两种报警输出，保证继电器和有源蜂鸣器都回到安全状态。
            vehicle.stopLargeAlarm();
            publishHardwareStatus(true);
            break;

        case AirCommandType::State:
            // 返回当前车辆模式，不改变任何输出。
            publishHardwareStatus(true);
            break;

        case AirCommandType::None:
            // None 是保护性枚举值，不执行任何操作。
            break;
        }
    }
}

/**
 * Arduino 初始化入口。
 * 初始化顺序固定为：串口日志 -> 状态灯 -> 车辆状态 -> BLE -> M100。
 */
void setup()
{
    air.preparePins();

    // USB 调试串口只输出 ESP32 本地日志，不与 M100 UART1 混用。
    Serial.begin(115200);

    // 等待 USB CDC 稳定，避免上电日志完全丢失。
    delay(300);

    // 输出固件启动标记，便于串口助手确认当前运行的是新固件。
    Serial.println();
    Serial.println("NIU G0 CONTROLLER START");

    // 初始化板载状态灯。
    statusLed.begin();

    // 初始化车辆 GPIO，并进入安全锁定状态。
    vehicle.begin();

    // 启动 BLE 广播和安全认证。
    ble.begin();

    // 启动 M100 UART、DTR 和 RDY 管脚；RST 保持不接。
    air.begin();
    wifiOta.setStatusLed(&statusLed);
    wifiOta.begin();

    // OTA 首次启动成功后标记当前分区有效，避免回滚到旧固件。
    const esp_err_t rollbackResult = esp_ota_mark_app_valid_cancel_rollback();
    if (rollbackResult == ESP_OK)
    {
        Serial.println("OTA BOOT VALIDATED");
    }
}

/**
 * Arduino 主循环。
 * 每轮只进行短时间轮询；不要在这里增加长 delay 或阻塞式串口等待。
 */
void loop()
{
    static bool otaIndicatorWasActive = false;
    static String lastWifiIp;
    // 先刷新 OTA 权限，再处理远程命令，避免首次升级命令到达时仍使用默认的禁止状态。
    const VehicleMode mode = vehicle.mode();
    air.setOtaAllowed(
        mode == VehicleMode::LockedUnpaired ||
        mode == VehicleMode::LockedPaired);
    wifiOta.setAllowed(
        mode == VehicleMode::LockedUnpaired ||
        mode == VehicleMode::LockedPaired);

    // 处理 BLE 底层输入，产生事件和命令队列。
    ble.update();

    // 读取 M100 UART；OTA 时自动切换为二进制分块接收模式。
    air.update();
    wifiOta.update();
    const String wifiIp = wifiOta.ipAddress();
    if (wifiIp != lastWifiIp)
    {
        lastWifiIp = wifiIp;
        if (wifiIp.length() > 0)
        {
            const String state = String("WIFI_IP:") + wifiIp;
            ble.publishState(state.c_str());
        }
    }

    // 按固定顺序消费通信事件和命令。
    processBleEvents();
    processBleCommands();
    processAirCommands();

    // 推进车辆状态机，包括蜂鸣器节奏和超时保护。
    vehicle.update();
    if (air.isOtaActive() || wifiOta.isActive())
    {
        statusLed.startOtaFastBlink();
        statusLed.updateOtaFastBlink();
        otaIndicatorWasActive = true;
    }
    else if (otaIndicatorWasActive)
    {
        statusLed.stopOtaFastBlink();
        otaIndicatorWasActive = false;
        // OTA 失败时不会重启，需要立即恢复当前车辆状态的灯效。
        switch (vehicle.mode())
        {
        case VehicleMode::LockedUnpaired:
            statusLed.showLocked();
            break;
        case VehicleMode::LockedPaired:
            statusLed.showLockedSteady();
            break;
        case VehicleMode::BleOwner:
            statusLed.showBleOwner();
            break;
        case VehicleMode::RemoteBorrow:
            statusLed.showRemoteBorrow();
            break;
        }
    }

    // 每15秒上传一次硬件状态。
    publishHardwareStatus();

    // 给 BLE、UART 和其他任务留出调度时间；10ms不会影响正常响应。
    delay(10);
}
