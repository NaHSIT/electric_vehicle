# Electric Vehicle Controller

一个面向电动车的端到端实验性控制系统，包含 Android 客户端、ESP32-S3 控制器、4G/GNSS 网关和 Web 管理后台。

本仓库是经过公开发布脱敏后的源码版本，重点展示系统架构、通信协议、硬件控制、远程状态、定位、告警和 OTA 的工程实现。它不包含任何真实生产环境凭据或线上基础设施信息。

## 功能概览

- Android 客户端：BLE 近场控制、车辆状态、定位/轨迹、远程控制、局域网 OTA。
- ESP32-S3：BLE、UART 外设通信、车辆电源/蜂鸣器驱动、状态上报和分块 OTA。
- 4G/GNSS 网关：TCP 设备接入、位置与状态解析、远程命令转发、固件发布接口。
- Web 后台：设备概览、地图、远程控制、固件上传和运行状态。
- 工程文档：硬件连接、电源安全、软件设计、OTA 流程和安全边界。

## 技术栈

| 模块 | 技术 |
|---|---|
| Android | Kotlin、Jetpack Compose、DataStore、Android Keystore、BLE |
| 三维/地图 | SceneView、Filament、GLB、地图 SDK（需自行配置密钥） |
| 固件 | C++、Arduino framework、ESP32-S3、PlatformIO |
| 网关 | Python 3、标准库 HTTP、TCP、JSON、SHA-256 |
| 后台 | 原生 HTML/CSS/JavaScript、Fetch API、Leaflet |
| 部署 | systemd、Nginx、环境变量、SSH（脚本仅供自行审阅后使用） |

## 目录

```text
app/      Android 应用及设计说明
esp32/    ESP32-S3 固件、引脚配置和 PlatformIO 工程
server/   TCP/HTTP 网关、测试、服务模板和配置示例
admin/    Web 管理后台
tools/    构建、部署、发布和冒烟测试工具
docs/     硬件架构、模块说明和公开技术文档
```

## 本地配置

1. 复制 `app/local-secrets.properties.example` 为 `app/local-secrets.properties`，填入自己的开发配置；该文件不会提交。
2. 在 `app/local.properties` 中配置本机 Android SDK 路径；该文件不会提交。
3. 生产签名使用自己的 keystore，不要把 `.jks`、密码或 Token 放入仓库。
4. 服务端复制 `server/vehicle-gateway.env.example`，为每个部署生成独立随机值。
5. 地图 SDK、域名、证书、服务器地址和设备认证密钥均由部署者自行申请和配置。

Android 示例构建：

```powershell
Set-Location app
./gradlew.bat testDebugUnitTest
./gradlew.bat assembleDebug
```

固件示例构建：

```powershell
Set-Location esp32/niu_g0_controller
pio run
```

网关测试：

```powershell
python -m unittest server/test_vehicle_gateway.py
python -m py_compile server/vehicle_gateway.py
```

## 安全与公开范围

本公开版本明确不包含：真实 API Token、管理员账号密码、Android 签名 keystore、地图服务密钥、SSH 私钥、服务器公网 IP/域名、真实设备标识、个人位置/日志、发布 APK/固件和构建缓存。历史交接材料中包含线上运维细节，因此不作为公开文档保留；公开文档只保留可复用的技术思路和接口边界。

即使使用了 Token，占位配置也不能直接用于生产。BLE 静态配对码、设备 TCP 认证、App 长期令牌和固件签名 OTA 仍应按部署场景重新设计；远程解锁、车辆电源和继电器控制必须在真实硬件上完成安全评审和隔离测试。

## 许可证

仓库暂不声明默认许可证。公开使用前，请根据自有代码、模型、图标、地图 SDK 和第三方库的授权情况补充合适的 LICENSE；未经确认授权的参考资料不应重新发布。
