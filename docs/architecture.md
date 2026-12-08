# DailyFlow Phase 2C-W 架构

应用界面：MainActivity → DailyFlowApp → DailyViewModel → UpdatingTaskRepository → RoomTaskRepository → Room/SQLite。每日清单继续由 Room Flow 更新，交互草稿仍在 ViewModel 中。

桌面界面：DailyTaskWidget → 同一 Repository 读取本地今天；CompleteWidgetAction → WidgetController → completeFromSnapshot → 同一 Room 事务。标题使用明确 Activity Intent 打开对应日期详情，完成广播不启动 Activity。

UpdatingTaskRepository 在成功提交后请求 WidgetRefreshWorker 更新全部实例。刷新实例由原生 AppWidgetManager 按 DailyTaskWidgetReceiver 组件枚举，再转换为 GlanceId，不依赖 Glance 注册映射缓存。Glance 活动会话直接观察 Room Flow；后台周期工作、系统更新和日期广播恢复展示。

schema v1/v2 保留；v3 只新增 task.stateRevision。每次真实完成/撤销增加修订号；日期、完成值、修订号、任务有效性在同一事务检查。完成记录仍唯一存放于 task_day_states，撤销删除记录；修订号保留，避免旧按钮在完成/撤销后再次误写。

刷新失败不回滚成功提交；单个实例更新失败会继续处理其余实例，后台有有限重试。系统可能延迟非精确午夜/周期调度，动作校验始终与显示刷新分开，不让旧日期影响新一天。

构建使用英文路径镜像并逐文件比对 SHA-256。原 76 项测试源文件及 schema v1/v2 冻结，新增主机数据库、真实 Glance RemoteViews 与回调测试。Android 模拟器和手机执行结果单独记账，不调用 ADB。
