# DailyFlow Phase 2C 架构

MainActivity → DailyFlowApp / TaskScreens / TaskDialogs → DailyViewModel → 既有 TaskRepository → RoomTaskRepository → Room DAO / SQLite。

沿用原有 RecurrenceEngine、日清单单条 JOIN 查询、Flow 更新和日期独立状态。新增 TaskInteractionState / EditorState 管理列表、详情、编辑、操作范围与丢弃确认；复用现有数据库操作，追加必要的 TaskDraft 读写接口。

schema v2 只追加时间、优先级与单日覆盖相关字段，明确注册 MIGRATION_1_2。v1 schema 和原 45 项测试冻结保留。迁移测试以 v1 schema 构造真实 SQLite，再通过 Room 升级校验。

界面状态与每日数据状态分开：任务修改成功后清单依靠 Room Flow 变化更新；操作失败保留输入，不用假成功状态替代数据库结果。完成提交按任务和日期防止重复操作。日期选择使用 UTC 毫秒桥接 LocalDate。

构建保持英文路径工作副本和逐文件 SHA-256 校验；主机 Kotlin、Room、ViewModel、Compose 测试与设备测试分别记账，不调用 ADB。
