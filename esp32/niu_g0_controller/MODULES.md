# NIU G0 ESP32 控制器架构说明

## 1. 项目职责

本固件运行在 ESP32-S3 上，负责把蓝牙、M100 4G/定位模块和车辆执行器统一起来。

固件只允许 `VehicleState` 修改车辆电源、蜂鸣器和继电器 GPIO。BLE 和 4G 模块只负责接收数据、解析命令并投递命令，不能直接操作车辆 GPIO。这样可以避免不同通信入口同时修改硬件造成状态冲突。

## 2. 数据流

```text
BLE 手机命令 ─┐
              ├─> BLE/AirController 解析 ─> 命令队列 ─> main.cpp 分发
4G UART 命令 ─┘                                  │
                                                 v
                                           VehicleState
                                                 │
                           ┌─────────────────────┼─────────────────────┐
                           v                     v                     v
                    车辆电源 GPIO4       小蜂鸣器 GPIO5        大蜂鸣器继电器 GPIO6

M100 RDY GPIO9 ─> AirController ─> STATUS,air=...,rdy=...
```

## 3. 文件职责

| 文件 | 职责 |
|---|---|
| `include/app_config.h` | 集中定义 GPIO、串口、超时、BLE 和 OTA 参数；业务代码不应散落硬编码引脚号。 |
| `include/air_controller.h` / `src/air_controller.cpp` | 管理 M100 UART、DTR/RDY 管脚、文本命令解析和 OTA 分块协议；不直接修改车辆状态。 |
| `include/ble_controller.h` / `src/ble_controller.cpp` | 管理 BLE 广播、安全配对、BLE 命令和状态通知。 |
| `include/vehicle_state.h` / `src/vehicle_state.cpp` | 唯一的车辆状态机和执行器 GPIO 所有者；实现锁定、蓝牙控制、4G远程借车、寻车和蜂鸣器节奏。 |
| `include/status_led.h` / `src/status_led.cpp` | 管理板载状态灯，不参与车辆业务判断。 |
| `src/main.cpp` | 初始化模块、轮询模块、消费命令队列、定时上报硬件状态；不保存具体硬件协议细节。 |

## 4. M100 接线约定

| M100 | ESP32-S3 | 方向/用途 |
|---|---:|---|
| VIN | 12V 稳压电源 | M100 供电，不能接车辆 48V，也不能接 3.3V |
| GND | GND | 与 ESP32 共地 |
| TXD | GPIO18 | M100 -> ESP32 UART RX |
| RXD | GPIO17 | ESP32 UART TX -> M100 |
| RST | 不连接 | 当前硬件实测接入后会导致模块异常，固件不再控制该脚 |
| DTR | GPIO8 | ESP32 输出，高电平保持正常工作 |
| RDY | GPIO9 | ESP32 输入，高电平表示模块就绪 |
| 1PPS | 暂不连接 | M100 文档标注 1.8V，需要电平转换 |

4G 天线必须连接；GPS/北斗天线在使用定位时必须连接。M100 电源应使用独立的 5~12V 降压模块，并在模块旁放置 470~1000uF、10uF 和 0.1uF 去耦电容。

RST 保持不接，交由 M100 模块自身电路维持默认状态。不要再把 RST 接到 GPIO7，也不要接 ESP32 的 3.3V/5V。异常恢复依靠 DTU 自身重连、DTR 唤醒和独立电源重新上电。

## 5. 主循环顺序

1. `ble.update()`：读取并解析 BLE 输入。
2. `air.setOtaAllowed()`：根据车辆是否锁定决定是否允许 OTA。
3. `air.update()`：读取 M100 UART、更新 RDY 状态、解析 4G 命令或 OTA 数据。
4. `processBleEvents()`：处理连接、认证和断开事件。
5. `processBleCommands()`：消费 BLE 命令队列。
6. `processAirCommands()`：消费 4G 命令队列。
7. `vehicle.update()`：推进蜂鸣器节奏、报警超时和远程租借超时。
8. `publishHardwareStatus()`：每 15 秒通过 M100 上传硬件状态。

所有 `update()` 函数都应保持非阻塞，不得在主循环中使用长时间 `delay()`，否则会导致 BLE、UART 和蜂鸣器响应变慢。

## 6. UART 命令

串口参数：`115200, 8 data bits, no parity, 1 stop bit`。

可发送：

```text
REMOTE_UNLOCK\r\n
REMOTE_LOCK\r\n
ALARM_ON\r\n
ALARM_OFF\r\n
STATE\r\n
```

4G 模块上传到服务器的状态示例：

```text
STATUS,firmware=1.0.4,mode=LOCKED,ble=1,air=1,rdy=1,power=0,small_buzzer=0,large_relay=0,find=0,ota=0,uptime=123
```

## 7. 修改规则

- 修改引脚只改 `app_config.h`。
- 修改车辆行为只改 `vehicle_state.cpp`。
- 修改 UART 协议只改 `air_controller.cpp`。
- 修改 BLE 协议只改 `ble_controller.cpp`。
- `main.cpp` 只负责调度，不把 GPIO 操作写进命令解析函数。
- 新增状态时，要同时更新 `VehicleMode`、`modeText()`、状态上报和 App/服务器解析。

## 8. 4G OTA 协议

固件升级只通过 M100/Air780 透明串口链路进行。服务器发送 `OTA_BEGIN`、`OTA_CHUNK` 和二进制分块，ESP32 校验 SHA-256 后写入 OTA 分区并重启。
