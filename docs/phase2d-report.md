# DailyFlow Phase 2D 开发与验证报告

2026-10-27，Asia/Hong_Kong。开发侧完成，提交审阅，不自动进入 2E。新试用版本 0.3.0-repeat-history（versionCode 4）；156/156 主机测试通过，0 failures、0 errors、0 skipped；Debug APK 构建、Android Lint、包名/签名/权限校验通过。未进行模拟器、真机或独立复跑验收。

## 本轮实现

- 重复管理：列出系列初始规则和生效版本；每天/每周可设置间隔（界面 1—365）、周几、生效日期、可选结束日期。
- 规则从所选日期起生效，事务内拒绝早于今天/系列开始日；保留之前版本，替换该日及以后的未来版本，保存前明确确认。未改动的表单不能空保存，避免重置间隔起点。
- 单日例外：区分内容修改和单次删除，可确认清除覆盖或恢复该日任务。清除覆盖保留完成状态；恢复删除回到未完成，无法重建旧版本单次删除时已移除的完成记录。
- 历史记录：列表顶部新增入口，按月查看今天以前的每日任务及完成状态，可打开对应日期详情；查询限制为 1—31 天，包含跨年/闰日回归。
- 草稿恢复：任务和规则表单接入 SavedStateHandle；保留内容、原值、日期、时间、优先级、范围、规则和必要修订号。恢复草稿不写入任务数据库，保存/丢弃后清除。规则脏草稿也受桌面导航保护。
- 文案与 Lint：单次重复删除提示可从例外管理恢复，并说明完成记录不能恢复；XML 占位文案改为资源；补齐系统云备份和设备转移排除配置，延续纯本地方案。

新建仍可直接选择基础每天/每周重复，创建后在重复管理中细调间隔、周几与结束日。不支持月/年规则或普通任务与重复系列的类型转换，未新增提醒、统计、云同步或备份功能。

## 数据与历史保护

schema v4 仅新增 recurrence_versions，保留原 recurrence_rules 与全部旧表，通过显式 MIGRATION_3_4 升级；旧 v1/v2/v3 schema 原件不变，没有清库或破坏性迁移。v3 带数据升级验证任务、优先级、完成状态、单日例外和 stateRevision，随后保存新版本并重开数据库；既有 v1/v2 迁移用例继续通过。

日期查询使用该日前最新规则版本，新间隔以生效日/所在周为起点。已完成或存在单日例外的日期保留独立实例，避免新规则使其静默消失；已单次删除则继续隐藏。规则结束后保留的完成实例仍允许单次内容编辑，已有完成状态不变。

规则修改与恢复递增原 stateRevision，并通过 UpdatingTaskRepository 请求全部小组件刷新。小组件继续只读取同一 Room；原日期/完成值/修订号事务保护和真实 Glance 点击回归全部保留，没有第二份完成状态。

历史页是当前定义和规则版本派生的每日清单，不是不可变内容审计快照。明确选择“整个系列（包含历史）”进行内容编辑或删除，仍会影响历史内容；普通任务明确改日期仍沿用原完成状态移动语义。规则界面“从生效日起”与整个系列内容操作保持分离，不可混用。

原 115 项测试源文件、v1/v2/v3 schema 与 0.2.1-widget APK 的 SHA-256 均保持不变，见 evidence/phase2d/baseline-verification.json。旧 APK 保留在 deliverables，不代表能带数据回退读取 schema v4。

## 自动测试

| 测试组 | 数量 | 实际覆盖 |
| --- | ---: | --- |
| 原有 Phase 2C-W 全部测试 | 115 | 任务/规则/数据库/MVVM/Compose/Glance 按钮到数据库 |
| PlanningRepositoryTest | 19 | 生效日、日/周间隔、结束日期、历史保留、已完成独立实例、例外恢复、迁移、重开、旧 widget token |
| PlanningViewModelTest | 13 | 校验、确认、取消、失败保留、草稿恢复、导航保护、月份边界、禁止空保存 |
| PlanningComposeTest | 7 | 实际界面→Room 规则保存、确认取消、例外恢复、覆盖清除、历史详情、丢弃、空保存禁用 |
| DraftRegistryRestorationTest | 2 | 实际 Activity SavedStateRegistry 保存/销毁/重建，恢复两类表单且不提交数据 |
| 合计 | 156 | 0 失败、0 错误、0 跳过 |

最终实际命令：

~~~text
node scripts/build-local.mjs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --online -ProbolectricDependencyDir=[LOCAL_PATH]
~~~

最终日志：evidence/phase2d/07-delivery-final-regression.log，BUILD SUCCESSFUL in 2m 21s。JUnit 原始 XML、汇总、源码快照与 Lint 报告同目录。构建仍校验英文路径源码镜像；最终源码文件与所测快照无漂移。

首轮序列查询中的 suspend 调用未能编译，已改为事务内显式日循环；原始失败日志保留。迭代中补充了规则结束后已完成实例编辑、禁止空保存及删除恢复文案，最终完整回归针对这些修改后的源码，没有忽略或删除失败测试。

Android Lint：0 Error/Fatal、18 Warning（依赖更新建议 14、旧系统忽略新尺寸属性 2、Overdraw 2），较 0.2.1 的 21 条减少 3 条。修复 DataExtractionRules 和两处 HardcodedText；没有为去掉版本建议整体升级工具链，也未宣称零警告。

## APK 与校验

| 项目 | 实测结果 |
| --- | --- |
| 文件 | DailyFlow-0.3.0-repeat-history-debug.apk |
| 包名 | com.dailyflow.app |
| versionCode / versionName | 4 / 0.3.0-repeat-history |
| minSdk / targetSdk | 26 / 35 |
| APK SHA-256 | 18ca15ffcf918252c764a82073deadcd42fa9dc2ac98866ac78c8fe88a0a71ab |
| 签名证书 SHA-256 | f7502fdfc74a6d3206ddf9646c37a65fb778675d5c89e8331b7147b0f4db0ff2 |
| 签名验证 | apksigner 通过，v2，与 0.2.1 一致 |
| 权限 | RECEIVE_BOOT_COMPLETED、WAKE_LOCK、ACCESS_NETWORK_STATE、FOREGROUND_SERVICE、应用私有接收器权限 |

无 INTERNET、通知或精确闹钟权限。WorkManager 依赖声明的权限保持不变，本轮未启动常驻前台服务或网络同步。aapt、apksigner 与合并清单证据为 evidence/phase2d/apk-*.txt。最终 Debug 包约 11.8 MB，项目产物与实际构建 APK 哈希一致。

## 风险与未验证项

1. 本机 SDK 无 emulator；未执行模拟器、设备仪器化测试或澎湃OS/实际启动器验证，未使用 ADB，未要求用户逐项点击测试。
2. Activity SavedStateRegistry 主机重建测试不是设备系统实际杀进程。保存状态只在系统提供已保存任务状态时恢复；强制停止、移除任务、重启、清除数据、卸载后不承诺恢复。合法表单受控保存，异常或大于 32KB 的编码草稿安全舍弃，不是永久草稿库。
3. 午夜刷新、后台重启/升级与省电/OEM 调度仍未设备验证；旧日期按钮保护保留，不能承诺固定刷新时延。真实桌面多实例显示时序、字体缩放、手势、软键盘及视觉布局也未验收。
4. 历史查询每月最多 31 天，但大量长期系列下的性能尚未做压力测试；历史内容不是不可变审计日志。
5. 单次删除恢复为未完成，无法推断旧完成记录。清除覆盖可能使不再符合规则且未完成的实例消失，确认框会提前说明；整个系列删除仍不可恢复。
6. 若规则草稿期间其他操作改变修订号，保存会安全拒绝并保留草稿，需退出后重新打开；不会覆盖较新状态。
7. 这是 Debug 试用包，不是正式稳定版。相同签名和递增版本号满足覆盖升级的静态条件，但设备升级未实测。不要卸载升级；旧 APK 不保证能打开已升级的 v4 数据库。私钥不进入源码包。

## 本机交付与边界

按用户偏好直接保存到项目的 deliverables：新版 APK、源码 ZIP、报告、测试记录、校验文件及完整交付 ZIP；0.2.1 APK 保留。源码可由 Android Studio 打开，排除缓存、数据库、签名私钥、本机配置及原始逆向材料。

Phase 1 仍为“静态研究范围完成，真机验证由用户主动豁免”；A—J 为“未执行，用户决定跳过”。没有新增原应用 E1，不操作原应用或手机，不修改原始研究证据。未自动进入 Phase 2E。

产品语义详见 decisions.md ADR-021—025。框架参考：[保存 UI 状态](https://developer.android.com/topic/libraries/architecture/saving-states)、[Auto Backup](https://developer.android.com/identity/data/autobackup)、[Android 12 备份变化](https://developer.android.com/about/versions/12/behavior-changes-12)。这些文档不代替本项目的实际设备证据。
