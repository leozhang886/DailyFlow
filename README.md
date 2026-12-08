# DailyFlow

纯本地 Android 每日清单，Kotlin + Jetpack Compose / Material 3 + Room + MVVM / Repository + Flow / Coroutines。Glance 桌面小组件可以直接完成和撤销今日任务，写入与 App 相同的数据库。

当前版本 0.4.0-ui-polish（versionCode 5），Phase 2E UI 与交互优化。统一明暗主题、每日任务分组和进度、固定底部保存、输入错误定位、历史详情返回、紧凑日历及小组件大字体布局。任务、重复规则版本、单日例外、历史和系统保存状态草稿继续保留；schema v4、包名与 Debug 签名不变。

实际测试与构建结果见 [Phase 2E 报告](docs/phase2e-report.md)。原有 156 项测试源码保持原样；新增测试不替代设备兼容性验收。模拟器启动尝试未成功，未连接用户手机，不能宣称澎湃OS或真实启动器验证通过。主机原生绘制图若存在均单独标明来源。

## 构建与交付

Android Studio 打开英文路径工程，使用 SDK 35、JDK 17/21，首次构建需要下载依赖：

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
~~~

所有交付直接保存至本机 DailyFlow/deliverables，包含 APK、完整源码 ZIP、阶段报告、测试/Lint、截图与 SHA-256。0.2.1、0.3.0 旧版文件不覆盖。覆盖升级不要先卸载，旧版 APK 不保证可读取新 schema。源码包排除用户数据库、私钥、缓存、本机配置与原始逆向材料。

- [UI 优化清单](docs/ui-optimization-checklist.md)
- [自动测试](docs/test-report.md)
- [编译与安装](docs/build-and-install.md)
- [设计决策](docs/decisions.md)
- [架构](docs/architecture.md)
- [功能规范](docs/feature-specification.md)
- [桌面组件](docs/widget-implementation.md)
- [项目计划](docs/project-plan.md)

Phase 1 保持静态研究范围完成、真机验证由用户主动豁免，A—J 跳过不记通过。没有修改原应用、没有新增原应用 E1。本轮完成后停止，不自动进入下一阶段。
