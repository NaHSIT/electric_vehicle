#include "vehicle_state.h"

#include "app_config.h"

namespace
{
constexpr unsigned long SmallBuzzerBeepMs = 250;
constexpr unsigned long LockBuzzerBeepMs = 150;
}

VehicleState::VehicleState(StatusLed &statusLed)
    : statusLed_(statusLed)
{
}

/**
 * 初始化车辆执行器。
 * 1. 配置车辆电源、小蜂鸣器和大蜂鸣器继电器为输出。
 * 2. 先关闭车辆电源和所有声音输出，避免上电误动作。
 * 3. 小蜂鸣器低电平触发，所以 HIGH 表示静音。
 * 4. 进入 LockedUnpaired，但抑制初始状态产生锁车提示音。
 */
void VehicleState::begin()
{
    pinMode(AppConfig::VehiclePowerPin, OUTPUT);
    pinMode(AppConfig::SmallBuzzerPin, OUTPUT);
    pinMode(AppConfig::LargeBuzzerRelayPin, OUTPUT);

    digitalWrite(AppConfig::VehiclePowerPin, LOW);
    // The small buzzer is active-low, so HIGH means silent.
    digitalWrite(AppConfig::SmallBuzzerPin, HIGH);
    digitalWrite(AppConfig::LargeBuzzerRelayPin, LOW);

    // Initial lock state must not generate a lock notification.
    setLockedUnpaired();
}

/**
 * 推进所有基于时间的车辆动作。
 * 该函数每轮只做到期判断和 GPIO 翻转，不等待蜂鸣器完成；因此 BLE、4G
 * UART 和车辆提示音可以并行运行。所有时间比较使用有符号差值，兼容
 * millis() 溢出后的正常运行。
 */
void VehicleState::update()
{
    statusLed_.updateLockedBlink();

    const unsigned long now = millis();

    if (smallBuzzerRemainingBeeps_ != 0 &&
        smallBuzzerNextMs_ != 0 &&
        static_cast<long>(now - smallBuzzerNextMs_) >= 0)
    {
        if (smallBuzzerActive_)
        {
            // 结束当前提示音（解锁250ms，锁车150ms）。
            digitalWrite(AppConfig::SmallBuzzerPin, HIGH);
            smallBuzzerActive_ = false;
            --smallBuzzerRemainingBeeps_;
        }
        else
        {
            // 按与当前提示音相同的间隔开始下一声。
            digitalWrite(AppConfig::SmallBuzzerPin, LOW);
            smallBuzzerActive_ = true;
        }

        smallBuzzerNextMs_ = smallBuzzerRemainingBeeps_ == 0
            ? 0
            : now + smallBuzzerBeepMs_;
    }

    if (largeAlarmActive_ &&
        largeAlarmOffMs_ != 0 &&
        static_cast<long>(now - largeAlarmOffMs_) >= 0)
    {
        stopLargeAlarm();
    }

    if (mode_ != VehicleMode::RemoteBorrow ||
        remoteLeaseDeadlineMs_ == 0)
    {
        return;
    }

    if (static_cast<long>(now - remoteLeaseDeadlineMs_) >= 0)
    {
        Serial.println("REMOTE LEASE EXPIRED");
        setLocked();
    }
}

/**
 * 开启大蜂鸣器继电器。
 * durationMs 为0表示持续响；非0时保存自动关闭时间，由 update() 负责关闭。
 */
void VehicleState::startLargeAlarm(unsigned long durationMs)
{
    largeAlarmActive_ = true;
    largeAlarmOffMs_ = durationMs == 0 ? 0 : millis() + durationMs;
    digitalWrite(AppConfig::LargeBuzzerRelayPin, HIGH);
}

/**
 * 启动小蜂鸣器寻车节奏。
 * 有源蜂鸣器不改变音调，只通过150ms响/150ms停形成可辨识节奏。
 */
void VehicleState::stopLargeAlarm()
{
    largeAlarmActive_ = false;
    largeAlarmOffMs_ = 0;
    digitalWrite(AppConfig::LargeBuzzerRelayPin, LOW);
}

void VehicleState::setLocked()
{
    remoteLeaseDeadlineMs_ = 0;
    setLockedPaired();
}

void VehicleState::setLockedUnpaired()
{
    remoteLeaseDeadlineMs_ = 0;
    setMode(VehicleMode::LockedUnpaired);
}

void VehicleState::setLockedPaired()
{
    remoteLeaseDeadlineMs_ = 0;
    setMode(VehicleMode::LockedPaired);
}

void VehicleState::setBleOwner()
{
    remoteLeaseDeadlineMs_ = 0;
    setMode(VehicleMode::BleOwner);
}

void VehicleState::setRemoteBorrow()
{
    remoteLeaseDeadlineMs_ = millis() + AppConfig::RemoteLeaseMs;
    setMode(VehicleMode::RemoteBorrow);
}

VehicleMode VehicleState::mode() const
{
    return mode_;
}

const char *VehicleState::modeText() const
{
    switch (mode_)
    {
        case VehicleMode::LockedUnpaired:
            return "LOCKED_UNPAIRED";
        case VehicleMode::LockedPaired:
            return "LOCKED";
        case VehicleMode::BleOwner:
            return "BLE_OWNER";
        case VehicleMode::RemoteBorrow:
            return "REMOTE_BORROW";
    }

    return "UNKNOWN";
}

bool VehicleState::vehiclePowerOn() const
{
    return mode_ == VehicleMode::BleOwner || mode_ == VehicleMode::RemoteBorrow;
}

bool VehicleState::smallBuzzerOn() const
{
    return smallBuzzerActive_;
}

bool VehicleState::largeAlarmOn() const
{
    return largeAlarmActive_;
}

/**
 * 执行一次完整状态切换。
 * 1. 记录旧状态并判断是否发生“锁定/解锁边界”变化。
 * 2. 边界变化时安排一次解锁响声或两次锁车响声。
 * 3. 根据新状态设置车辆电源 GPIO 和状态灯。
 * 4. 不在这里处理 BLE 或 4G 输入，输入分发由 main.cpp 完成。
 */
void VehicleState::setMode(VehicleMode mode)
{
    const VehicleMode previousMode = mode_;
    const bool wasLocked =
        previousMode == VehicleMode::LockedUnpaired ||
        previousMode == VehicleMode::LockedPaired;
    const bool isLocked =
        mode == VehicleMode::LockedUnpaired ||
        mode == VehicleMode::LockedPaired;

    mode_ = mode;

    // 低电平触发：解锁响1次（250ms），锁车响2次（每次150ms）。
    // The initial LockedUnpaired state does not produce a beep.
    if (wasLocked != isLocked)
    {
        smallBuzzerRemainingBeeps_ = isLocked ? 2 : 1;
        smallBuzzerBeepMs_ = isLocked ? LockBuzzerBeepMs : SmallBuzzerBeepMs;
        smallBuzzerActive_ = true;
        digitalWrite(AppConfig::SmallBuzzerPin, LOW);
        smallBuzzerNextMs_ = millis() + smallBuzzerBeepMs_;
    }

    switch (mode_)
    {
        case VehicleMode::LockedUnpaired:
            digitalWrite(AppConfig::VehiclePowerPin, LOW);
            statusLed_.showLocked();
            Serial.println("MODE: LOCKED / BLE NOT PAIRED");
            Serial.println("VEHICLE POWER: OFF");
            break;

        case VehicleMode::LockedPaired:
            digitalWrite(AppConfig::VehiclePowerPin, LOW);
            statusLed_.showLockedSteady();
            Serial.println("MODE: LOCKED / BLE PAIRED");
            Serial.println("VEHICLE POWER: OFF");
            break;

        case VehicleMode::BleOwner:
            digitalWrite(AppConfig::VehiclePowerPin, HIGH);
            statusLed_.showBleOwner();
            Serial.println("MODE: BLE OWNER");
            Serial.println("VEHICLE POWER: ON");
            break;

        case VehicleMode::RemoteBorrow:
            digitalWrite(AppConfig::VehiclePowerPin, HIGH);
            statusLed_.showRemoteBorrow();
            Serial.println("MODE: REMOTE BORROW");
            Serial.println("VEHICLE POWER: ON");
            break;
    }
}
