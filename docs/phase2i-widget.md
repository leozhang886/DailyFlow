# Phase 2I 小组件

升级前残留的旧回调缺少 completionFormat=2，只允许触发刷新，不写任务。新增专项断言先在旧入口复现失败，再验证协议门禁；当前布局使用含完整身份的独立私有广播。

版本 0.8.0-widget-enhancement / 9，数据库保持 Room v5。正式基线是 0.7.0 audit-fix2；原 526 项测试逐字保留。

Glance 1.1.1 Responsive 档位为 180×200、240×280、320×380、420×520 dp。推荐中尺寸，常规字体分别最多 1、3、5、8 行。字体放大时减少行数，保留日期、真实计数和打开入口；紧凑尺寸极大字体只显示当月日数，避免把日期截断。Glance 容器直接子项有限，任务行使用独立 Column，防止尾部被截断。行按钮至少 48 dp；标题与完成按钮分开。大尺寸在有空间时显示高优先级和真实提醒时间。

任务来自现有 Repository / DAO / 重复规则引擎，使用 App 默认手动排序及其稳定次级顺序。页面临时搜索、筛选、排序不成为小组件的独立持久偏好。不为了未完成优先而改写手动顺序。

完成是设置快照中的目标状态，事务同时比较任务、日期、原完成状态和 stateRevision；并非反转数据库当前值。相同旧快照重复到达只提交一次。刷新后明确点击新的撤销按钮则是新的有效操作。广播 data 包含组件 ID、任务、日期、版本及目标，避免仅依靠 extras 或视图位置区分 PendingIntent。Receiver 非导出，Glance SendBroadcastAction 创建不可变 PendingIntent；有效组件 ID 必须属于本 Provider。ID 0 是 GlanceRemoteViews 的框架离屏组合身份，不是 Launcher 组件；同样受私有 Receiver 的系统边界保护。

有订阅者时，各 Glance 会话共用一条 Room 状态流；没有订阅者即停止上游并清除重放数据。日期或系统事件会重新订阅。错误、未完成恢复和安全阻断读取持久状态并提供打开 App 处理入口，隐藏不可靠任务按钮；点击提交前在提醒协调锁内再次检查。提醒错误修复需在 App 数据管理中进行，小组件不会自动消除 ERROR / RESTORE_PENDING。

应用写入、完成/撤销、手动刷新、系统日期/时间/时区、重启、升级与组件生命周期驱动更新。午夜使用既有非精确闹钟；一小时唯一周期工作作为补偿，不再叠加 Provider 的 30 分钟更新。更新突发请求合并；广播只排队，任务点击的后台窗口限制为 8 秒。已提交数据始终从 Room 重读，不用乐观完成标志。恢复线程确认前强制执行保留原件的数据库读取检查，只有匹配的恢复 token 才能在同一协调锁内确认并继续同步。

主机测试覆盖生产 Glance 转换的 RemoteViews、Android View 测量/点击、Room 原生 SQLite 和生产状态流。生成 PNG 是 Robolectric 测量后绘制的离屏证据。实际 Launcher 的尺寸协商、跨进程点击、Doze、厂商电池限制、进程回收、重启和跨午夜时效未验证，不承诺即时更新。旧版 Android 的响应布局选择可能更保守，极大字体降级为摘要和打开入口。

完整测试必须分三次 Gradle 调用：运行除 Round2RestartPrepareTest / Round2RestartVerifyTest 外的所有测试类；在全新 app/build/round2-restart-fixture 上单独运行 Prepare；另一个 Gradle/JVM 单独运行 Verify。每阶段保存 JUnit 并按类名、方法名去重。不要删除旧证据目录以强行重跑，改用新的源码解压副本。

API 核对使用固定版本官方源码，而非假定最新 API 可用：

- https://dl.google.com/dl/android/maven2/androidx/glance/glance-appwidget/1.1.1/glance-appwidget-1.1.1-sources.jar
- https://developer.android.com/develop/ui/compose/glance/build-ui
- https://developer.android.com/develop/ui/compose/glance/user-interaction
