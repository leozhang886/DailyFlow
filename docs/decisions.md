# DailyFlow 独立实现决策

2026-10-27，用户授权进入 Phase 2。以下规则是独立产品设计，不作为指尖时光行为结论。

- ADR-001：Phase 1 只验收静态研究范围，用户主动豁免 A—J；不再调用手机 ADB。历史截图和 E2/E3 原始证据不删除、不伪造。
- ADR-002：日期采用 java.time.LocalDate，并以 epochDay 存储；完成状态唯一键为 taskId + date。创建/更新时间使用毫秒时间戳，二者不混用。暂不实现时刻提醒，不需要精确闹钟及通知权限。
- ADR-003：Task 保存定义；可选 RecurrenceRule 保存 DAILY/WEEKLY、正整数间隔、周几掩码和可选结束日期；Category 可选；TaskDayState 只在实际完成时保存；TaskException 保存单次标题/备注覆盖或单日删除。绝不预建未来实例。
- ADR-004：每日从 startDate 起每 interval 天；每周以周一为周起点，第一周按 startDate 截断，每 interval 周匹配所选周几；结束日期包含当天。跨月、跨年、闰年按 LocalDate 运算。无月度或年度重复，避免未经设计的月底政策。
- ADR-005：单次编辑仅覆盖标题/备注，不移动该次发生日期；系列标题/备注修改影响未覆盖的全部日期（包含历史），完成日期不变，已存在单次覆盖仍优先。改变整个系列日期/规则暂不开放，待单独设计历史保留策略。
- ADR-006：删除单个重复实例只写当天例外并移除当天完成记录；删除整个任务系列级联删除其规则、日状态和例外。非重复任务“删除单次”即删除该任务。分类删除不删除任务，仅将 categoryId 置空。
- ADR-007：Repository 中修改为 Room 事务；日清单由一条 JOIN 查询观察任务、规则、当天状态及例外，经纯规则函数过滤，避免多个 Flow 拼接产生不一致快照。排序依次为 sortOrder、createdAt、id。
- ADR-008：数据库 v1 导出并保留 Room schema；不使用 destructiveMigration。当前没有 v1 到后续版本迁移，不把开库/重开库测试当作跨版本迁移通过。
- ADR-009：应用包名 com.dailyflow.app；minSdk 26、compile/target 35；无网络权限、无登录、无原应用素材，关闭系统备份。构建依赖的联网需求与 App 运行联网权限分别记录。
- ADR-010：先交付基础工程/模型增量；基础 APK 不等于完整任务 App。Robolectric 是 Windows 主机 Android 框架测试，不能替代模拟器或红米真机测试。

## Phase 2C 追加决策（2026-10-27）

- ADR-011：时间为可空的“当日第几分钟”（0—1439，空值为全天），仅用于展示，不调度提醒；优先级为普通/低/中/高。单日例外区分“继承时间”和“明确清空为全天”，防止空值覆盖失效。
- ADR-012：schema v2 只追加时间与优先级相关列；明确注册 1→2 迁移，保留 v1 schema；禁止 destructiveMigration。使用冻结 v1 schema 构造含任务、重复规则、完成状态、单日例外的真实 SQLite 库，再由 Room 执行迁移及 schema 校验。
- ADR-013：重复任务编辑和删除先展示范围；默认仅这一天，整个系列包含历史，必须明确选择并看到警示。此处延续 ADR-005 / 006 的系列语义，不隐式推广单次内容。系列编辑加载原定义，不能把当前单日覆盖误当成系列值。系列改动仍保留既有覆盖的优先级。
- ADR-014：非重复任务可修改日期，移动其原有完成状态；重复任务在 2C 锁定发生日期和既有规则，规则重排与历史保留策略留到 2D。新建支持基础每日/每周选择，不含间隔/截止日的完整编辑器。
- ADR-015：表单保存在 ViewModel，重新组合和同一 Activity 的配置重建使用同一状态；取消有脏数据时先确认。提交中禁用重复提交；失败保留输入并允许重试。未保存草稿的进程死亡恢复尚未实现。
- ADR-016：日历以 UTC 零点毫秒与 LocalDate 互转，避免正负时区导致跨日。表单操作、范围确认和数据库联动尽量在 Windows 主机 Compose/Robolectric 上验证，明确区别于模拟器与物理设备。


## ADR-017：桌面与应用共用完成状态（2C-W）

使用 Jetpack Glance 1.1.1 + WorkManager 2.9.1 复用固定 Kotlin/Compose 工具链。完成状态唯一来源仍为 Room task_day_states，不使用 Glance DataStore 另存完成状态。Glance 只维护系统展示会话。完整可执行回调为 CompleteWidgetAction，调用与 App 相同的 Repository。

## ADR-018：显式目标与数据库快照校验

小组件按钮携带 taskId、具体日期、画面完成值、目标值和 stateRevision。Room 同一事务内再次核对当天、任务有效性、完成值与修订号，再执行明确目标值写入。禁止“读取后取反”。task.stateRevision 每次真正的完成/撤销递增，即使撤销删除了日状态记录仍保留；可防止完成→撤销后旧按钮再次误写。修订号为任务级元数据，不是第二份完成状态；改变其他日期可能让旧按钮保守失效，刷新后再操作即可。

schema 2→3 仅 ALTER TABLE tasks ADD COLUMN stateRevision INTEGER NOT NULL DEFAULT 0。保留 v1/v2 与迁移链；不清库。Long 达上限时拒绝写入，避免回绕。

## ADR-019：刷新与跨天

App 写库成功后通过 UpdatingTaskRepository 请求持久后台刷新，所有放置实例均按同一数据库重读。小组件点击后显式刷新所有实例；仍存活的 Glance 会话使用 Room Flow 观察。后台使用 WorkManager 每 15 分钟、系统 widget 每 30 分钟、日期/时间/时区/启动/升级广播和午夜非精确闹钟兜底，不申请精确闹钟权限。

Doze、强制停止和 OEM 限制可能延迟画面变化，不保证午夜整点刷新；旧日期按钮在服务层和事务内均校验，延迟画面不应导致改错日期。取消/删除最后一个实例时取消周期工作与闹钟。多个实例刷新逐一执行，单个实例失败不会跳过剩余实例；后台失败有有限重试。

## ADR-020：桌面布局与详情入口

响应式 240×280dp（3 条）和 320×380dp（5 条），超出显示“打开全部”，计数基于全部今日任务。完成点击区域 48dp，日/夜配色独立；实际桌面可能有额外留白或字体缩放影响。标题使用 actionStartActivity 直接打开 MainActivity 指定 id/date，独立 Intent data 避免不同任务 PendingIntent 混淆；完成回调不启动 Activity。脏草稿存在时保留当前编辑并提示，避免外部入口丢弃草稿。

依据：[Glance 交互](https://developer.android.com/develop/ui/compose/glance/user-interaction)、[状态与更新](https://developer.android.com/develop/ui/compose/glance/glance-app-widget)、[发布说明](https://developer.android.com/jetpack/androidx/releases/glance)。这些文档提供框架用法，不作为 DailyFlow 的设备通过证据。


## ADR-021：Phase 2D 采用从生效日起的规则版本

规则编辑只允许从今天或未来生效，并且不早于系列开始日；每日/每周、1—365 的界面间隔、周几与可选结束日期均可修改。旧 recurrence_rules 作为初始版本保留，schema v4 新增 recurrence_versions，不重写原表数据。新版本以生效日/所在周作为间隔起点。保存会替换该日及以后的未来版本，保留更早版本，并先明确确认。

任务内容编辑仍沿用原单次/整个系列界面；整个系列内容编辑继续显式提示包含历史。这与新规则编辑的“从生效日起”不同，不能将其混淆。普通任务转为重复、反向转换、月/年规则不属于本轮。

## ADR-022：已完成与单日例外不因规则变化消失

当日有完成记录或未删除的单日例外时，即使新规则不再包含该日，仍保留独立实例。可以单独编辑该实例；清除单日修改后，若不符合规则且未完成，会从清单消失，确认文案明确告知。完成状态仍唯一存于 task_day_states；规则及例外恢复均递增已有 stateRevision，使旧小组件按钮失效后刷新。

单次删除沿用 0.2.1 合约：删除该日完成记录。恢复单次删除恢复为未完成，不能假装恢复不存在的完成证据。清除单日内容覆盖则保留完成状态。整个系列删除仍不可恢复，并包含历史，继续要求明确范围确认。

## ADR-023：历史记录是按月派生的每日清单

历史页展示今天以前的任务，按月最多查询 31 天，保留日期独立完成/未完成状态，并可进入该日详情。规则版本保护生效日前的日程；历史内容不是不可变审计快照，明确的整个系列内容编辑/删除仍可能改变过去的内容。未引入无限未来实例或第二份完成状态。

## ADR-024：任务与规则草稿的系统保存状态恢复

采用 SavedStateHandle + 版本化的小型 Base64 字符串，保存编辑内容、原值、日期、时间、优先级、规则、操作范围和必要版本信息。正常合法表单在大小限制内，编码原始数据上限 32KB；异常或过大的状态拒绝恢复，不能让坏状态导致崩溃。不保存 busy、确认弹窗或假成功状态；恢复草稿不写任务数据库，保存/丢弃后清除草稿。

适用于系统保存任务状态后进行的 Activity/进程重建；不承诺强制停止、移除最近任务、清除数据、卸载或重启后的永久草稿恢复。这不是新增草稿数据库。[官方保存状态说明](https://developer.android.com/topic/libraries/architecture/saving-states)说明了 SavedStateHandle 的能力与限制。本轮有主机 SavedStateHandle 及实际 Activity SavedStateRegistry 重建测试，没有设备系统杀进程测试。

## ADR-025：处理有实际意义的 Lint 警告

延续纯本地与 allowBackup=false，追加 fullBackupContent=false 及 Android 12+ 的 cloud-backup/device-transfer 全域排除；不新增自动备份或恢复功能。将两处 XML 小组件占位文案移至 string 资源。依赖更新提示不通过整体升级工具链来消除；尺寸属性在旧系统忽略有原有 minWidth/minHeight 回退。

依据：[Android Auto Backup](https://developer.android.com/identity/data/autobackup)、[Android 12 备份差异](https://developer.android.com/about/versions/12/behavior-changes-12)。配置与 Lint 通过不代表所有 OEM 已实测遵守。

规则界面没有实际修改时不允许保存，避免空保存意外重置间隔起点；有修改后仍须预览并确认。

## Phase 2E 追加决策（2026-10-28）

- ADR-026：统一独立 Material 3 明暗配色、排版、圆角和间距，以清单内容为中心；手机单列，宽屏约束最大内容宽 760dp。完成/未完成视觉分组仅影响展示，不变更存储排序和业务规则。
- ADR-027：任务/规则保存固定在底部操作区，外层 Scaffold 消费 IME inset，滚动内容消费已分配 inset，避免重复留白；200% 字号或窄屏按钮纵排，保留 48dp 点击目标。错误定位输入字段；实际键盘行为仍以设备验证为准。
- ADR-028：从月度历史打开详情再返回保留月份和列表位置；外部桌面导航清除历史返回路径，脏表单继续阻止丢失。详情跟随所选日期最新任务快照，失效任务不保留可写控件。
- ADR-029：小组件按宽高和字体计算可显示行数，普通字号保留 3/5 条，较大字号减少行数，极大字号允许只展示日期、进度与打开全部。完成/刷新使用原创矢量图标避免字体放大挤压；标题及进度不另存状态。原日期、完成值和 revision 的事务校验保持不变。
- ADR-030：主机语义/布局/原生绘制证据与模拟器/真机分开记录。仅启动模拟器进程、ADB offline、主机 Activity 重建或生成非空 PNG 均不等于设备兼容性验收。不得为获得通过结果自动安装虚拟化驱动、重启电脑或连接用户手机。
