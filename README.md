# DailyFlow

纯本地 Android 每日清单，Kotlin + Compose/Material 3 + Room + MVVM/Repository + Flow/Coroutines，Glance 桌面小组件可直接完成/撤销并保存到同一数据库。

Phase 2D 开发侧完成：0.3.0-repeat-history（versionCode 4）Debug APK 已构建，156/156 主机测试通过（原有 115 + 新增 41），Lint 0 错误/18 警告。包名和签名保持不变，无 INTERNET 权限。未完成模拟器、真机或澎湃OS验证，不是正式稳定版。

新增重复管理、单日例外恢复、按月历史和系统保存状态草稿恢复。重复规则从指定日期起生效，保留之前日程、已有完成和例外；每天/每周可设置间隔、周几、结束日期。清除单日修改保留完成状态；单次删除恢复为未完成。历史不是不可变内容审计日志，明确的整系列内容编辑/删除仍影响历史。

任务和规则草稿在系统提供保存状态时恢复，不在恢复时提交数据库；不保证强制停止、移除任务、重启后的永久草稿恢复。桌面后台刷新和实际布局仍受系统/OEM影响，未设备实测。

## 编译与文件

用 Android Studio 打开英文路径下的工程，配置 JDK 17/21、SDK 35，首次构建需下载依赖：

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
~~~

交付直接保存在本机 DailyFlow/deliverables，含新版 APK、源码、报告及 SHA-256。0.2.1-widget APK 保留原字节；不要卸载来升级，也不要假定旧 APK 可以读取已升级的 schema v4。

- [本轮阶段报告](docs/phase2d-report.md)
- [自动测试](docs/test-report.md)
- [编译与可选安装](docs/build-and-install.md)
- [规则与恢复决策](docs/decisions.md)
- [架构](docs/architecture.md)
- [功能规范](docs/feature-specification.md)
- [桌面组件](docs/widget-implementation.md)
- [项目计划](docs/project-plan.md)

Phase 1 保持静态研究完成、真机验证由用户主动豁免，A—J 记跳过、不记通过。不连接手机、不使用 ADB、不再逆向。原始研究、用户数据库、私钥、缓存和个人配置不进入源码 ZIP。本轮不进入 2E。
