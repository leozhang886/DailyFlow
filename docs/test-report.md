# DailyFlow Phase 2C 自动测试记录

2026-10-27，Asia/Hong_Kong。最终：76 tests，0 failures，0 errors，0 skipped；Debug APK 构建成功。开发侧完成，不代表独立审计或设备验收通过。

| 测试类 | 数量 | 范围 |
| --- | ---: | --- |
| RoomTaskRepositoryTest（原有） | 21 | CRUD、事务、每日状态、例外、重开持久化 |
| RecurrenceEngineTest（原有） | 19 | 规则、日期边界 |
| DailyViewModelTest（原有） | 3 | 每日状态、错误传播 |
| FoundationActivityTest（原有） | 2 | Activity 与 Room 接线 |
| MetadataRepositoryTest（新增） | 8 | 时间、优先级、单次覆盖、日期移动、校验、v1→v2 带数据迁移 |
| TaskInteractionViewModelTest（新增） | 12 | 校验、取消、保存失败重试、范围、跨时区日历、加载失败重试 |
| TaskUiDatabaseIntegrationTest（新增） | 4 | 实际 VM→Room→Flow 刷新、单次修改/删除、取消 |
| CoreComposeInteractionTest（新增） | 7 | 实际 UI 节点输入/点击：创建、放弃草稿、单次编辑、日历取消、删除、完成撤销、整系列删除 |
| 合计 | 76 | 全部通过，无跳过 |

原有 45 项测试源文件和 schema v1 哈希保持不变：evidence/phase2c/baseline-verification.json。

## 实际执行

本机 JDK 21、Gradle 8.9、AGP 8.7.3、Kotlin 2.0.21、SDK 35，离线运行。构建脚本校验源码后使用英文路径镜像，规避中文路径兼容问题。

~~~text
node scripts/build-local.mjs :app:testDebugUnitTest :app:assembleDebug -ProbolectricDependencyDir=[LOCAL_PATH]
~~~

最终日志 evidence/phase2c/11-isolated-host-regression.log：BUILD SUCCESSFUL in 50s。JUnit 原始 XML 位于 junit-results/；汇总 test-summary.json；构建源码快照 source-snapshot.json，均位于同一 evidence/phase2c 目录。

## 失败与修复记录

初期存在 Compose 控件名称、测试依赖版本和测试扩展导入错误，已修复。Compose 单用例通过后，整组曾在 Robolectric 等待 UI 空闲时超时；保留 08/10 与 checkpoint 日志。显式 PAUSED looper 后仍需按测试类分离 JVM；最终全量运行通过，没有删除或跳过失败用例，原有测试未改写。

Compose 主机测试使用真实应用 UI 与 Room 数据库；native SQLite 在宿主机运行，不等于 Android 模拟器或真机。不能证明实际软键盘、手势、绘制、OEM 行为和系统进程恢复正确。

## 未执行

SDK 无 emulator；没有 Android 模拟器、仪器化 UI 或红米真机结果。没有使用 ADB。未进行性能、可访问性扫描、多字体/大小屏和视觉截图回归。日历选择提交、时间输入边界的端到端 UI 覆盖仍待扩展；已有日历 UTC/跨时区检查与取消 UI 测试。进程终止后恢复未保存草稿未实现。

APK 包名、版本、API、签名、权限校验通过，证据为 evidence/phase2c/apk-*.txt。
