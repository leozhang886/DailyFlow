# DailyFlow Phase 2D 架构

应用任务界面继续由 DailyViewModel → UpdatingTaskRepository → RoomTaskRepository → Room/SQLite 驱动。新增 PlanningViewModel 与独立管理页面，复用同一 Repository，提供规则、例外和按月历史操作；没有重复实现另一个任务库。

Glance 继续使用同一应用 Repository 和当天查询，按钮仍由事务内日期/预期状态/stateRevision 校验保护。规则变更、例外恢复也通过 UpdatingTaskRepository 请求全部小组件刷新，并增加修订号使旧按钮失效。

schema v4 只增加 recurrence_versions。日查询单次 JOIN 选择日期之前最新的规则版本，采用对应生效日作间隔起点；初始 recurrence_rules 与 v1/v2/v3 schema 保留。已经完成或明确的单日例外可作为规则之外的独立实例保留，单次删除优先隐藏。

历史页按月查询今天之前最多 31 天，依靠 Room 表失效信号更新；不生成永久未来实例。当前是按既有定义派生的日清单，不是内容的不可变审计日志。

任务表单与规则表单的轻量版本化编码由 SavedStateHandle 保存，通过真实 Activity CreationExtras 创建，支持系统提供保存状态时的恢复。恢复不提交到任务数据库；损坏/超大状态安全舍弃。

主机构建仍使用英文路径镜像及逐文件 SHA-256 核验。测试结果与真实设备、启动器和系统进程回收场景分开记账；不使用 ADB。
