/**
 * status_led.h
 * 电动车控制系统
 * WS2812 状态灯接口声明（颜色显示和锁定闪烁控制）
 * @author lql
 * @date 2026.08.05
 *
 * 说明：封装状态灯底层驱动，供车辆状态机调用。
 */
#pragma once

#include <Arduino.h>
#include <Adafruit_NeoPixel.h>

#include "app_config.h"

class StatusLed
{
public:
    void begin();
    void updateLockedBlink();
    void startOtaFastBlink();
    void stopOtaFastBlink();
    void updateOtaFastBlink();

    void showLocked();
    void showLockedSteady();
    void showBleOwner();
    void showRemoteBorrow();
    void off();

private:
    void showColor(uint8_t red, uint8_t green, uint8_t blue);

    Adafruit_NeoPixel pixel_ {
        1,
        AppConfig::RgbPin,
        NEO_GRB + NEO_KHZ800
    };
    unsigned long lastBlinkMs_ = 0;
    bool redOn_ = true;
    bool lockedBlinkEnabled_ = false;
    bool otaBlinkEnabled_ = false;
    bool otaLedOn_ = false;
    uint8_t otaColorIndex_ = 0;
    unsigned long otaBlinkLastMs_ = 0;
};
