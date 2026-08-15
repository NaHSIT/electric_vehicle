#pragma once

#include <Arduino.h>
#include <WebServer.h>
#include <WiFi.h>
#include <Update.h>
#include "status_led.h"

/**
 * 手机热点 Wi‑Fi OTA 控制器。
 *
 * ESP32 通过 BLE 接收热点 SSID/密码的十六进制编码，连接手机热点后，
 * 在局域网 8080 端口提供 POST /ota 固件上传接口。4G 不参与此流程。
 */
class WifiOtaController
{
public:
    void begin();
    void update();
    void setAllowed(bool allowed);
    void setStatusLed(StatusLed *statusLed);
    bool configureHex(const String &command);
    void stop();
    bool isActive() const;
    bool isConnected() const;
    String ipAddress() const;

private:
    void handleUpload();
    void handleUploadComplete();
    static int hexDigit(char value);
    static bool decodeHex(const String &encoded, String &decoded);

    WebServer server_{8080};
    String ssid_;
    String password_;
    bool allowed_ = false;
    bool connecting_ = false;
    bool serving_ = false;
    bool otaWriting_ = false;
    bool otaSucceeded_ = false;
    unsigned long connectDeadlineMs_ = 0;
    StatusLed *statusLed_ = nullptr;
};
