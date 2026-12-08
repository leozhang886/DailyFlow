# DailyFlow Phase 2C-W 开发与验证报告

2026-10-27，Asia/Hong_Kong。开发侧完成，提交审阅；不自动进入下一阶段。可用性结论限于源码、构建和主机测试：115/115 通过，0 failures、0 errors、0 skipped；Debug APK 构建成功。没有模拟器或澎湃OS真机验收结果。

## 核心交付

桌面小组件使用 Jetpack Glance 1.1.1，完成/撤销按钮直接走广播回调，将对应日期状态写入现有 Room，不启动 App。不是仅展示清单的静态组件：主机测试实际生成 Glance RemoteViews、点击其 PendingIntent 绑定节点、执行广播并检查数据库完成/撤销结果，同时断言没有启动 Activity。标题点击单独发送任务 id/date 的 Activity Intent。

- 本地当天日期、今日任务、每项完成状态、已完成/全部数量。
- 响应式 240×280dp 显示 3 条、320×380dp 显示 5 条；其余任务通过“打开全部”查看，计数始终使用全部今日任务。
- 左侧 48dp 点击区域完成/撤销；日夜配色；友好空状态、读取失败与重试，不把加载失败显示为成功的 0/0。
- App 内任务操作后请求所有实例更新；小组件操作后显式刷新全部实例；存活会话同时观察 Room Flow。
- 标题进入具体日期详情；任务已删除/移动时提示。桌面导航不丢弃正在编辑的脏草稿。

## 数据一致性

共用 DailyFlowApplication 的 Repository 和 Room。没有另外保存小组件完成状态。按钮参数包括任务、日期、预期完成值、目标值和持久修订号；同一事务内检查当天、任务有效性、完成值和修订号，才写明确目标值。不会对当前数据库值直接取反。

schema v3 只增加 tasks.stateRevision INTEGER NOT NULL DEFAULT 0。每次真实完成/撤销递增，即使撤销删除日状态也不会丢失修订号，可防止完成→撤销后旧按钮再次误写。重复任务状态仍以 taskId/date 唯一保存；完成今天不完成明天。修订号是元数据，不是第二份完成状态。跨天检查也在事务内重复执行，覆盖等待事务期间跨过午夜的情况。

原 v1/v2 schema 和原 76 项测试源文件全部哈希保持不变，见 baseline-verification.json。v2→v3 带数据迁移验证任务、时间、优先级、重复规则、例外和完成状态；原 v1→当前版本的迁移测试也继续通过。未清空数据库，未使用破坏性迁移。

所有绑定实例通过原生 AppWidgetManager 按 receiver 组件枚举并转为 GlanceId，避免 Glance 注册缓存未初始化导致漏刷。逐个更新，单个实例失败继续其余实例并让后台重试。

## 用户要求对应的实际测试

| 要求 | 主机实测与范围 |
| --- | --- |
| 1 今日任务 | 仅返回当天实例，排除昨天/明天一次性任务，完成数取实际数据 |
| 2 完成 | Repository、实际 ActionCallback、生成 RemoteViews 的真实点击均验证写库 |
| 3 撤销 | 同上真实点击链路；撤销后没有完成记录，没有启动 Activity |
| 4 重复隔离 | 今天完成/撤销不改变明天；单次删除不改变明天 |
| 5 共用数据 | App Repository 与 WidgetController 互读同一 Room，写入通知在提交后触发 |
| 6 删除 | 删除后快照无行，旧按钮返回 MISSING，不复活任务 |
| 7 跨天 | 注入时钟后新日期、新快照；旧日期按钮 EXPIRED；事务内再次核对日期；时区/DST 边界 |
| 8 重复点击 | 20 个并发同按钮仅 1 次成功、19 次 STALE、数据库只有 1 条；完成后撤销的旧按钮也拒绝 |
| 9 多实例 | Robolectric 绑定 501/502，生产实例枚举及刷新入口调用两次，快照一致；单实例失败不跳过剩余实例 |
| 10 原有回归 | 原有 76/76 继续通过，源文件未改写 |

多实例测试的刷新适配器用于捕获更新调用和 Room 快照，未宣称真实启动器上两张组件画面已同步显示。跨天测试使用注入时钟，没有修改手机或宿主系统时间。进程重启数据能力通过关闭并重开真实 SQLite 验证，没有实际杀死设备进程。

## 自动测试、构建与 Lint

| 测试组 | 数量 |
| --- | ---: |
| Phase 2C 原有 8 类测试 | 76 |
| WidgetRepositoryTest | 23 |
| WidgetHostTest | 16 |
| 总计 | 115 |

新测试涵盖数据读取、完成/撤销、过期/并发/跨天/时区、实际数据库重开、v2 迁移、错误处理、原生多实例绑定、Glance 小/大/空/错误/夜间布局、参数、标题 Intent、详情加载和草稿保护。

最终实际命令：

~~~text
node scripts/build-local.mjs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --online -ProbolectricDependencyDir=[LOCAL_PATH]
~~~

最终日志 evidence/phase2cw/12-final-regression-apk-lint.log：BUILD SUCCESSFUL in 1m 32s。为新增依赖使用在线解析，不声称完全离线构建；App 运行仍无网络权限。构建脚本按 SHA-256 校验英文路径镜像源码。

JUnit 原始 XML、测试汇总、源码快照、基线哈希对照及 Lint 原始报告均在 evidence/phase2cw/。Android Lint：0 Error/Fatal，21 Warning；其中依赖更新建议 14、旧系统忽略的新属性 2、DataExtractionRules 建议 1、Overdraw 2、HardcodedText 2。保留固定工具链，没有为消除版本建议而整体升级依赖；未把有 Warning 说成零告警。

早期失败及修复日志全部保留：离线模式缺少依赖缓存（改为在线解析）；Glance 日夜颜色工厂导入错误（已修复）；异步 Room 导航测试被虚拟时钟提前超时（改实际时间等待）；RemoteViews 点击应取带监听的包装节点并执行主循环；Glance 注册缓存为空时改用系统绑定实例枚举。没有删除或忽略失败用例。

## APK 校验

| 项目 | 实际值 |
| --- | --- |
| 文件 | DailyFlow-0.2.1-widget-debug.apk |
| 包名 | com.dailyflow.app |
| versionCode / versionName | 3 / 0.2.1-widget |
| minSdk / targetSdk | 26 / 35 |
| APK SHA-256 | 841fdbf507e9829c2a21f51e321d80479a538f5f9cd41077f39b20b59e6a6344 |
| 签名证书 SHA-256 | f7502fdfc74a6d3206ddf9646c37a65fb778675d5c89e8331b7147b0f4db0ff2 |
| 签名 | apksigner 验证通过，v2，与原基础包和 2C 包一致 |
| 权限 | RECEIVE_BOOT_COMPLETED、WAKE_LOCK、ACCESS_NETWORK_STATE、FOREGROUND_SERVICE、应用私有动态接收器权限 |

无 INTERNET、通知或精确闹钟权限。ACCESS_NETWORK_STATE/FOREGROUND_SERVICE 等由 WorkManager 依赖清单引入；本功能没有网络请求，也没有启动常驻前台服务。aapt 包名/权限/合并清单及 apksigner 输出见 apk-*.txt。项目 APK 与英文路径构建产物哈希一致。

## 未验证风险与使用限制

1. SDK 未安装 emulator；未执行模拟器或真机/启动器测试，未使用 ADB。不能宣称澎湃OS兼容性通过。
2. 午夜非精确闹钟、日期/时间/时区/启动/升级广播、每 15 分钟 WorkManager 和每 30 分钟系统 widget 更新共同恢复画面；Doze、强制停止、关机或 OEM 策略可能延迟展示，不保证午夜整点刷新。过期按钮会拒绝写库。后台真实唤醒、升级/重启后自动更新没有设备级验证。
3. Glance update 是更新请求，系统下发 RemoteViews 仍受调度影响；不承诺固定毫秒刷新时延。App 写入后持久排队请求，活跃会话另有 Flow；真实启动器上跨实例画面时序未验证。
4. 主机已验证日/夜颜色解析与 3/5 行布局结构；实际像素、字体缩放、无障碍服务、手势、桌面额外 padding、任意 OEM 尺寸和深色切换即时性未验证。
5. 原 2C 未保存草稿在系统终止进程后的恢复仍未实现；已提交任务/完成状态/修订号在 Room 中持久化。
6. 任务级修订号使其他日期状态变化也能让旧按钮保守失效；刷新后再点即可，不会误反转。没有新增完整重复规则编辑或例外恢复功能。
7. 这是 Debug 包。相同证书及更高版本号满足覆盖升级的静态条件，但设备安装/升级未实测；不要通过卸载来升级本地数据。源码不包含调试私钥，其他电脑自行生成的密钥可能无法覆盖本包。

## 交付及阶段边界

提供新版 APK、完整 Android Studio 源码 ZIP、报告、实现说明、SHA-256 文件和原始测试证据。源码交付排除原 APK/反编译证据、用户数据库、缓存、本机配置和私钥。本地研究原件未修改或删除。

Phase 1 仍为“静态研究范围完成，真机验证由用户主动豁免”，A—J 仍是“未执行，用户决定跳过”。没有新增原应用 E1 证据，没有操作指尖时光或用户手机。后续提醒、统计、云同步和完整重复编辑未开发。本轮到此停止，等待审阅。

框架依据：[Glance 交互](https://developer.android.com/develop/ui/compose/glance/user-interaction)、[状态更新](https://developer.android.com/develop/ui/compose/glance/glance-app-widget)、[Glance 发布说明](https://developer.android.com/jetpack/androidx/releases/glance)。框架文档不是本 App 的设备测试证据。
