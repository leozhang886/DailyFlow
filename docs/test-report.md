# DailyFlow Phase 2C-W 测试报告

2026-10-27，Asia/Hong_Kong。最终 115 tests、0 failures、0 errors、0 skipped。原有 76 + 新增 39；Debug APK 和 Lint 构建成功。开发侧实测，不是独立审计或设备验收。

| 测试类 | 数量 | 结果 |
| --- | ---: | --- |
| MetadataRepositoryTest | 8 | 通过 |
| RoomTaskRepositoryTest | 21 | 通过 |
| TaskUiDatabaseIntegrationTest | 4 | 通过 |
| RecurrenceEngineTest | 19 | 通过 |
| FoundationActivityTest | 2 | 通过 |
| CoreComposeInteractionTest | 7 | 通过 |
| DailyViewModelTest | 3 | 通过 |
| TaskInteractionViewModelTest | 12 | 通过 |
| WidgetHostTest | 16 | 通过 |
| WidgetRepositoryTest | 23 | 通过 |

最终日志：evidence/phase2cw/12-final-regression-apk-lint.log（BUILD SUCCESSFUL in 1m 32s）。JUnit 原始 XML、汇总、源码快照、旧文件哈希对照在同目录。原 76 项源文件与 schema v1/v2 哈希保持不变。

WidgetRepositoryTest：真实 Room/native SQLite，涵盖今日读取、完成撤销、重复按日隔离、App 共用状态、删除、跨天/事务内日期检查、20 个并发重复动作、旧按钮 ABA、多个实例快照/失败继续、重开持久化、v2→v3 带数据迁移、通知、时区/DST、读取/写入失败。

WidgetHostTest：实际 Glance RemoteViews 小/大/空/错误/夜间布局；实际渲染按钮点击→系统广播→ActionCallback→Room 完成与撤销，断言没有启动 Activity；标题点击的 Activity Intent、实际 ViewModel 详情加载、删除后导航、两个原生绑定实例的生产刷新入口、草稿保护和参数验证。多实例刷新适配器记录更新调用和数据库快照，不代表真实 Launcher 两个画面已同步。

Android Lint：0 Error/Fatal、21 Warning（依赖更新 14、新属性旧系统忽略 2、DataExtractionRules 1、Overdraw 2、HardcodedText 2），原始 XML/HTML/TXT 已保留。依赖版本保持与现有工程兼容，本轮使用在线解析新增依赖。

初期失败及修复保留在 01—11 日志：缺少离线缓存、颜色 API 导入、虚拟时钟等待、点击包装节点/主循环和 Glance 注册映射缓存。没有删除、忽略或跳过失败测试。最后完整回归针对最终源码，而非旧 APK。

未执行 Android 模拟器、仪器化设备 UI、实际桌面/OEM/Doze/启动与升级测试；SDK 无 emulator，未使用 ADB。跨天采用注入时钟，持久化采用真实数据库重开，没有修改宿主系统或手机日期。主机测试无法替代视觉、手势、字体缩放、系统强杀恢复和调度时延验证。

更多功能矩阵、校验值及风险见 [本轮报告](phase2cw-report.md)；完整使用说明见 [小组件说明](widget-implementation.md)。
