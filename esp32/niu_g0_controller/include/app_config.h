#pragma once

#include <Arduino.h>

/**
 * 全局硬件和协议配置。
 *
 * 约定：
 * 1. 所有 GPIO 编号集中在这里，业务模块不得直接散落数字常量。
 * 2. AirRxPin 是 ESP32 的接收脚，因此接 M100 TXD。
 * 3. AirTxPin 是 ESP32 的发送脚，因此接 M100 RXD。
 * 4. 本项目不连接 M100 RST；DTR 高电平表示保持正常工作。
 * 5. M100 VIN 必须来自 5~12V 稳压电源，不能接 ESP32 的 3.3V 或车辆48V电池。
 */
namespace AppConfig
{
// 随固件发布同步修改；该值会随 STATUS 上报，App 不再显示硬编码版本。
constexpr char FirmwareVersion[] = "1.0.7";

// ESP32-S3 板载 RGB 灯和车辆电源控制脚。
constexpr uint8_t RgbPin = 48;
constexpr uint8_t VehiclePowerPin = 4;

// M100 UART1：ESP32 GPIO18 接收，GPIO17 发送。
constexpr uint8_t AirRxPin = 18;
constexpr uint8_t AirTxPin = 17;

// M100 辅助控制脚：唤醒/休眠、网络就绪状态。RST 保持不接。
constexpr uint8_t AirDtrPin = 8;
constexpr uint8_t AirRdyPin = 9;

// 寻车小蜂鸣器为低电平触发；大蜂鸣器通过继电器控制。
constexpr uint8_t SmallBuzzerPin = 5;
constexpr uint8_t LargeBuzzerRelayPin = 6;

// 调试回显默认关闭，避免把 M100 收到的内容再次写回 UART 形成回环。
constexpr bool UartDiagnosticEcho = false;

// 车辆状态和提示节奏参数。
constexpr unsigned long LockedBlinkIntervalMs = 500;
constexpr unsigned long RemoteLeaseMs = 30UL * 60UL * 1000UL;
constexpr uint8_t RgbBrightness = 5;

// OTA 安全边界和传输超时。
constexpr size_t OtaMaxImageBytes = 0x180000;
constexpr size_t OtaMaxChunkBytes = 4096;
constexpr unsigned long OtaTransferTimeoutMs = 30UL * 1000UL;

// BLE 服务、特征和默认配对参数。
constexpr uint16_t BleAppearance = 0x0240;
constexpr char BleDeviceName[] = "NIU-G0-LOCK";
constexpr uint8_t BleDeviceNameMaxBytes = 20;
constexpr char BleServiceUuid[] = "8ec90001-f315-4f60-9fb8-838830daea50";
constexpr char BleControlUuid[] = "8ec90002-f315-4f60-9fb8-838830daea50";
// Development default only. Production devices must provision a unique passkey.
constexpr uint32_t BleStaticPasskey = 0;
}
