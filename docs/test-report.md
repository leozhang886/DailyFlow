# DailyFlow Phase 2D 测试报告

2026-10-27，Asia/Hong_Kong。最终 156 tests，0 failures，0 errors，0 skipped。原 115 项不变，新增 41；Debug APK 与 Android Lint 构建成功。开发侧执行，未独立复跑、未设备验收。

| 测试类 | 数量 | 结果 |
| --- | ---: | --- |
| MetadataRepositoryTest | 8 | 通过 |
| PlanningRepositoryTest | 19 | 通过 |
| RoomTaskRepositoryTest | 21 | 通过 |
| TaskUiDatabaseIntegrationTest | 4 | 通过 |
| RecurrenceEngineTest | 19 | 通过 |
| FoundationActivityTest | 2 | 通过 |
| CoreComposeInteractionTest | 7 | 通过 |
| DailyViewModelTest | 3 | 通过 |
| DraftRegistryRestorationTest | 2 | 通过 |
| PlanningComposeTest | 7 | 通过 |
| PlanningViewModelTest | 13 | 通过 |
| TaskInteractionViewModelTest | 12 | 通过 |
| WidgetHostTest | 16 | 通过 |
| WidgetRepositoryTest | 23 | 通过 |

最终日志：evidence/phase2d/07-delivery-final-regression.log（BUILD SUCCESSFUL in 2m 21s）。JUnit XML、汇总、基线对照、构建源码快照和 Lint 原始结果均在同目录。原测试、schema v1/v2/v3 及 0.2.1 APK 字节不变。

新增数据库测试验证从生效日起的版本、历史保护、日/周边界与结束日、已完成/单次例外保留、恢复、旧 widget token、v3→v4 有数据升级及数据库重开。新增 ViewModel、实际 Compose→Room 和 Activity 保存状态注册表测试验证交互与草稿恢复。原 Glance 实际按钮→广播→Room 的完成/撤销测试继续通过。

Lint：0 错误、18 警告（依赖建议 14、UnusedAttribute 2、Overdraw 2）。已处理 DataExtractionRules 和 2 处 HardcodedText。首次编译失败及后续修复记录保留，没有跳过失败用例。

未执行 Android 模拟器、真机、实际桌面、真实系统杀进程/重启/后台调度、性能/可访问性和视觉回归。Activity 重建与注入时钟不能替代这些检查。未使用 ADB 或修改设备/宿主系统日期。

更多语义、APK 校验值、测试边界及交付见 [阶段报告](phase2d-report.md)。
