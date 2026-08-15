/**
 * ble_controller.cpp
 * 电动车控制系统
 * BLE 控制器实现（广播、加密鉴权、控制指令解析和设备名称管理）
 * @author lql
 * @date 2026.08.05
 *
 * 说明：只有完成加密鉴权后，手机端才允许发送车辆控制命令。
 */
#include "ble_controller.h"

#include "app_config.h"
#include "air_controller.h"

#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLESecurity.h>
#include <Preferences.h>
#include <esp_gap_ble_api.h>

namespace
{
Preferences blePreferences;
constexpr char PreferencesNamespace[] = "vehicle";
constexpr char DeviceNameKey[] = "ble_name";
constexpr char PasskeyKey[] = "ble_passkey";
}

BleController *BleController::instance_ = nullptr;

class BleController::SecurityCallbacks : public BLESecurityCallbacks
{
public:
uint32_t onPassKeyRequest() override
    {
        return BleController::instance_ == nullptr ? AppConfig::BleStaticPasskey : BleController::instance_->passkey();
    }

    void onPassKeyNotify(uint32_t) override
    {
    }

    bool onConfirmPIN(uint32_t) override
    {
        return true;
    }

    bool onSecurityRequest() override
    {
        return true;
    }

    void onAuthenticationComplete(esp_ble_auth_cmpl_t result) override
    {
        if (BleController::instance_ == nullptr)
        {
            return;
        }

        BleController::instance_->queueEvent(
            result.success ? BleEvent::Authenticated
                           : BleEvent::AuthenticationFailed
        );
        Serial.println(
            result.success ? "BLE AUTHENTICATION SUCCESS"
                           : "BLE AUTHENTICATION FAILED"
        );
    }
};

class BleController::ServerCallbacks : public BLEServerCallbacks
{
public:
    void onConnect(BLEServer *server) override
    {
        if (BleController::instance_ != nullptr)
        {
            BleController::instance_->connected_ = true;
        }
        // 建立链路只表示设备连接成功，并不代表已经完成安全鉴权。
        Serial.println("BLE LINK CONNECTED, WAITING AUTH");
    }

    void onDisconnect(BLEServer *server) override
    {
        if (BleController::instance_ == nullptr)
        {
            return;
        }

        BleController::instance_->connected_ = false;

        BleController::instance_->queueEvent(BleEvent::Disconnected);
        BleController::instance_->restartAdvertising_ = true;
        Serial.println("BLE CLIENT DISCONNECTED");
    }
};

class BleController::ControlCallbacks : public BLECharacteristicCallbacks
{
public:
    void onWrite(BLECharacteristic *characteristic) override
    {
        if (BleController::instance_ == nullptr)
        {
            return;
        }

        String rawCommand = characteristic->getValue().c_str();
        rawCommand.trim();
        String command = rawCommand;
        command.toUpperCase();

        if (command == "LOCK")
        {
            BleController::instance_->queueCommand(BleCommandType::Lock);
        }
        else if (command == "UNLOCK")
        {
            BleController::instance_->queueCommand(BleCommandType::Unlock);
        }
        else if (command == "STATE")
        {
            BleController::instance_->queueCommand(BleCommandType::State);
        }
        else if (command.startsWith("NAME:"))
        {
            String newName = rawCommand.substring(5);
            newName.trim();
            if (newName.length() > 0 &&
                newName.length() <= AppConfig::BleDeviceNameMaxBytes)
            {
                BleController::instance_->queueCommand(
                    BleCommandType::SetName,
                    newName
                );
            }
            else
            {
                characteristic->setValue("INVALID_NAME");
            }
        }
        else if (command.startsWith("PASSKEY:"))
        {
            String value = rawCommand.substring(8);
            value.trim();
            if (value.length() == 6 && value.toInt() >= 0 && value.toInt() <= 999999)
            {
                BleController::instance_->queueCommand(BleCommandType::SetPasskey, value);
            }
            else
            {
                characteristic->setValue("INVALID_PASSKEY");
            }
        }
        else if (command == "WIFI_BEGIN")
        {
            BleController::instance_->beginWifiConfig();
        }
        else if (command.startsWith("WIFI_SSID "))
        {
            BleController::instance_->appendWifiSsidPart(rawCommand.substring(10));
        }
        else if (command.startsWith("WIFI_PASS "))
        {
            BleController::instance_->appendWifiPasswordPart(rawCommand.substring(10));
        }
        else if (command == "WIFI_END")
        {
            BleController::instance_->finishWifiConfig();
        }
        else if (command.startsWith("WIFI_CONFIG "))
        {
            BleController::instance_->queueCommand(BleCommandType::ConfigureWifi, rawCommand);
        }
        else if (command == "WIFI_OFF")
        {
            BleController::instance_->queueCommand(BleCommandType::DisconnectWifi);
        }
        else
        {
            characteristic->setValue("INVALID_COMMAND");
        }
    }
};

void BleController::begin()
{
    instance_ = this;

    blePreferences.begin(PreferencesNamespace, false);
    passkey_ = blePreferences.getUInt(PasskeyKey, AppConfig::BleStaticPasskey);
    if (passkey_ > 999999) passkey_ = AppConfig::BleStaticPasskey;
    deviceName_ = blePreferences.getString(
        DeviceNameKey,
        AppConfig::BleDeviceName
    );
    if (deviceName_.length() == 0 ||
        deviceName_.length() > AppConfig::BleDeviceNameMaxBytes)
    {
        deviceName_ = AppConfig::BleDeviceName;
    }

    BLEDevice::init(deviceName_.c_str());
    BLEDevice::setSecurityCallbacks(new SecurityCallbacks());
    BLEDevice::setEncryptionLevel(ESP_BLE_SEC_ENCRYPT_MITM);

    BLESecurity *security = new BLESecurity();
    security_ = security;
    security->setStaticPIN(passkey_);
    security->setAuthenticationMode(ESP_LE_AUTH_REQ_SC_MITM_BOND);
    security->setCapability(ESP_IO_CAP_OUT);
    security->setKeySize(16);
    security->setInitEncryptionKey(ESP_BLE_ENC_KEY_MASK | ESP_BLE_ID_KEY_MASK);
    security->setRespEncryptionKey(ESP_BLE_ENC_KEY_MASK | ESP_BLE_ID_KEY_MASK);

    BLEServer *server = BLEDevice::createServer();
    server->setCallbacks(new ServerCallbacks());

    BLEService *service = server->createService(AppConfig::BleServiceUuid);
    BLECharacteristic *control = service->createCharacteristic(
        AppConfig::BleControlUuid,
        BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_WRITE
    );
    // 特征值设置为加密并防中间人访问，完成鉴权前禁止读写控制数据。
    control->setAccessPermissions(
        ESP_GATT_PERM_READ_ENCRYPTED | ESP_GATT_PERM_WRITE_ENCRYPTED
    );
    control->setCallbacks(new ControlCallbacks());
    control->setValue("LOCKED");
    controlCharacteristic_ = control;

    service->start();
    BLEAdvertising *advertising = BLEDevice::getAdvertising();
    advertising->addServiceUUID(AppConfig::BleServiceUuid);
    advertising->setAppearance(AppConfig::BleAppearance);
    advertising->setScanResponse(true);
    // 使用常见的兼容参数，确保 Android 手机扫描器能够稳定发现该设备。
    advertising->setMinPreferred(0x06);
    advertising->setMaxPreferred(0x12);
    advertising->start();

    Serial.println("BLE STARTED");
    Serial.print("BLE NAME: ");
    Serial.println(deviceName_);
    Serial.printf("BLE PAIR PIN: %06lu\n", (unsigned long)passkey_);
}

void BleController::update()
{
    if (!restartAdvertising_)
    {
        return;
    }

    restartAdvertising_ = false;
    delay(300);
    BLEDevice::startAdvertising();
    Serial.println("BLE ADVERTISING RESTARTED");
}

bool BleController::isConnected() const
{
    return connected_;
}

bool BleController::takeEvent(BleEvent &event)
{
    if (pendingEvent_ == BleEvent::None)
    {
        return false;
    }

    event = pendingEvent_;
    pendingEvent_ = BleEvent::None;
    return true;
}

bool BleController::takeCommand(BleCommand &command)
{
    if (pendingCommand_ == BleCommandType::None)
    {
        return false;
    }

    command.type = pendingCommand_;
    command.value = pendingCommandValue_;
    pendingCommand_ = BleCommandType::None;
    pendingCommandValue_ = String();
    return true;
}

void BleController::publishState(const char *stateText)
{
    if (controlCharacteristic_ != nullptr)
    {
        controlCharacteristic_->setValue(stateText);
    }
}

bool BleController::setDeviceName(const String &name)
{
    String normalized = name;
    normalized.trim();
    if (normalized.length() == 0 ||
        normalized.length() > AppConfig::BleDeviceNameMaxBytes)
    {
        return false;
    }

    deviceName_ = normalized;
    blePreferences.putString(DeviceNameKey, deviceName_);
    esp_ble_gap_set_device_name(deviceName_.c_str());
    if (controlCharacteristic_ != nullptr)
    {
        controlCharacteristic_->setValue("NAME_OK");
    }
    Serial.print("BLE NAME CHANGED: ");
    Serial.println(deviceName_);
    delay(250);
    ESP.restart();
    return true;
}

bool BleController::setPasskey(const String &passkey)
{
    if (passkey.length() != 6) return false;
    for (size_t index = 0; index < passkey.length(); ++index)
    {
        if (!isDigit(passkey[index])) return false;
    }
    passkey_ = static_cast<uint32_t>(passkey.toInt());
    blePreferences.putUInt(PasskeyKey, passkey_);
    if (security_ != nullptr) security_->setStaticPIN(passkey_);
    if (controlCharacteristic_ != nullptr) controlCharacteristic_->setValue("PASSKEY_OK");
    Serial.println("BLE PASSKEY CHANGED");
    return true;
}

void BleController::queueEvent(BleEvent event)
{
    pendingEvent_ = event;
}

void BleController::queueCommand(BleCommandType type, const String &value)
{
    pendingCommand_ = type;
    pendingCommandValue_ = value;
}

void BleController::beginWifiConfig()
{
    wifiSsidHex_ = String();
    wifiPasswordHex_ = String();
}

void BleController::appendWifiSsidPart(const String &part)
{
    wifiSsidHex_ += part;
}

void BleController::appendWifiPasswordPart(const String &part)
{
    wifiPasswordHex_ += part;
}

void BleController::finishWifiConfig()
{
    queueCommand(BleCommandType::ConfigureWifi, String("WIFI_CONFIG ") + wifiSsidHex_ + " " + wifiPasswordHex_);
}
