# DailyFlow 0.7.0-backup-restore

当前是首轮C级审计后的audit-fix1整改候选，versionCode仍为8、Room仍为5。已修启动时忽略损坏WAL及同步结果误报的调用链，原开发交付与审计证据独立保留。本候选只有开发侧验证，不代表第二轮独立审计通过。见[整改边界](docs/audit-fix1.md)。

完全本地Android每日清单，com.dailyflow.app，versionCode 8，Room v5。Kotlin、Compose、Room和Glance；无需登录或服务器，无INTERNET权限，不接云推送。

本轮以第二轮独立审计通过的 0.6.0 audit-fix1 为基线。Phase 2H 增加本地备份、合并、完整恢复与损坏库封存救援；开发侧验证不等于独立验收。原312项测试源码和Schema1—5完整保留。操作及数据语义见 [备份与恢复](docs/phase2h-backup.md)。

## 功能

保留任务增删改、完成撤销、重复规则版本、单日例外、历史、草稿、深浅色、小组件及0.5.0优先级/手动排序/筛选/搜索。
0.6.0新增本地提醒：普通任务和单次实例选择本地日期/时间，重复系列设置有效实例当天时间；单日修改/关闭不传播。任务、完成和规则变化同步提醒；通知打开对应实例详情，失效通知安全处理。
通知权限与精确闹钟授权独立；默认关闭提醒，不首次启动索权。精确权限不可用明确使用可能延迟的非精确调度。重启、升级和时区变化会核对未来配置，强制停止不能绕过。

## 构建与测试

保持Gradle Wrapper8.9、AGP8.7.3、Kotlin/Compose插件2.0.21、Room2.6.1、SDK35及原签名配置。JDK21.0.12.1，字节码17。配置本机JAVA_HOME和ANDROID_HOME（或local.properties），不把本机配置/私钥打入源码ZIP。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug --no-daemon --rerun-tasks
```

已有本地Robolectric JAR可传 -ProbolectricDependencyDir。历史测试说明见 [测试说明](docs/testing.md)；本轮实际数量和完整执行记录见外层交付TEST-REPORT.md及evidence。离线lifecycle-livedata:2.8.7解析问题是既有环境限制，不宣称已解决。

## 文档

- [架构与历史演进](docs/architecture.md)
- [数据库与迁移](docs/database-compatibility.md)
- [提醒使用说明](docs/phase2g-usage.md)
- [实现、权限及设备限制](docs/phase2g-implementation.md)
- [构建说明](docs/build-guide.md)
- [版本历史](docs/version-history.md)

DailyFlow是独立开发应用，早期参考第三方功能与结构，并非官方版本或完整复刻。源码不包含第三方APK、反编译/REA材料、用户数据库或私钥。采用本地ZIP/APK/报告/SHA-256交付，不执行GitHub操作。
不连接手机、不使用ADB或模拟器；主机测试不证明澎湃OS/真实启动器/实际通知准点性。开发完成不等于独立审计通过，Phase2H须等待独立审计。
