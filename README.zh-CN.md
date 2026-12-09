# FujiLink for Android

[English](README.md) · 简体中文

FujiLink 是一个面向富士相机的第三方 Android 图传应用。它支持浏览相机相册、批量导入原文件、断点续传和重复导入检测。导入后可以使用 Android 相册查看或分享到其他应用。FujiLink 对相机存储卡执行只读操作。

## 相机兼容性

| 相机 | BLE + Wi-Fi | USB-C |
| --- | --- | --- |
| **X-T30 III（固件 1.10）** | 已实测相册浏览和 JPG 原图导入 | 已实测 JPG、RAF 和 MOV 导入 |
| 其他支持 FUJIFILM XApp 的机型 | 待逐机验证配对、热点、相册和原图读取 | 具备 USB PTP 接口的机型可以尝试，待实测 |
| 仅支持旧版 FUJIFILM Camera Remote 的机型 | 待实测，连接方式可能不同 | 取决于相机的 USB 模式和 PTP 接口 |

真机测试使用 OnePlus 12（ColorOS 17）。USB 会识别提供 PTP 图像接口的富士相机。无线端依赖相机的 BLE 服务以及 Wi-Fi 图传协议，X-T30 III 使用单独的文件大小解析规则。富士官方 XApp 的支持范围和功能因机型、固件而异。[富士 XApp 兼容性表](https://www.fujifilm-x.com/global/support/compatibility/software/xapp/)

## 连接与导入

- **无线**：在相机的蓝牙设置中开启配对，在 FujiLink 首页添加相机，在手机和相机上确认配对码。连接后可浏览相册并导入 JPG 原图。
- **USB-C**：将 X-T30 III 的连接模式设为「USB 读卡器」，用支持数据传输的线连接支持 USB OTG 的手机，并在 Android 提示时授予 FujiLink USB 访问权限。RAW（RAF）和 MOV 请使用 USB-C 导入。[X-T30 III 网络／USB 设置手册](https://fujifilm-dsc.com/en/manual/x-t30-iii/connections/network_usb_menu/)

欢迎在 Issues 中报告其他机型的测试结果。请注明机型、固件、手机和 Android 版本、连接方式，以及能否浏览相册、导入哪些文件。需要附日志时，可以从应用设置导出脱敏诊断。

## 构建与验证

手机需要 Android 12（API 31）或以上版本。构建环境需要 JDK 17、Android SDK Platform 35 和 Build Tools 35.0.0。用 Android Studio 打开仓库根目录，或将 `JAVA_HOME` 和 `ANDROID_HOME` 指向本机安装目录后在仓库根目录运行。

```sh
./gradlew :app:assembleDebug
```

首次构建会下载 Gradle 和依赖。APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。在 Windows 上可用 `gradlew.bat` 执行相同任务。

```sh
./gradlew :core-protocol:test :data-transfer:testDebugUnitTest \
  :feature-gallery:testDebugUnitTest :app:testDebugUnitTest \
  :app:lintDebug :data-transfer:lintDebug :feature-gallery:lintDebug
```

测试报告位于各模块的 `build/reports/tests/`，lint 报告位于各 Android 模块的 `build/reports/lint-results-debug.html`。

## 工程模块

`:core-protocol` 是独立的 JVM Kotlin 协议库。`:data-transfer` 提供 Android 连接、持久化队列、媒体发布和诊断。`:feature-gallery` 包含首页、惰性相册、分层看图器、传输中心和设置页。`:app` 提供应用入口、Navigation Compose 导航、运行时权限引导、USB-C 发现与授权、`connectedDevice` 前台服务以及系统查看／分享和脱敏诊断导出。

## 应用壳与集成入口

`FujiLinkApplication` 持有进程级 `AppContainer`，在旋转屏幕或配置变更期间保持 `FujiLinkData`、`UsbCameraManager`、`TransferForeground` 与 `ViewModelProvider.Factory` 不中断。`FujiLinkNavHost` 接入四个底部标签与全屏看图器，在浏览看图器时隐藏底栏，并在传输标签显示进行中任务数量角标。

`UsbCameraManager` 通过 `RECEIVER_NOT_EXPORTED` 监听 `0x04CB` 富士相机插拔及授权结果，并兼容 `singleTop` Activity 的冷启动与 `onNewIntent` `USB_DEVICE_ATTACHED`。`FujiTransferForegroundService` 声明为 `connectedDevice` 前台服务，在活动连接或传输队列活跃时自动启动，捕获 `ForegroundServiceStartNotAllowedException` / `SecurityException` 写入脱敏诊断，提供实时进度与「暂停传输 / 全部取消」通知动作，并在断开且无活跃任务时自停清理。`DiagnosticFileProvider` 仅向内暴露 `cache/diagnostics/` 下的脱敏 `.jsonl` 导出文件。

## 页面入口

五个页面的 ViewModel 可直接接收同一个 `FujiLinkData`。共享的 `CameraMedia` 将相册和看图器接到同一套内存和磁盘缩略图缓存。测试可用虚拟相机传输、内存 Room 和可替换的 `MediaPublisher` 组装同一套连接与队列。

相册按已读取的元数据分组和筛选，「选当天」选中该日期在当前筛选中已识别的文件。Wi-Fi 的导入历史匹配用于界面提示，提交下载由队列读取真实原图大小并核验文件身份。USB JPG 高清预览的单文件读取上限为 32 MiB。

## 数据层入口

每个应用进程持有一个 `FujiLinkData`，用应用生命周期的协程管理连接和队列。`connection.state` 与 `queue.state` 独立，`connection.handles` 从新到旧，`queue.progress` 观察 Room 里的任务。蓝牙与 USB 运行时授权由调用方提供。USB 重连时使用同一个相机档案键。

`queue.enqueue` 接受 `ConnectionState.Ready` 和该会话中选中的句柄，先确认原图身份再落库。断线或进程重启后，队列用新会话的目录重新匹配身份，从 Room 已提交的 512 B 边界继续。暂停和取消在传输块边界生效。校验后的媒体先写入 MediaStore 挂起项，校验写入结果后发布，恢复时可用队列保存的 URI 接续发布事务。

## 协议边界

- `FujiWifiLink.useSession` 管理 BLE 唤醒、入网和 PTP/IP 初始化时序。平台实现负责 BLE 连接与配对、隐藏 WPA2 热点关联、Wi-Fi 锁和回调释放，并通过该相机网络的 `socketFactory` 在连接前应用请求的 TCP 参数。
- `FujiCardSession.useSession` 串行化复合命令并管理关闭。USB 适配器可以将已声明的 Bulk 端点接到 `UsbBulkPtpTransport`，由核心处理 16 KiB 收包和 ZLP。取消后会尝试发送 CloseSession。链路物理断开时发送结果取决于传输层。
- Wi-Fi 的 `describe`、`thumbnail` 和 `refreshCatalog` 使用浏览模式。`startOriginalReads` 只刷新所选句柄并返回下载需要的原图尺寸，后续原图读取自动使用原图模式。目录属性持续拒绝时返回 PTP 错误。
- `PartFileTransfer` 需要调用方为每个媒体对象提供专属的 `.part` 路径。传输完成后核对长度和文件头、计算 SHA-256，并在有参考摘要时比对。Android 发布端使用目标卷的剩余空间调用 `requirePublicationSpace`，再负责 MediaStore 原子发布。

## 自动化覆盖

| 测试套件 | 覆盖内容 |
| --- | --- |
| `FirewallSecurityTests` | 默认拒绝、PTP 黑名单及属性形状、DF28 只允许现读回写、GATT 特征与 CCCD 约束 |
| `BleWifiLinkTests` | MTU 与登记时序、三项 CCCD、AP 与路由等待、释放冷却、断线后再走 BLE |
| `WifiSessionStateTests` | 忙等窗口、空卡、游标复位、双段原图尺寸、冷重启预热、心跳、Init 重建及取消 |
| `UsbTransferResumeTests` | 双模断点、脏尾回滚、RAF 对齐预览、ZLP、MOV 分块、错误包、GetDeviceInfo、换卡元数据和会话释放 |

`FakeFujiCamera` 的 16 个故障场景均由测试覆盖。换卡用例检查可供去重的元数据，持久化身份匹配由 Android 数据层负责。

## 许可证与致谢

FujiLink 以 [MIT 许可证](LICENSE) 开源。随仓库提供的 Gradle Wrapper 使用 [Apache License 2.0](gradle/wrapper/LICENSE)。

协议研究参考了 [FujiKit](https://github.com/maam00/fujikit)、[fuji-bridge](https://github.com/Th0rgal/fuji-bridge)、[libfuji](https://github.com/petabyt/libfuji)、[fffw](https://github.com/tiredboffin/fffw) 和 [furble](https://github.com/gkoh/furble)。
