# DailyFlow 0.5.0-task-organize

完全本地 Android 每日清单。包名 com.dailyflow.app，versionCode 6。Kotlin、Compose Material 3、Room、Glance；无需登录或服务器，无 INTERNET 权限。

## Phase 2F

- 三个新界面优先级选项：高、普通、低；旧 MEDIUM 存储编号保留，展示和筛选归入普通，不批量覆写旧值。
- 手动、优先级、创建时间（旧到新）排序；沿用未完成/已完成分组，组内排序。
- 手动上移/下移保存全局任务顺序；其他日期的同一任务沿用，非按日独立排序。
- 当前日期有效任务的标题、备注搜索，忽略首尾空格与英文大小写；与完成状态、优先级筛选组合。
- 条件按系统保存状态恢复，手动顺序存 Room；不承诺强制停止后的筛选条件恢复。

## 构建

工具链不升级：Gradle Wrapper 8.9、AGP 8.7.3、Kotlin 2.0.21、SDK 35、JDK 21.0.12.1，字节码目标 17。
本机配置 SDK、JAVA_HOME，在 local.properties 指定本机 SDK 路径（不进入源码交付包）。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug --no-daemon
```

已有本地 Robolectric JAR 时可设置 -ProbolectricDependencyDir=<本机目录>。
测试证据和具体数量以本阶段最终报告为准，不将历史结果当作新结果。

## 数据与限制

复用 priority、priorityOverride、sortOrder、createdAt；schema v4 未变，不需要 4→5 的结构迁移。既有 1→2→3→4 迁移保留，需验证真实旧库重开及读写。

原有重复规则、单日例外、历史、草稿和小组件保留。原始 0.4.0 项目及交付物不改动。
本地源码 ZIP/APK/报告/SHA-256 交付，不使用 GitHub。

DailyFlow 是独立开发应用，早期参考第三方应用功能与结构，不是官方版本或完整复刻。第三方 APK、反编译内容、原始研究证据和私钥不进入本源码包。
用户已决定不用手机、ADB 或模拟器验证；主机测试不构成澎湃OS或真实启动器兼容性证明。
离线 lifecycle-livedata:2.8.7 解析问题仍是已知环境缺陷，本阶段使用原有官方仓库正常联网构建。
