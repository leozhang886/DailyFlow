# Phase 3A 数据模型与日历规则

## Phase 3A-1 当前实施合同（2026-11-17）

本节是3A-1的当前设计依据；后文保留3A-0交付时的分析和计划，涉及“仍为v5、尚未开发”的文字描述当时状态。原文快照保存在evidence/phase3a-1/before，0.9.0正式基线未作为开发目录。

三个产品决策已冻结：月31日及年2月29日缺失时SKIP，不顺延；日期范围为本地日期的单一起止闭区间，结束可空且不得早于开始；已完成标题、备注、发生日期、完成时间受保护。规则编辑不覆盖已完成显示，系列删除停止未来，保留历史和不能确认归属的旧状态。高级月/年规则的执行和编辑界面仍留到后续阶段，本阶段只预留兼容列，不宣称已经支持这些新规则。

实际数据库升级为Room v6、14张用户表。三张年度表为calendar_datasets（不可变来源/版本）、calendar_days（逐日分类）、calendar_years（每地区年度的活动指针和待同步代次）；另建completed_occurrence_snapshots保护已完成内容及completedAt，tasks新增stoppedFrom。旧版十表不删除；规则两表各加monthDay/monthOfYear/missingDayPolicy/calendarRegion，默认NULL/NULL/SKIP/NULL。KSP生成6.json，身份bfada4716d314489956f7f74290c7f5d，不手写假Schema。

迁移不批量复制旧完成行，避免合法20万行旧库因快照膨胀而不可备份。旧完成时间由day_state.updatedAt读取；首次可能改变内容的操作在同一事务按taskId捕获当前可读内容，明确标LEGACY_CURRENT。未曾保存的原始历史内容无法追溯，不能伪称还原。

日类型实际名称NORMAL_WORKDAY、NORMAL_REST_DAY、LEGAL_HOLIDAY、ADJUSTED_REST_DAY、MAKEUP_WORKDAY、UNKNOWN。无已确认年度时工作/休息结果均为null，禁止按星期猜调休。正式完整年度需365/366个唯一日期；普通类型校验星期，特殊日需来源关联。合成夹具有显式标志，正式导入拒绝；从测试备份读到SYNTHETIC数据也保持UNKNOWN。当前不内置未逐日复核的真实年度包。

导入走现有设置中的本地文件选择、来源确认、预览、事务切换和已安装年份列表。文件上限1MiB；严格UTF-8/字段/类型/年份/重复/冲突/内容SHA校验。来源元数据不是官方数字签名，政府HTTPS链接只展示，不联网。完整内容的canonical SHA与原文件SHA分开保存；同版本不同内容拒绝。旧数据集保留，失败回滚；同步失败保留pending代次，真实Worker完成后按代次和datasetId确认。

备份双读format1/schema5与format2/schema6，新写2/6。原V1压缩32MiB、展开64MiB、20万行预算不放宽；V2压缩80MiB、展开72MiB，20万行及单字符串上限不变，容纳旧输入升级新增列的字节开销。未知表/列严格拒绝，不能静默漏备份。旧输入证明逐行逐旧列相等，同时验证新增列默认值及四新表为空；无需另写一份膨胀的规范化JSON。恢复时保留提醒账本并重新建立日历同步代次。

完整恢复增加历史保护检查，事务内再次验证；备份缺少当前受保护历史或同日内容冲突时停止替换、保留两份输入。自动保留额外历史并处理同ID任务图冲突的产品策略仍待用户答复，不能把这个阻断入口描述为已经自动合并。原WAL、SHM、原件封存、低磁盘保护合同继续保留。

当前证据均为Windows主机JVM/Robolectric/Compose状态或布局测试，不能当成真机和真实文件提供者验收。实际最终测试、Lint、独立重建和历史保护结果以Phase3A-1交付报告及逐批execution/JUnit为准，不把本设计段落当作通过证据。

## 3A-0 保留记录

状态：待实施设计，三项产品语义已于2026-11-17确认。当前开发副本仍为 Room v5；设计目标为v6、14张用户表，没有生成或伪造 `6.json`。

## 现有十表

| 表 | 主键与用途 | 保护边界 |
| --- | --- | --- |
| tasks | id；标题、备注、开始日、分类、排序、时间、优先级、stateRevision | 保留所有现有列和取值 |
| categories | id | 原外键 SET_NULL 不变 |
| recurrence_rules | taskId；初始重复规则 | DAILY/WEEKLY 字符串不变 |
| recurrence_versions | taskId/effectiveFrom | 保留过去版本及各版锚点 |
| task_day_states | taskId/date | 完成事实，不是预生成实例表 |
| task_exceptions | taskId/date | deleted、内容/时间/优先级覆盖 |
| reminder_rules | taskId | 系列/普通提醒配置 |
| reminder_overrides | taskId/date | 单日提醒覆盖，false 有独立语义 |
| reminder_deliveries | taskId/date，无任务外键 | 去重/取消账本，不能随任务清理 |
| reminder_alarm | slot=0 | 唯一系统游标及 ERROR、RESTORE_PENDING 等状态 |

日期继续采用 LocalDate/epochDay，时间继续采用本地分钟。日历日期分类根据传入的民用日期，不根据 UTC 时间戳重新猜测一天。系统“今天”和午夜边界沿用现有随设备时区变化的时钟；中国大陆日历按所选日期查表，不静默切换整个应用到北京时间。

## 年度日历：三张新表

建议采用不可变数据集加活动指针，避免更新时覆盖旧来源。数据库仍只有一个。

| 表及主键 | 拟定字段 | 约束和索引 |
| --- | --- | --- |
| calendar_datasets：datasetId TEXT | region TEXT、year INTEGER、dataVersion TEXT、sourceRefsJson TEXT、archiveSha256 TEXT、reviewStatus TEXT、importedAt INTEGER | datasetId 为规范化内容身份 SHA-256；UNIQUE(region,year,datasetId)，历史数据集保留 |
| calendar_days：(datasetId,date) | date INTEGER、dayType TEXT、holidayName TEXT?、evidenceRef TEXT? | datasetId 外键 CASCADE 到数据集；索引(date,datasetId)；日期必须属于该数据集年份 |
| calendar_years：(region,year) | activeDatasetId TEXT、revision INTEGER、pendingSyncRevision INTEGER? | (region,year,activeDatasetId) 复合外键引用数据集唯一索引，NO ACTION；revision 单调递增，溢出拒绝 |

region 本阶段固定 `CN-MAINLAND`，不增加地区设置功能。year 1–9999，与现有任务日期边界一致；每份年度文件恰有365或366个唯一日期。活动指针不允许引用另一年度或地区。数据集只有完整校验后才可激活，不存在边插入边可见的状态。

sourceRefsJson 是有界来源元数据：标题、发布机关、文号、官方 URL、发布日期、适用年度/法规版本、复核说明及可用的来源文件哈希。URL 仅作离线显示与人工核对，不由应用访问。不要把用户任务、设备路径、密钥或诊断原文塞入元数据。

reviewStatus 区分随 APK 人工核对的 BUILTIN_REVIEWED 与用户确认来源的 USER_CONFIRMED；后者不能显示为官方数字签名认证。SHA-256 证明文件一致性，不证明发布者身份。离线条件下不能自动证明任意手工文件真实来自国务院。

旧数据集暂不自动裁剪。未来如确有容量需求，应独立设计引用保护；当前活动、已完成快照引用、备份恢复现场使用的数据集均不可删除。

## 日期分类与工作/休息判断

| dayType | 展示含义 | 工作日结果 | 休息日结果 |
| --- | --- | --- | --- |
| REGULAR_WORKDAY | 已核对年度内的普通周一至周五 | MATCH | NO_MATCH |
| WEEKEND_REST | 普通周六/周日；可带假期名称 | NO_MATCH | MATCH |
| STATUTORY_HOLIDAY | 全体公民法定节日本日 | NO_MATCH | MATCH |
| ADJUSTED_REST | 工作日调休/补假；统称调休放假 | NO_MATCH | MATCH |
| MAKEUP_WORKDAY | 周末补班 | MATCH | NO_MATCH |
| UNKNOWN | 无可用年度、超出覆盖或无法确认 | UNKNOWN_CALENDAR | UNKNOWN_CALENDAR |

UNKNOWN 可以由查询结果表达，不需要为缺失年份写满365行假数据。完整正式数据集不接受用 UNKNOWN 掩盖缺失行；未来未确认年度保持无活动数据。工作日引擎不以 weekday 补齐缺失年度；普通每日/每周/月/年规则独立运行。

dayType 与 holidayName 是不同维度。假期内正常周末可标 WEEKEND_REST 并显示“元旦假期”，不能把整段长假都称作法定节日本日。导入校验必须检查周末补班与星期相符、普通类型与星期相符、节日和调休证据有效且不冲突。特殊法定安排不应被通用“最多连续工作六天”的启发式规则改写。

已有日类型在完整年度内按经复核的官方安排解释；不是只要星期正确就宣称全年已核实。春节等农历对应公历日也必须来自核实来源，不新增自行预测调休或农历库。

### 本轮核对的官方依据

[国务院办公厅2026年安排，国办发明电〔2025〕7号，北京市政府转载](https://www.beijing.gov.cn/zhengce/zhengcefagui/202511/t20251104_4258873.html)可用于验证“元旦假期、1月4日周日补班”等安排；[国务院令第795号及修订后办法](https://app.www.gov.cn/govdata/gov/202411/12/521605/article.html)用于区分法定节日本日与统一调休。核对日期为2026-11-17。中国政府网简体年度正文返回403，改读政府正式转载，没有绕过访问限制。

这些是设计及测试取样的来源核对，不代表已经生产、导入或逐日验收2026年度数据包。本轮不宣称2027年安排发布与否，也不填充任何未经核对的未来日期。仅覆盖全国全体公民安排，不把部分人群半天假、地方或企业制度默认为全国休息日。

## 离线年度文件

建议使用单个有界 UTF-8 JSON 文件 `.dfcalendar.json`，无需新压缩格式和依赖。包括 formatVersion=1、region、year、dataVersion、sourceRefs、按日期排序的 days 和 payloadSha256。payloadSha256 对剔除自身校验字段后、按固定字段顺序/UTF-8/整数及空值规则生成的规范化内容计算，覆盖来源和日期，不能只校验日期而让来源被替换。完整原始文件另存 archiveSha256。

上限建议1 MiB、366天、16条来源、节日名称80字符；这些是待实测的资源上限，不是已实现的防护。严格拒绝重复JSON键、未知关键字段、无效UTF-8、重复或漏日、越年、冲突分类、非法枚举、超长文本、哈希不符和未知格式版本。逐日内容校验与来源复核都需要，不能只验checksum。

流程为读取到应用自有临时副本、验证、预览来源/变化/影响年份、用户确认、在既有租约及协调锁内重新校验原文件身份与年度 revision、事务提交。失败或取消不改变活动年度，保留外部原文件。同一 datasetId 重复导入是幂等无变化；同年不同版本必须预览并重新确认，不能按版本字符串字典序自动覆盖。

内置数据走同一验证器与事务，不在 Room migration 中联网或读外部文件。更新未来年份使用相同手动导入入口；尚无官方数据时拒绝把草拟日期激活为可信年度。导入失败时显示原版本仍在使用；切换成功但系统同步失败单独显示待重试。

跨年的放假安排按每个日期实际所属公历年拆分进入年度包，来源可以引用相邻年度通知。不能因为通知标题写着下一年就把其中上一年日期存进错误的年份；同一日期来自多份官方材料时须先消除冲突。

## 高级重复规则

保留 recurrence_rules 和 recurrence_versions，两表新增相同的规则参数：monthDay INTEGER?、monthOfYear INTEGER?、missingDayPolicy TEXT NOT NULL DEFAULT 'SKIP'、calendarRegion TEXT?。不以 enum ordinal 存储新频率。初始建议新增 MONTHLY、YEARLY、WORKDAY、RESTDAY；DAILY/WEEKLY 保留原字面值及 interval、weekdayMask、untilDate。

| 用户能力 | 规则及锚点 |
| --- | --- |
| 每天 / 每隔N天 | 原 DAILY，沿用实际天差及版本有效日锚点 |
| 每周 / 每隔N周 / 指定星期 | 原 WEEKLY + weekdayMask，沿用周一起点，非按7×24小时 |
| 每月 | MONTHLY + monthDay，首期 interval=1；无对应日期时跳过该月，保留原日号 |
| 每年 | YEARLY + monthOfYear/monthDay，首期 interval=1；无对应日期时跳过该年，保留原月日 |
| 工作日 / 休息日 | WORKDAY/RESTDAY + calendarRegion，interval=1、mask=0，查实际发生日期所属年度 |
| 自定义范围 | 使用 Task.startDate/版本 effectiveFrom 与 untilDate 的单一闭区间，范围内按规则执行，不支持多段或不连续日期 |

月/年目标日期必须显式保存，不能在修改版本的 effectiveFrom 时无意变成另一月日。范围边界含首尾；旧版直到日期的空值表示无结束，不得截断为导入年度末。旧间隔数据原样保留，即使超出现有表单1–365范围也不在迁移中强行压小。

删除例外优先；其后保留完成记录和明确单日覆盖；其余实例才使用该日有效规则及年度数据。缺年返回UNKNOWN，不能丢掉已经提前完成的实例。恢复跳过沿用现有语义：删除时已删除的完成状态不会被凭空恢复。整系列规则变更保留以前版本、完成及例外；单日入口不得调用整个系列变更。

现有 DraftStateCodec 的草稿编码为版本2，只写频率、间隔、星期与结束日。新增参数应使用明确的版本3，继续读取版本1/2的旧日/周草稿并给新参数兼容默认值；不得让月/年参数在页面重建时丢失或变成另一种规则。保持现有长度上限与损坏草稿安全舍弃，舍弃草稿不能修改任务数据库。RuleSettings、ruleLabel 和新建重复选项也必须显式处理每一种频率，不能沿用“不是每天就是每周”的文案分支。

missingDayPolicy在本阶段固定为SKIP，不提供移至月末的选项。例如31日月重复跳过没有31日的月份，下一次仍是31日；2月29日年重复跳过非闰年，不能变成2月28日或3月1日。

## 已完成内容快照：已确认纳入

当前只保存完成状态。按用户确认，新增 `completed_occurrence_snapshots`，主键(taskId,date)，字段 title、note、scheduledMinute、priority、capturedAt、origin、calendarDatasetId?，任务外键CASCADE、数据集引用NO ACTION。它只补充已发生完成记录，不生成未来任务，也不是第二套任务事实库。

新完成在同一事务保存当时解析出的内容及完成事实；系列编辑和后续规则变更不改完成时快照。显式单日编辑修改当前覆盖，不回写已保存的完成时内容。撤销后不能因快照仍存在就显示为已完成，再次完成按当次内容记录。

旧完成记录没有当时内容，不能在迁移时伪造。在首次会改变其显示内容的系列或单日编辑前，先在同一事务封存当前可读内容，origin必须为LEGACY_CURRENT，并与真正完成时捕获的CAPTURED区别。没有快照的旧记录也须标明“旧记录，完成时内容无法还原”，不能以当前内容冒充当时内容。

v6确定包含此表：现有10表加3张年度表和1张完成内容快照表，共14张用户表。备份、恢复、迁移和测试清单均按这一实体集合设计；单区间复用既有起止字段，不引入多区间表。


## Phase 3A-1 冻结补充（2026-11-17）

已获授权进入3A-1，原文“未进入/未实现”描述3A-0交付时点。缺失月日固定SKIP；范围为起止均包含、结束可空的单区间。最高优先级历史要求进一步明确：已完成标题、备注、日期及完成时间保留；重复系列删除改为停止未来，不再级联删除历史。完成内容快照加入completedAt，tasks新增stoppedFrom以记录停止边界；14张表总数不变。旧记录的当前可读内容标LEGACY_CURRENT，不伪造完成时内容。3A-1同时实现必要历史保护，完整月周日视图及高级规则界面仍不进入本阶段。


## 2026-11-18 补充

同年同版本的身份检查覆盖全部归档，不只检查活动版本。预览、事务提交及备份持久化验证均拒绝同版本不同规范内容。新合并的年度也必须重新分配本机revision/pending，不信备份中的已同步标记；相同活动数据的幂等合并保留本机导入信息和代次。完整恢复与损坏救援同样保留新代次，旧ACK不得清掉新状态。

迁移中途SQLITE_FULL的主机测试使用生产迁移SQL和保全打开工厂，检查事务回滚后仍为v5、原任务/备注/完成时间及SQLite完整性不变，再实际升级v6。真实设备满盘和断电不在本轮验证范围。
