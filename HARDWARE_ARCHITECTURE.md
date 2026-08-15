# 爱马士 NIU G0 整体硬件架构图

> 依据当前 ESP32 固件配置、M100MG-B1 资料和已确认接线整理。  
> 重点：车辆电源线、蜂鸣器继电器线和 4G 模块电源线必须经过独立驱动/稳压，不能直接由 ESP32 GPIO 或 3.3V 供电。

## 1. 总体架构

```mermaid
flowchart LR
    BAT[车辆电源/电池输入\n电压需现场确认] --> FUSE[保险丝/反接保护]
    FUSE --> BUCK5[车载 DC-DC 降压\n输出 5V，建议 ≥3A]

    BUCK5 --> ESP[ESP32-S3 控制器\n主控/蓝牙/逻辑/OTA]
    BUCK5 --> M100[M100MG-B1\nCat-1 4G + GPS/北斗]

    M100 --> ANT4G[4G 天线\n必须连接]
    M100 --> ANTG[GPS/北斗天线\n室外空旷定位]
    M100 <-->|TTL UART\n3.3V/5V兼容| ESP

    ESP -->|GPIO17 TX| M100
    M100 -->|TXD → GPIO18 RX| ESP
    ESP -->|GPIO8 DTR| M100
    M100 -->|RDY → GPIO9| ESP
    NC[RST 不接] -.-> M100

    ESP -->|GPIO5 低电平触发| SB[有源小蜂鸣器模块\n蓝牙近距离提示]
    ESP -->|GPIO6| DRV[继电器/晶体管驱动级]
    DRV --> LB[大蜂鸣器\n4G 远程找车]
    ESP -->|GPIO4| VPDRV[车辆电源驱动级/继电器]
    VPDRV --> VEHICLE[车辆控制电源/锁控电路]
    ESP -->|GPIO48| RGB[ESP32-S3 RGB 指示灯\nOTA 红绿蓝快闪]

    PHONE[Android App] <-->|BLE| ESP
    PHONE <-->|HTTPS API| SERVER[自部署网关\nTCP 状态/位置/指令]
    M100 <-->|4G TCP 5011| SERVER
```

## 2. 核心接线表

| ESP32-S3 信号 | GPIO | 对端 | 方向 | 作用 |
|---|---:|---|---|---|
| `AirTxPin` | 17 | M100 `RXD` | ESP32 → M100 | 发送 4G/定位/控制数据 |
| `AirRxPin` | 18 | M100 `TXD` | M100 → ESP32 | 接收服务器指令和定位数据 |
| `AirDtrPin` | 8 | M100 `DTR` | ESP32 → M100 | 唤醒/保持控制，按模块手册接法 |
| `AirRdyPin` | 9 | M100 `RDY` | M100 → ESP32 | 网络就绪状态输入 |
| `RST` | 不接 | M100 `RST` | — | 当前项目明确不接，避免模块异常 |
| `SmallBuzzerPin` | 5 | 有源小蜂鸣器模块触发端 | ESP32 → 模块 | 低电平触发，蓝牙近距离找车提示 |
| `LargeBuzzerRelayPin` | 6 | 继电器/驱动级输入 | ESP32 → 驱动级 | 控制大蜂鸣器，不能直接带负载 |
| `VehiclePowerPin` | 4 | 车辆电源驱动级 | ESP32 → 驱动级 | 控制车辆电源/锁控，不能直接接电池 |
| `RgbPin` | 48 | ESP32-S3 板载 RGB | ESP32 内部 | OTA 状态红绿蓝快闪 |
| `GND` | GND | M100/驱动级/蜂鸣器模块 GND | 公共参考 | 必须共地，除非驱动级采用隔离方案 |

## 3. 电源架构

```mermaid
flowchart TB
    IN[车辆电池/车辆供电输入] --> PROTECT[保险丝 + 反接/浪涌保护]
    PROTECT --> DCDC[车载 DC-DC]
    DCDC --> R5[稳定 5V 电源轨]
    R5 --> ESP5[ESP32-S3 VIN/5V 输入]
    R5 --> M5[M100 VIN 5~12V]
    ESP5 --> R33[ESP32 内部 3.3V]
    R33 --> LOGIC[TTL/控制逻辑参考电平]
    M5 --> PEAK[4G 发射瞬态电流余量]
```

### 电压要求

| 电压 | 使用位置 | 要求 |
|---|---|---|
| 车辆原始电压 | 输入端 | 必须先确认老款 G0 实车电压，不能凭外观判断 |
| 5V | ESP32-S3 开发板、M100 供电推荐值 | 建议独立车载 DC-DC，输出稳定、具备瞬态余量 |
| 3.3V | ESP32 逻辑、M100 TTL 兼容信号、M100 GPS 内部模块 | 不用于给 M100 整板供电 |
| 5~12V | M100MG-B1 VIN 允许范围 | 资料标注功率上限 10W，建议电源能力不低于 10W |
| 负载电压 | 大蜂鸣器、车辆电源、锁控 | 由继电器/ MOSFET 驱动级承担，不能从 GPIO 取电 |

## 4. 模块外部连接

### M100MG-B1

必须连接：

- `VIN`、`GND`；
- `4G 天线`；
- `GPS/北斗天线`；
- `TXD`、`RXD`；
- 当前接线中的 `DTR`、`RDY`。

不连接：

- `RST`：当前项目已经验证接入后可能导致模块工作异常，因此固件配置为不使用。

### 蜂鸣器

- 小蜂鸣器是有源模块，低电平触发；GPIO5 只能连接模块触发输入，不能直接带大功率蜂鸣器。
- 大蜂鸣器由 GPIO6 控制继电器或晶体管驱动级；远程找车时由 4G 指令触发，需设置停止找车指令，避免持续响。
- 继电器线圈应有反向续流保护；若使用 MOSFET，应有栅极限流和下拉电阻。

## 5. 通信链路

```mermaid
sequenceDiagram
    participant App as Android App
    participant BLE as ESP32 BLE
    participant MCU as ESP32 主控
    participant M100 as M100 4G/北斗
    participant Cloud as 自部署网关

    App->>BLE: 蓝牙锁车/解锁/状态
    BLE->>MCU: 内部控制命令
    MCU-->>BLE: 状态和硬件信息

    M100->>Cloud: TCP 设备端口建立透传连接
    Cloud->>M100: 远程锁车/解锁/找车
    M100->>MCU: UART GPIO18 接收命令
    MCU->>M100: UART GPIO17 回传状态/GPS
    M100->>Cloud: 状态/位置/轨迹数据
    App->>Cloud: HTTPS 读取状态、位置和发送远程指令
```

## 6. 安装与调试顺序

1. 断开车辆原始负载，只给 ESP32 和 M100 提供受保护的测试电源。
2. 测量 5V 电源轨，确认上电和 4G 发射瞬间没有明显跌落。
3. 只接公共 GND、UART TX/RX，确认串口参数为 `115200 8N1`。
4. 确认 TX/RX 交叉：M100 TXD → ESP32 GPIO18，ESP32 GPIO17 → M100 RXD。
5. 再接 DTR GPIO8 和 RDY GPIO9，观察 RDY 网络状态。
6. 不接 M100 RST。
7. 接入小蜂鸣器触发端，验证低电平触发和停止逻辑。
8. 接入继电器/驱动级，最后才接大蜂鸣器和车辆电源驱动。
9. 通过串口日志、后台硬件状态和 App 状态三处交叉确认。

## 7. 当前硬件风险

- 车辆原始供电电压和浪涌环境尚未形成最终实测记录；
- M100 4G 发射瞬态电流需要现场示波器或电流计确认；
- 5011 TCP 设备接入协议当前缺少设备身份认证，存在伪装设备风险；
- GPIO6/GPIO4 如果直接接继电器线圈或车辆负载，会损坏 ESP32；
- M100 RST 不能按默认建议接入当前版本；
- GPS 坐标为 WGS84，地图显示前需要使用对应地图坐标转换；
- 所有天线必须远离 DC-DC、电机线和高电流继电器线。
