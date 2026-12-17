# ZEEHO 无线诊断 · Android 移植版（zeeho-diag-android）

极核（ZEEHO）电动摩托车无线诊断工具集 —— **Android 版**。手机通过蓝牙 BLE 透传模块（RS485 / ESP32‑CAN 桥）或车辆 WiFi（DoIP）直连车辆诊断总线，读取实时数据、执行 ABS 排气、胎压传感器匹配等维修操作。

> ⚠️ **免责声明：仅供个人车辆维护学习参考使用。写操作（ABS 排气 / 胎压匹配 / NFC 卡 / 清码）会直接改变车辆状态，请按维修手册流程、在安全场地谨慎操作，风险自负。**

![home](docs/screenshot-home.png)

## 来源说明

本项目是 [cluck798/zeeho-diag](https://github.com/cluck798/zeeho-diag) 的 **Android 移植（派生作品）**：

- 界面（`diag.html`）与全部协议数据直接复用上游 iOS 端资源，原样未改（仅在 `<head>` 末尾注入了一段指向 `AndroidBridge` 的桥接脚本）；
- 上游仓库未附带开源许可证，`diag.html` 及协议资料版权归原作者所有；
- 本仓库仅新增了 Android 原生壳与桥接实现（Java）。如原作者认为本移植有不妥之处，请联系删除。

## 与上游的关系

| 上游（cluck798/zeeho-diag） | 本仓库（Android 移植版） |
|---|---|
| iOS App（Swift，TrollStore 安装 IPA） | Android App（Java + WebView，普通 APK，Android 8.0+） |
| `diag.html` 界面 | 原样复用 |
| Electron 桌面工具（Windows） | 未移植 |
| ESP32 CAN 桥固件 | 不包含，直接使用上游固件，BLE 协议兼容 |
| 私有 `BluetoothManager.framework` 探测官方 VCI | 改用系统标准 API 列出已配对蓝牙设备 |

## 功能

- BLE 扫描 / 连接（支持名称过滤，一键连接自动搜索 3 秒；自动识别 RS485 透传模块 I6328A‑485 / ESP32‑CAN 桥，优先 FFE1/FFE2 特征，找不到时回退首个可写/可通知特征）
- 看数据流（横屏仪表盘）
- ABS 排气
- 胎压传感器（匹配 / 读 ID）
- NFC 卡（学卡 / 删卡）
- 更多功能（初始化 / 整车）
- WiFi 直连（DoIP 无线诊断）：读车辆信息 / 读故障码 / 清码，网络自检、端口扫描
- 高级工具（链路模式、官方诊断仪实验项、RS485 原始帧、日志）

## 下载安装

- APK 在 [`dist/ZeehoDiag-v1.1.2-android.apk`](dist/ZeehoDiag-v1.1.2-android.apk)，安装到 Android 8.0（API 26）及以上手机。
- 首次使用 BLE 时系统会请求「附近的设备」权限（蓝牙扫描/连接必需），请允许。
- WiFi 直连前先连车辆诊断热点（`ZEEHO-` 开头，密码为 VIN 末 8 位），网关固定 `192.168.49.1:13400`。

## 目录结构

| 目录 / 文件 | 说明 |
|---|---|
| `app/src/main/assets/diag.html` | 界面（上游原版 + 头部桥接脚本注入） |
| `app/src/main/java/com/zeeho/diag/MainActivity.java` | 入口：WebView 壳、状态栏、BLE 权限申请 |
| `app/src/main/java/com/zeeho/diag/Bridge.java` | JS 桥：分派 r485 命令、回传事件/回调 |
| `app/src/main/java/com/zeeho/diag/BleBridge.java` | BLE 原生实现（对应上游 `RS485BLE.swift`）：扫描 / 连接 / GATT / 分片发送 / 通知 |
| `app/src/main/java/com/zeeho/diag/WifiBridge.java` | WiFi DoIP 原生实现（对应上游 `WIFIBridge.swift`）：TCP 收发 / 网络自检 / 端口扫描 |
| `app/src/main/AndroidManifest.xml` | 清单与权限声明 |
| `build.ps1` | 无 Gradle 手工构建脚本（aapt2 + javac + d8 + zipalign + apksigner） |
| `dist/` | 预编译签名 APK |

## 自行构建

需要 Windows + PowerShell 7：

1. JDK 17（解压到 `_buildtools/jdk/<任意目录>`）
2. Android SDK：`android-36` 的 `android.jar`（解压到 `_buildtools/android-36/`）
3. build‑tools 34（`aapt2` / `d8` / `zipalign` / `apksigner`，解压到 `_buildtools/buildtools/`）

然后运行：

```powershell
pwsh ./build.ps1
```

产物为 `dist/ZeehoDiag-v1.1.2-android.apk`（首次构建会在仓库根目录生成签名用的 `zeeho.keystore`，已 `.gitignore`）。

## 已知差异与说明

- 页面里部分提示文字（如「请在 iPhone『设置→蓝牙』配对查看」）沿用上游 HTML 原文，未改动。
- 上游「官方诊断仪（实验）」依赖 iOS 私有 `BluetoothManager.framework`（需 TrollStore），Android 无此框架：`① 检测私有框架` 返回 Android 平台说明，`② 列出已配对设备` 改为调用系统标准 API 列出已配对蓝牙设备。
- 未在实车 / 真实 485 模块上做端到端验证，协议帧、分片（20–180 字节）与通知逻辑按上游实现对齐，使用前请自行确认。

## 致谢

感谢 [cluck798/zeeho-diag](https://github.com/cluck798/zeeho-diag) 提供的 iOS 应用、`diag.html` 界面与全部协议数据。

## 免责声明

⚠️ 本项目**仅供个人车辆维护学习参考使用**。写操作（ABS 排气 / 胎压匹配 / NFC 卡 / 清码）会直接改变车辆状态，请按维修手册流程、在安全场地谨慎操作，风险自负。因使用本工具造成的任何车辆损坏、人身伤害或法律纠纷，作者不承担任何责任。如当地法规不允许相关操作，请勿使用。