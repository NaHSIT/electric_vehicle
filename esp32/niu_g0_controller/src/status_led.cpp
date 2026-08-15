/**
 * status_led.cpp
 * 电动车控制系统
 * WS2812 状态灯驱动（显示锁定、BLE 车主和远程借车状态）
 * @author lql
 * @date 2026.08.05
 *
 * 说明：状态灯只负责显示，不参与车辆电源控制。
 */
#include "status_led.h"

void StatusLed::begin()
{
    pixel_.begin();
    pixel_.setBrightness(AppConfig::RgbBrightness);
    off();
}

void StatusLed::startOtaFastBlink()
{
    if (otaBlinkEnabled_) return;
    otaBlinkEnabled_ = true;
    otaLedOn_ = true;
    otaColorIndex_ = 0;
    otaBlinkLastMs_ = millis();
    showColor(255, 0, 0);
}

void StatusLed::stopOtaFastBlink()
{
    otaBlinkEnabled_ = false;
}

void StatusLed::updateOtaFastBlink()
{
    if (!otaBlinkEnabled_) return;
    const unsigned long now = millis();
    if (now - otaBlinkLastMs_ < 150UL) return;
    otaBlinkLastMs_ = now;
    otaColorIndex_ = static_cast<uint8_t>((otaColorIndex_ + 1U) % 3U);
    if (otaColorIndex_ == 0) showColor(255, 0, 0);
    else if (otaColorIndex_ == 1) showColor(0, 255, 0);
    else showColor(0, 0, 255);
}

/** @brief 设置灯珠颜色并立即刷新显示。 */
void StatusLed::showColor(
    uint8_t red,
    uint8_t green,
    uint8_t blue
)
{
    pixel_.setPixelColor(
        0,
        pixel_.Color(red, green, blue)
    );
    pixel_.show();
}

/** @brief 显示未配对锁定状态，并启用红色慢闪。 */
void StatusLed::showLocked()
{
    lockedBlinkEnabled_ = true;
    redOn_ = true;
    lastBlinkMs_ = millis();
    showColor(255, 0, 0);
}

/** @brief 显示已配对锁定状态，使用稳定红灯提示。 */
void StatusLed::showLockedSteady()
{
    lockedBlinkEnabled_ = false;
    showColor(255, 0, 0);
}

/** @brief 显示 BLE 车主模式，使用蓝色常亮提示。 */
void StatusLed::showBleOwner()
{
    lockedBlinkEnabled_ = false;
    showColor(0, 0, 255);
}

/** @brief 显示远程借车模式，使用绿色常亮提示。 */
void StatusLed::showRemoteBorrow()
{
    lockedBlinkEnabled_ = false;
    showColor(0, 255, 0);
}

/** @brief 关闭灯珠输出，并清除当前显示颜色。 */
void StatusLed::off()
{
    lockedBlinkEnabled_ = false;
    showColor(0, 0, 0);
}

void StatusLed::updateLockedBlink()
{
    if (!lockedBlinkEnabled_)
    {
        return;
    }

    const unsigned long now = millis();
    if (now - lastBlinkMs_ < AppConfig::LockedBlinkIntervalMs)
    {
        return;
    }

    lastBlinkMs_ = now;
    redOn_ = !redOn_;

    if (redOn_)
    {
        showColor(255, 0, 0);
    }
    else
    {
        off();
        // 关闭灯效会同时清除闪烁标志，因此锁定状态需要重新恢复锁定闪烁标志。
        lockedBlinkEnabled_ = true;
    }
}
