# NIU G0 智能解锁 App 设计方案

## 1. 项目目标

开发一款 Android App，用于控制 NIU G0 电动车控制器，实现：

- BLE 设备扫描与绑定
- BLE 密码鉴权
- 手动解锁、锁车
- 靠近车辆自动解锁
- 离开车辆自动设防
- 蓝牙断开自动锁车
- 车辆状态显示
- 后续扩展 Air780EG 4G 远程控制、GPS 定位和电子围栏

当前 ESP32-S3 固件设备信息：

```text
默认设备名称：NIU-G0-LOCK（绑定后可在 App 中修改）
Service UUID：8ec90001-f315-4f60-9fb8-838830daea50
Control UUID：8ec90002-f315-4f60-9fb8-838830daea50
配对密码：000000（仅用于原型测试）
```

> ESP32-S3 仅支持 Bluetooth LE，不支持经典蓝牙 BR/EDR，因此 App 应使用 BLE GATT 连接，而不是使用 Android 经典蓝牙串口接口。

## 2. 推荐技术栈

- Android Studio
- Kotlin
- Jetpack Compose
- Material 3
- Navigation Compose
- ViewModel
- Kotlin Coroutines
- StateFlow
- Hilt
- DataStore
- Android BluetoothGatt API
- Foreground Service
- Companion Device Manager

Android 官方推荐使用单 Activity、分层架构、Repository、ViewModel、StateFlow 和 Compose 构建现代 Android 应用。

## 3. 系统架构

```text
Jetpack Compose UI
        ↓
ViewModel / StateFlow
        ↓
UseCase 业务层
        ↓
VehicleRepository
        ↓
BleManager / BleGattClient ─── DataStore
        ↓
ESP32-S3 BLE
        ↓
车辆电源控制 GPIO4
```

后续加入 4G 远程控制：

```text
Android App
    ↓ HTTPS / MQTT
云服务器
    ↓
Air780EG
    ↓ UART
ESP32-S3
```

## 4. Android 工程目录

```text
app/src/main/java/com/example/niug0/
├── data/
│   ├── bluetooth/
│   │   ├── BleManager.kt
│   │   ├── BleGattClient.kt
│   │   └── BleParser.kt
│   ├── local/
│   │   ├── AppDataStore.kt
│   │   └── DeviceEntity.kt
│   └── repository/
│       └── VehicleRepositoryImpl.kt
├── domain/
│   ├── model/
│   │   ├── VehicleState.kt
│   │   └── BleDeviceInfo.kt
│   └── usecase/
│       ├── ScanVehicleUseCase.kt
│       ├── ConnectVehicleUseCase.kt
│       ├── UnlockVehicleUseCase.kt
│       ├── LockVehicleUseCase.kt
│       └── AutoConnectUseCase.kt
├── service/
│   └── BleForegroundService.kt
├── ui/
│   ├── navigation/
│   ├── home/
│   ├── device/
│   ├── settings/
│   └── remote/
└── MainActivity.kt
```

## 5. BLE 通信协议

### 5.1 控制特征值写入指令

```text
LOCK
UNLOCK
STATE
```

### 5.2 设备状态读取结果

```text
LOCKED
BLE_OWNER
REMOTE_BORROW
```

### 5.3 连接流程

```text
扫描设备
  ↓
连接 GATT
  ↓
发现 Service
  ↓
发现 Control Characteristic
  ↓
完成 BLE 加密鉴权
  ↓
写入 STATE
  ↓
读取车辆状态
```

只有加密鉴权成功后才能发送 `UNLOCK`。刚建立 BLE 链路时不能直接给车辆上电。

## 6. 车辆状态模型

```kotlin
enum class VehicleState {
    DISCONNECTED,
    CONNECTING,
    LOCKED,
    BLE_OWNER,
    REMOTE_BORROW,
    AUTH_FAILED,
    ERROR
}
```

状态显示建议：

| 状态 | 颜色 | 文案 |
|---|---|---|
| 未连接/设防 | 红色 | 已设防 |
| 正在连接 | 黄色 | 正在连接 |
| BLE 鉴权成功 | 蓝色 | 蓝牙已连接 |
| 车辆可启动 | 蓝色 | 车辆已解锁 |
| 4G 远程使用 | 绿色 | 远程使用中 |
| 鉴权失败 | 红色 | 密码错误 |

## 7. UI 设计

### 7.1 底部导航

```text
车辆       位置       设置
```

车辆页用于日常操作，位置页用于后续 GPS 功能，设置页用于设备和安全配置。

### 7.2 首页车辆控制页

```text
┌──────────────────────────┐
│ NIU G0                   │
│ ● 蓝牙已连接              │
│                          │
│          🔒              │
│         已设防            │
│                          │
│       [ 解锁车辆 ]        │
│                          │
│ 电源：关闭                │
│ 信号：-58 dBm             │
└──────────────────────────┘
```

主要元素：

- 车辆名称
- 蓝牙连接状态
- 锁定/解锁图标
- 大尺寸主要操作按钮
- BLE RSSI 信号强度
- 车辆电源状态
- 自动解锁状态
- 最近连接时间

解锁必须弹出二次确认：

```text
确认解锁车辆？

车辆解锁后，附近人员可能可以启动车辆。

[取消] [确认解锁]
```

### 7.3 首次绑定页

```text
绑定你的车辆

NIU-G0-LOCK
智能车辆钥匙
信号强度：良好

[连接]
```

绑定流程：

1. 请求附近设备权限。
2. 扫描附近 BLE 设备，不按名称过滤。
3. 校验 Service UUID。
4. 连接设备。
5. 完成密码配对。
6. 写入 `STATE` 测试。
7. 保存设备信息。

### 7.4 自动解锁设置页

```text
自动解锁                 [开]
靠近车辆自动解锁           [开]
离开车辆自动设防           [开]

靠近距离
近       ●──────○       远

离开等待时间              10 秒
```

默认建议：

```text
自动解锁：关闭
离开自动设防：开启
离开等待时间：10 秒
靠近阈值：-70 dBm
```

### 7.5 设备详情页

显示：

```text
设备名称：显示设备当前的 BLE 广播名称
设备型号：ESP32-S3 Controller
固件版本：1.0.0
BLE 地址：xx:xx:xx:xx
信号强度：-61 dBm
配对状态：已加密
最后连接：刚刚
```

功能：

- 修改 BLE 广播名称（通过加密指令 `NAME:<新名称>` 写入并持久化）
- 修改配对密码
- 删除设备
- 清除配对信息
- 重新连接
- 查看诊断日志

### 7.6 远程控制页

```text
远程控制

车辆状态：在线
最后位置：未知

[远程解锁] [远程锁车]

远程授权剩余：29:58:21
```

远程解锁必须二次确认，并设置最大授权时长。

## 8. 自动连接设计

### 8.1 首次绑定

App 保存：

- BluetoothDevice 地址
- 设备名称
- Service UUID
- 绑定时间
- 最后连接时间
- 自动解锁设置

### 8.2 自动连接流程

```text
App 启动或后台服务启动
        ↓
扫描 5 秒
        ↓
发现已绑定设备
        ↓
连接 GATT
        ↓
等待加密鉴权
        ↓
读取 STATE
        ↓
RSSI 连续达到阈值
        ↓
发送 UNLOCK
```

建议参数：

```text
靠近判定：RSSI >= -70 dBm，最近 5 次采样中至少 3 次达到阈值
离开判定：RSSI <= -82 dBm，持续 10 秒
重连间隔：1s、2s、4s、8s、15s、30s
最大连续重试：5 次
```

注意：RSSI 只能辅助判断，真正解锁必须同时满足：

```text
设备已绑定
BLE 加密鉴权成功
自动解锁开关已开启
RSSI 达到靠近阈值
```

## 9. 后台服务

使用 `BleForegroundService` 负责：

- 后台扫描
- 自动连接
- 监听 GATT 断开
- 自动重连
- 读取 RSSI
- 自动发送 `UNLOCK` 和 `LOCK`
- 显示常驻通知

通知示例：

```text
NIU G0
蓝牙已连接 · 车辆已设防
```

## 10. Android 权限

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation" />

<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
<uses-permission android:name="android.permission.BLUETOOTH_ADVERTISE" />

<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"
    android:maxSdkVersion="30" />

<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission
    android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
```

Android 12 及以上必须在运行时请求附近设备权限。首次绑定可以考虑使用 Companion Device Manager。

## 11. 安全设计

当前原型：

```text
配对密码：000000
BLE 加密：开启
MITM：开启
BLE Bond：开启
```

正式版本建议：

- 每台设备使用独立密码
- 密码放入 Android Keystore
- 解锁前使用指纹或系统锁屏验证
- 增加随机挑战值
- 指令加入时间戳和随机数
- 保存授权手机身份
- 支持撤销手机授权
- App 卸载后车辆保持锁定
- 远程解锁设置有效期

## 12. 推荐开发阶段

### 第一阶段：BLE 基础

1. 创建 Kotlin + Compose 工程。
2. 实现 BLE 扫描。
3. 实现设备列表。
4. 实现 GATT 连接。
5. 实现密码鉴权。
6. 实现 `STATE`、`LOCK`、`UNLOCK`。
7. 完成首页状态卡片。

### 第二阶段：自动解锁

1. 添加前台服务。
2. 实现断线自动重连。
3. 实现 RSSI 判断。
4. 实现靠近自动解锁。
5. 实现离开自动设防。
6. 添加操作日志。

### 第三阶段：4G 远程功能

1. 云服务器 API。
2. Air780EG 在线状态。
3. 远程锁车和解锁。
4. GPS 定位。
5. 地图页面。
6. 电子围栏和推送通知。

## 13. 测试清单

- [ ] 手机可以扫描到默认名称或已由用户修改名称的车辆控制器
- [ ] 首次配对要求输入密码
- [ ] 未鉴权时不能解锁
- [ ] 鉴权成功后可以读取 `STATE`
- [ ] 手动解锁后 GPIO4 上电
- [ ] 手动锁车后 GPIO4 断电
- [ ] BLE 断开后 ESP32 自动设防
- [ ] App 后台可以自动重连
- [ ] RSSI 达到阈值后自动解锁
- [ ] RSSI 低于阈值后自动设防
- [ ] 手机重启后可以恢复绑定
- [ ] 删除设备后无法自动连接
- [ ] 远程解锁有二次确认和有效期
