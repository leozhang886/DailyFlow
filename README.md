# DailyFlow 0.8.0-widget-enhancement

Phase 2I 开发候选，来自第三轮独立审计通过的 0.7.0 audit-fix2 正式源码。新增紧凑尺寸、真实完成进度、大尺寸任务信息，以及小组件安全状态、点击身份和刷新改进。本候选须另行独立审计。见[本轮小组件说明](docs/phase2i-widget.md)。

完全本地Android每日清单，com.dailyflow.app，versionCode 9，Room v5。Kotlin、Compose、Room和Glance；无需登录或服务器，无INTERNET权限，不接云推送。

Phase 2H 的备份、合并、完整恢复、损坏库封存救援和 Schema1—5 保留；已验收的 526 项测试源码不变，第三轮额外 6 项测试与证据另存。操作及数据语义见 [备份与恢复](docs/phase2h-backup.md)。

## 功能

保留任务增删改、完成撤销、重复规则版本、单日例外、历史、草稿、深浅色、小组件及0.5.0优先级/手动排序/筛选/搜索。
0.6.0新增本地提醒：普通任务和单次实例选择本地日期/时间，重复系列设置有效实例当天时间；单日修改/关闭不传播。任务、完成和规则变化同步提醒；通知打开对应实例详情，失效通知安全处理。
通知权限与精确闹钟授权独立；默认关闭提醒，不首次启动索权。精确权限不可用明确使用可能延迟的非精确调度。重启、升级和时区变化会核对未来配置，强制停止不能绕过。

## 构建与测试

保持Gradle Wrapper8.9、AGP8.7.3、Kotlin/Compose插件2.0.21、Room2.6.1、SDK35及原签名配置。JDK21.0.12.1，字节码17。配置本机JAVA_HOME和ANDROID_HOME（或local.properties），不把本机配置/私钥打入源码ZIP。

```powershell
.\gradlew.bat :app:compileDebugKotlin :app:lintDebug :app:assembleDebug --no-daemon --rerun-tasks
```

已有本地Robolectric JAR可传 -ProbolectricDependencyDir。历史测试说明见 [测试说明](docs/testing.md)；本轮实际数量和完整执行记录见外层交付TEST-REPORT.md及evidence。离线lifecycle-livedata:2.8.7解析问题是既有环境限制，不宣称已解决。
完整测试需把两个跨 JVM 的 Round2Restart 测试按准备、核验的顺序独立执行，不能直接无序运行全部类；见本轮说明及交付日志中的实际选择器。原断言没有放宽。

## 文档

- [架构与历史演进](docs/architecture.md)
- [数据库与迁移](docs/database-compatibility.md)
- [提醒使用说明](docs/phase2g-usage.md)
- [实现、权限及设备限制](docs/phase2g-implementation.md)
- [构建说明](docs/build-guide.md)
- [版本历史](docs/version-history.md)

DailyFlow是独立开发应用，早期参考第三方功能与结构，并非官方版本或完整复刻。源码不包含第三方APK、反编译/REA材料、用户数据库或私钥。采用本地ZIP/APK/报告/SHA-256交付，不执行GitHub操作。
不连接手机、不使用ADB或模拟器；主机测试不证明澎湃OS/真实启动器/实际通知准点性。开发完成不等于独立审计通过，Phase2I须等待独立审计。
