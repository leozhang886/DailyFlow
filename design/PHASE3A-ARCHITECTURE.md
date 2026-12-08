# Phase 3A 架构设计

## Phase 3A-1 当前变更（2026-11-18）

仍使用同一个Room数据库、任务Repository和提醒/Widget系统。新增calendar模块、设置中的年度数据页面、三张年度表、已完成内容快照，以及必要的v6安全/备份合同适配。完整月周日视图和高级规则执行未进入本阶段，不新建第二套任务存储。

三项冻结决策：缺失月日跳过；起止日期均包含、结束可空的本地日期范围；完成标题、备注、日期、时间受保护。详细字段、校验和兼容语义统一见[当前数据模型](PHASE3A-DATA-MODEL.md)，避免多份描述漂移。下文保留3A-0时点记录；原文件在evidence/phase3a-1/before，不覆盖历史证据。

## 3A-0 保留记录

状态：Phase 3A-0 设计稿，2026-11-17。生产源码未修改。文中新增类和接口均为建议名称，不表示功能已经实现。

## 真实项目结构

项目只有一个 Android 模块 `:app`。192 个源码包文件包括 58 个生产 Kotlin 文件、87 个测试 Kotlin 文件、1 个可选主机渲染探针、5 份 Room Schema 和资源/构建/文档等文件。完整清单见 [结构证据](evidence/source-inventory.json)。

| 路径，均相对 `project/` | 现状与复用方式 |
| --- | --- |
| `app/src/main/java/com/dailyflow/app/domain/`，4 文件 | Task、RecurrenceRule、TaskOccurrence、TaskRepository、RecurrenceEngine、排序/筛选；保留实例身份 `(taskId,date)` |
| `.../data/`，5 文件 | 10 表 v5、DAO、RoomTaskRepository、写后更新包装；仍是任务事实来源 |
| `.../ui/`，14 文件 | DailyViewModel、PlanningViewModel、任务表单/详情、历史、规则、备份页；日历进入已有任务操作，不另建任务库 |
| `.../reminders/`，7 文件 | 配置/覆盖、去重账本、唯一闹钟游标、串行协调器及 Android 调度；沿用投递状态和失败语义 |
| `.../widget/`，8 文件 | Glance 布局、快照、按钮校验、刷新 Worker、日期事件；沿用现有响应式布局与点击保护 |
| `.../backup/`，18 文件 | 格式、暂存、封存、租约、完整性、低磁盘、救援、同步；扩展结构合同，不改 WAL 保护原则 |
| `MainActivity.kt`、`DailyFlowApplication.kt` | 导航、冷救援、首次建库恢复及装配入口 |
| `app/src/test/` | JVM、Native SQLite、Robolectric、Compose/Glance、跨进程与故障夹具 |
| `app/src/hostRenderProbe/` | 显式属性才加入测试，不进入正式 APK，不是设备验证 |

旧 `docs/architecture.md` 等文件保留历史阶段标题和边界，不能以这些历史说明替代当前源码分析。

## 已有能力及限制

`Models.kt:28–44` 已支持 DAILY/WEEKLY、间隔、指定星期和结束日。`RecurrenceEngine.kt:9–25` 按实际天数及周一锚定周计算，不生成永久未来实例。每隔 N 天、N 周不是新引擎需求；应扩展表单和覆盖边界。

`TaskDao.kt:7–26` 的日查询选择日期之前最新的 recurrence_versions，并以 effectiveFrom 作为该版间隔锚点。`RoomTaskRepository.kt:41–50` 只允许从今天/系列开始日起改规则，替换此后版本，保留更早版本。已完成或有明确例外的实例可以独立保留，删除例外优先隐藏。`task_day_states` 保存完成事实，不保存所有发生日。

日历目前是 Material 3 日期选择器（`TaskDialogs.kt:36`），不是有任务数量的月历。`PlanningViewModel.kt:22–25` 只看今天以前的月历史，Repository 历史查询限制 1–31 天。周历、42 格月历不能直接调用它并放宽原限制。

我认为主要限制有三处：

- 发生日判断存在于 Room 日解析/写前有效性校验和 ReminderSnapshot 两条路径，分别调用旧引擎。新增规则如只接到日历，会造成提醒与清单不一致。
- `ReminderPlanner.kt:40–59` 对重复任务只枚举未来 366 天。新增闰日年重复后不能把“窗口内找不到”当成系列已结束。
- 历史不是不可变内容日志。系列内容编辑更新 tasks，已有已完成日期的标题/备注随之改变；规则版本保护与内容快照是两回事。完整系列删除当前也按明确确认级联删除，不能暗中改掉既有语义。

## 扩展路径

```mermaid
flowchart TD
  C[月历 / 周历] --> Q[TaskRepository 范围读取]
  D[既有日清单 / 历史 / Widget] --> O[统一发生日解析]
  Q --> O
  R[ReminderSnapshot] --> O
  O --> E[扩展 RecurrenceEngine]
  E --> K[年度日历只读快照]
  O --> DB[同一个 Room 数据库]
  K --> DB
  I[年度文件预览与导入] --> T[事务切换年度版本]
  T --> DB
  T --> S[现有提醒协调 + 持久待同步标记]
  S --> W[Widget 刷新请求]
```

建议新增 CalendarRepository/CalendarDao 和纯函数 CalendarDayClassifier；引擎只接受已经读取的年度快照，不在纯日期计算中打开数据库或读取文件。新增 `OccurrenceResolver` 集中规则选版、锚点、例外及保留完成记录逻辑，返回 MATCH、NO_MATCH 或 UNKNOWN_CALENDAR。ReminderSnapshot 共用发生日决定，再按原规则排除已完成、已投递、关闭提醒的实例。

旧 `occursOn(start,rule,date)` 对 DAILY/WEEKLY 的行为与断言保持；新上下文接口不能把 UNKNOWN 隐式转为 false。生产的三个旧调用点（RoomTaskRepository 第19、70行，ReminderPlanner 第33行）需在后续阶段一并接入。UI、提醒和 Widget 不各自实现节假日判断。

任务写入继续通过 `UpdatingTaskRepository → ReminderAwareRepository → RoomTaskRepository → Room`。前两层分别负责写后刷新和协调提醒。日历导入不是任务写入，必须显式进入同一个协调入口，不能假定这些包装器会自动拦截新 DAO 操作。

## 日历读取和交互

新增受限 `observeRange(from,to)` 或等效日摘要接口，范围上限 42 天，保留旧历史接口 31 天合同。以 Room 表失效信号和年度日历变更共同触发，在同一读事务中解析整个范围。不能仅观察 tasks 的数量，也不能在 VM 内只读一次日历年份。

月视图按周一开头显示完整月份及相邻填充日期；每天展示实际日期、未筛选的总数/完成数、日类型及节日名称。用户的清单搜索条件不改变日历事实计数。点击日期进入同一个 DailyViewModel 日清单；周视图展示七天任务、日期切换和对应日期快速新建；日视图复用原新建、详情、编辑、完成、撤销、删除、全局排序。

计数使用 `(taskId,date)` 去重，不把版本行数算成实例数。未知年度涉及的工作日/休息日系列另有“待确认规则”数量，不能把已知部分的 0/0 或全部完成伪装为完整结果。日/周/月与 Widget 都显示相同缺失原因；不把历法缺失混成数据库损坏。

新增 CalendarViewModel 仅保存模式、所选日期、显示月份及滚动位置，任务内容仍从 Repository Flow 读取。月切换用 flatMapLatest/查询代次拒绝旧结果覆盖新月份；旋转和重建通过 SavedStateHandle 恢复导航状态。沿用草稿导航保护，点击日期不应丢弃未保存表单。

窄屏和 300% 字号下不缩小系统字体。七列日期无法保留可点区域时采用可横向滚动的完整月格，并提供逐日文本浏览；保留日期、完整计数和进入当天入口。颜色之外提供“补班/休/未知”文字与语义。主机语义断言不等于 TalkBack 实机验证。

## 导入后的联动和崩溃边界

年度数据在同一事务中写入新数据集、切换活动版本、增加年度 revision、使受影响工作日/休息日系列的 stateRevision 失效，并设置 pendingSyncRevision。完成状态、既有例外、投递账本不改写。查询一律读事务快照，不能出现半个旧年度、半个新年度。

提交后重排提醒并请求 Widget 更新。持久标记保证提交与排队之间崩溃后还能补做；冷启动/维护检查标记，后台操作按 revision 幂等，只有当前代次可清除标记。不能用 RESTORE_PENDING 表示年度导入，不能覆盖恢复日志或恢复前快照。

沿用既有锁顺序：数据文件操作租约在外、ReminderEngine 协调锁、Room 事务在内；不能在 engine.exclusive 内再次调用会取同一锁的 reconcile/mutate。系统操作在事务提交后执行。失败显示“日历已导入、同步待重试”，不把排队或系统接受误报为通知送达、桌面已渲染。

下一发生日算法需在引擎层提供有界求解结果（找到、无未来实例、缺年度、超出可表示日期），每日/每周走现有算术；月/年直接按月年跳转，工作日/休息日只扫描已知年度或返回缺年。维持既有维护唤醒与唯一游标，不重写投递状态机，不无限扫描到9999年。

## 已确认的产品语义

用户于2026-11-17确认：月末/闰日缺失时跳过该月或该年，保留原目标月日；自定义范围为一段包含首尾的起止日期，范围内按规则执行；保护已完成时的内容，旧版无法还原的内容明确标注。因此v6设计纳入 completed_occurrence_snapshots，目标为14张用户表，不增加多区间模型或月末顺延选项。

三项产品选择已解除待定状态，6.json仍需在后续实现时由Room生成并验证。本次只更新设计及校验记录，不执行迁移、不进入3A-1。

原设计已保存在确认记录目录的before子目录；[用户选择记录](evidence/design-decisions-20261117-145455/USER-DECISIONS.json)和[本次文档与源码校验](evidence/design-decisions-20261117-145455/VERIFICATION.json)与原3A-0基线核验分开留存。

不引入新框架、节假日网络 API、第二套任务数据库或通用规则语言。


## Phase 3A-1 冻结补充（2026-11-17）

已获授权进入3A-1，原文“未进入/未实现”描述3A-0交付时点。缺失月日固定SKIP；范围为起止均包含、结束可空的单区间。最高优先级历史要求进一步明确：已完成标题、备注、日期及完成时间保留；重复系列删除改为停止未来，不再级联删除历史。完成内容快照加入completedAt，tasks新增stoppedFrom以记录停止边界；14张表总数不变。旧记录的当前可读内容标LEGACY_CURRENT，不伪造完成时内容。3A-1同时实现必要历史保护，完整月周日视图及高级规则界面仍不进入本阶段。
