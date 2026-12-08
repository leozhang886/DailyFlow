# DailyFlow Phase 2 基础架构

Compose / Material 3 UI → ViewModel（StateFlow）→ TaskRepository → RoomTaskRepository → Room DAO / SQLite。

纯 Kotlin RecurrenceEngine 负责 LocalDate 规则与例外组合；Android 数据层负责持久化。Application 只构建本地依赖容器，不开启后台服务。测试分别验证纯规则、Room 实际 SQL/外键/事务和重开数据库。

数据库：tasks、recurrence_rules、task_day_states、task_exceptions、categories。日状态/例外均为 taskId+date 复合主键；所有依赖任务的表级联删除；分类被删除只解除任务关联。详细产品语义见 decisions.md。

本轮 UI 仅为基础壳，后续增量接上创建、编辑、删除与日历交互。未实现功能不显示可点击的假按钮。
