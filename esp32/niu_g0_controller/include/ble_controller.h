/**
 * ble_controller.h
 * 电动车控制系统
 * BLE 控制器接口声明（鉴权事件、车辆命令和状态发布）
 * @author lql
 * @date 2026.08.05
 *
 * 说明：定义 BLE 模块与主循环之间交换的事件和命令数据结构。
 */
#pragma once

#include <Arduino.h>

class BLECharacteristic;
class BLESecurity;

enum class BleEvent
{
    None,
    Authenticated,
    AuthenticationFailed,
    Disconnected
};

enum class BleCommandType
{
    None,
    Lock,
    Unlock,
    State,
    SetName,
    SetPasskey,
    ConfigureWifi,
    DisconnectWifi
};

struct BleCommand
{
    BleCommandType type = BleCommandType::None;
    String value;
};

class BleController
{
public:
    void begin();
    void update();
    bool isConnected() const;

    bool takeEvent(BleEvent &event);
    bool takeCommand(BleCommand &command);
    void publishState(const char *stateText);
    bool setDeviceName(const String &name);
    bool setPasskey(const String &passkey);
    uint32_t passkey() const { return passkey_; }

private:
    void queueEvent(BleEvent event);
    void queueCommand(BleCommandType type, const String &value = String());
    void beginWifiConfig();
    void appendWifiSsidPart(const String &part);
    void appendWifiPasswordPart(const String &part);
    void finishWifiConfig();

    class SecurityCallbacks;
    class ServerCallbacks;
    class ControlCallbacks;

    static BleController *instance_;

    BleEvent pendingEvent_ = BleEvent::None;
    BleCommandType pendingCommand_ = BleCommandType::None;
    String pendingCommandValue_;
    String deviceName_;
    bool restartAdvertising_ = false;
    bool connected_ = false;
    BLECharacteristic *controlCharacteristic_ = nullptr;
    BLESecurity *security_ = nullptr;
    uint32_t passkey_ = 123456;
    String wifiSsidHex_;
    String wifiPasswordHex_;
};
