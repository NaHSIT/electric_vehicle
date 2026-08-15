#pragma once

#include <Arduino.h>

#include "status_led.h"

/**
 * 车辆状态机。
 *
 * 所有会影响车辆的动作都必须经过本类：
 * - LockedUnpaired：已锁定，蓝牙尚未完成配对；
 * - LockedPaired：已锁定，蓝牙已经配对；
 * - BleOwner：蓝牙用户控制车辆；
 * - RemoteBorrow：4G远程临时控制车辆。
 *
 * 本类是车辆 GPIO 的唯一所有者，通信模块不能绕过它直接写 GPIO。
 * `update()` 使用 millis() 推进蜂鸣器、寻车和租借超时，不阻塞主循环。
 */
enum class VehicleMode
{
    LockedUnpaired,
    LockedPaired,
    BleOwner,
    RemoteBorrow
};

class VehicleState
{
public:
    explicit VehicleState(StatusLed &statusLed);

    // 配置车辆执行器 GPIO，并进入不响铃的初始锁定状态。
    void begin();

    // 非阻塞推进蜂鸣器节奏、报警超时和远程租借超时。
    void update();

    // 状态转换入口。
    void setLocked();
    void setLockedUnpaired();
    void setLockedPaired();
    void setBleOwner();
    void setRemoteBorrow();

    // 大蜂鸣器持续响或按指定时长自动停止。
    void startLargeAlarm(unsigned long durationMs = 0);
    void stopLargeAlarm();


    VehicleMode mode() const;
    const char *modeText() const;
    bool vehiclePowerOn() const;
    bool smallBuzzerOn() const;
    bool largeAlarmOn() const;

private:
    // 统一完成状态、车辆电源、LED和锁车/解锁提示音的联动更新。
    void setMode(VehicleMode mode);

    StatusLed &statusLed_;
    VehicleMode mode_ = VehicleMode::LockedUnpaired;
    unsigned long remoteLeaseDeadlineMs_ = 0;

    // 小蜂鸣器一次性锁车/解锁提示音的调度变量。
    unsigned long smallBuzzerNextMs_ = 0;
    unsigned long smallBuzzerBeepMs_ = 0;
    uint8_t smallBuzzerRemainingBeeps_ = 0;
    bool smallBuzzerActive_ = false;

    // 大蜂鸣器继电器的运行状态。
    bool largeAlarmActive_ = false;
    unsigned long largeAlarmOffMs_ = 0;
};
