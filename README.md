# DailyFlow

纯本地 Android 每日清单项目，使用 Kotlin、Jetpack Compose、Material 3、Room、MVVM、Repository、Flow 和 Coroutines。

Phase 1：静态研究范围完成，真机验证由用户主动豁免。A—J 全部按跳过结案，不记通过。保留原研究材料，后续不连接用户手机。

Phase 2：基础工程与核心模型增量 2A / 2B 已完成编译和主机验证。45 项自动测试通过，生成 0.1.0-foundation Debug APK。当前不是完整任务 App：数据层具备任务/重复/单日状态/例外能力，UI 仅有日期切换、列表接线和空状态，新建/编辑等交互尚待 2C。

## 使用与验证

建议将源码解压到英文路径，例如 [LOCAL_PATH]；用 Android Studio 打开根目录，配置 SDK 35 与 JDK 17/21。

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
~~~

App 运行无网络权限、不需要账号；首次构建需要从官方仓库获取依赖。Android 模拟器、真机安装和澎湃OS兼容性未验证；Robolectric 测试不代表设备测试。当前没有 schema v2，未声称跨版本迁移通过。

- [本轮阶段报告](docs/phase2-foundation-report.md)
- [自动测试结果](docs/test-report.md)
- [编译与安装](docs/build-and-install.md)
- [独立实现决策](docs/decisions.md)
- [基础架构](docs/architecture.md)
- [功能规范](docs/feature-specification.md)
- [开发计划](docs/project-plan.md)
- Phase 1 研究报告

APK、研究材料、用户数据、构建缓存和签名私钥由忽略规则保护。原应用 APK 与反编译材料不进入源码交付包。后续完整功能 APK 仍按小阶段增量开发。
