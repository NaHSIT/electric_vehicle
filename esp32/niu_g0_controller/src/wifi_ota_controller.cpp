#include "wifi_ota_controller.h"

#include <esp_system.h>
#include "app_config.h"

void WifiOtaController::begin()
{
    WiFi.mode(WIFI_OFF);
}

void WifiOtaController::setStatusLed(StatusLed *statusLed)
{
    statusLed_ = statusLed;
}

void WifiOtaController::setAllowed(bool allowed)
{
    allowed_ = allowed;
    if (!allowed_)
    {
        stop();
    }
}

void WifiOtaController::stop()
{
    if (statusLed_) statusLed_->stopOtaFastBlink();
    server_.stop();
    WiFi.disconnect(true, false);
    WiFi.mode(WIFI_OFF);
    connecting_ = false;
    serving_ = false;
    otaWriting_ = false;
    otaSucceeded_ = false;
    connectDeadlineMs_ = 0;
}

bool WifiOtaController::configureHex(const String &command)
{
    if (!allowed_ || !command.startsWith("WIFI_CONFIG ")) return false;
    const int separator = command.indexOf(' ', 12);
    if (separator < 0) return false;
    String ssid;
    String password;
    if (!decodeHex(command.substring(12, separator), ssid) ||
        !decodeHex(command.substring(separator + 1), password) ||
        ssid.isEmpty() || ssid.length() > 32 || password.length() > 64)
    {
        return false;
    }
    ssid_ = ssid;
    password_ = password;
    WiFi.mode(WIFI_STA);
    WiFi.disconnect(true, false);
    delay(50);
    WiFi.begin(ssid_.c_str(), password_.c_str());
    connecting_ = true;
    serving_ = false;
    connectDeadlineMs_ = millis() + 30UL * 1000UL;
    return true;
}

void WifiOtaController::update()
{
    if (!connecting_ || !allowed_) return;
    if (!serving_ && connectDeadlineMs_ != 0 && static_cast<long>(millis() - connectDeadlineMs_) >= 0)
    {
        WiFi.disconnect(true, false);
        WiFi.mode(WIFI_OFF);
        connecting_ = false;
        server_.stop();
        return;
    }
    if (!serving_ && WiFi.status() == WL_CONNECTED)
    {
        server_.on("/health", HTTP_GET, [this]() {
            server_.send(200, "application/json", "{\"ok\":true,\"service\":\"wifi-ota\"}");
        });
        server_.on("/ota", HTTP_POST,
                   [this]() { handleUploadComplete(); },
                   [this]() { handleUpload(); });
        server_.onNotFound([this]() { server_.send(404, "text/plain", "NOT_FOUND"); });
        server_.begin();
        serving_ = true;
    }
    if (serving_) server_.handleClient();
}

bool WifiOtaController::isActive() const
{
    return otaWriting_;
}

bool WifiOtaController::isConnected() const
{
    return serving_ && WiFi.status() == WL_CONNECTED;
}

String WifiOtaController::ipAddress() const
{
    return isConnected() ? WiFi.localIP().toString() : String();
}

void WifiOtaController::handleUpload()
{
    HTTPUpload &upload = server_.upload();
    if (!allowed_ || !serving_)
    {
        otaSucceeded_ = false;
        return;
    }
    if (upload.status == UPLOAD_FILE_START)
    {
        otaWriting_ = true;
        if (statusLed_) statusLed_->startOtaFastBlink();
        // WebServer 在 FILE_START 阶段尚未收到文件内容，totalSize 此时为 0；
        // 使用 UNKNOWN_SIZE，让 Update 在实际写入过程中累计固件大小。
        otaSucceeded_ = Update.begin(UPDATE_SIZE_UNKNOWN, U_FLASH);
    }
    else if (upload.status == UPLOAD_FILE_WRITE && otaSucceeded_)
    {
        if (statusLed_) statusLed_->updateOtaFastBlink();
        if (upload.totalSize > AppConfig::OtaMaxImageBytes ||
            Update.write(upload.buf, upload.currentSize) != upload.currentSize)
        {
            otaSucceeded_ = false;
        }
    }
    else if (upload.status == UPLOAD_FILE_END && otaWriting_)
    {
        otaSucceeded_ = otaSucceeded_ && Update.end(true);
    }
    else if (upload.status == UPLOAD_FILE_ABORTED)
    {
        if (otaWriting_) Update.abort();
        otaWriting_ = false;
        otaSucceeded_ = false;
    }
}

void WifiOtaController::handleUploadComplete()
{
    if (otaSucceeded_)
    {
        server_.sendHeader("Connection", "close");
        server_.send(200, "application/json", "{\"ok\":true}");
        // 给手机足够时间读取 HTTP 200 响应，再重启切换到新固件。
        for (uint8_t i = 0; i < 20; ++i)
        {
            if (statusLed_) statusLed_->updateOtaFastBlink();
            delay(150);
        }
        esp_restart();
    }
    else
    {
        otaWriting_ = false;
        if (statusLed_) statusLed_->stopOtaFastBlink();
        server_.send(400, "application/json", "{\"ok\":false,\"error\":\"OTA_FAILED\"}");
    }
}

int WifiOtaController::hexDigit(char value)
{
    if (value >= '0' && value <= '9') return value - '0';
    if (value >= 'A' && value <= 'F') return value - 'A' + 10;
    if (value >= 'a' && value <= 'f') return value - 'a' + 10;
    return -1;
}

bool WifiOtaController::decodeHex(const String &encoded, String &decoded)
{
    if (encoded.length() == 0 || encoded.length() % 2 != 0) return false;
    decoded.reserve(encoded.length() / 2);
    for (size_t i = 0; i < encoded.length(); i += 2)
    {
        const int high = hexDigit(encoded[i]);
        const int low = hexDigit(encoded[i + 1]);
        if (high < 0 || low < 0) return false;
        decoded += static_cast<char>((high << 4) | low);
    }
    return true;
}
