# DailyFlow

纯本地 Android 每日清单，Kotlin + Compose + Material 3 + Room + MVVM + Repository + Flow/Coroutines。

Phase 2C 开发侧完成：新建、编辑、详情、日历/时间选择、优先级、完成/撤销、删除确认及重复任务范围选择已连接实际数据库。0.2.0-core-ui（versionCode 2）Debug APK 构建成功，76/76 主机测试通过。

Phase 1：静态研究范围完成，真机验证由用户主动豁免。A—J 均为“未执行，用户决定跳过”；保留原材料，不连接手机，不声称与原应用完全一致。

## 编译与使用

源码建议解压到英文路径，用 Android Studio 打开，配置 JDK 17/21 和 SDK 35。

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
~~~

首次构建需获取依赖；App 无 INTERNET 权限，不需账号。APK：app/build/outputs/apk/debug/app-debug.apk。

新建可选择每天/每周重复；列表点击任务进入详情。重复任务编辑/删除默认仅这一次，整个系列必须明确选择，并提示包含历史。既有规则/起始日期编辑留到 2D。

测试包含实际 Compose、Room/native SQLite 的主机回归，未执行 Android 模拟器、真机或澎湃OS验证；软键盘、视觉布局和触控体验未验收。未保存草稿的进程终止恢复未实现。这是 Debug 开发包。

- [Phase 2C 报告](docs/phase2c-report.md)
- [测试报告](docs/test-report.md)
- [编译与安装](docs/build-and-install.md)
- [产品决策](docs/decisions.md)
- [架构](docs/architecture.md)
- [功能规范](docs/feature-specification.md)
- [阶段计划](docs/project-plan.md)
- Phase 1 研究

源码包不包含原 APK、反编译原材料、用户数据、缓存、个人配置或签名私钥。本轮保留本地原始研究证据。
