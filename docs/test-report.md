# DailyFlow Phase 2E 自动测试报告

2026-10-28。最终完整执行 181/181 项主机测试：0 failures、0 errors、0 skipped。原有 156 项完整保留，新增加 25 项。APK assembleDebug 和 lintDebug 成功，最终日志 evidence/phase2e/17-final-full-regression-apk-lint.log，BUILD SUCCESSFUL in 2m 45s。

## 测试组成

| 测试组 | 数量 | 观察/断言 |
| --- | ---: | --- |
| 原有 14 个测试类 | 156 | 数据模型、每日/每周规则、带数据迁移 1/2/3→4、持久化、单日例外、历史、草稿 SavedStateRegistry、实际 Compose 到 Room、Glance 按钮到 Room、过期/重复点击、多实例刷新 |
| UiExperienceTest | 8 | 空状态直接创建；标题/备注错误不写库并定位；读取失败与重试；失效详情无旧编辑删除按钮；保存期间防止冲突编辑删除；历史详情返回月份/滚动；完成分组与撤销 |
| AdaptiveUiTest | 5 | Native Graphics 原生字体；320dp 窄屏、200% 字号、480dp 缩小视口中的保存取消；规则校验定位；浅深配色对比度；紧凑日历；日期上下界 |
| NavigationExperienceTest | 5 | 历史详情返回月份、外部导航清理路径、SavedStateHandle 月份恢复、未来/越界月拒绝、新进入历史覆盖过期月份状态 |
| WidgetPresentationTest | 7 | Native Graphics Glance RemoteViews；正常 3/5 条；大字体减行保留点击目标；极大字体进度及打开全部；真实标题几何边界；固定刷新图标目标；截断计数仍为全部任务 |
| 总计 | 181 | 全部通过，无跳过 |

最终实际命令：

~~~text
node scripts/build-local.mjs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --online -ProbolectricDependencyDir=[LOCAL_PATH]
~~~

JUnit 原始 XML：evidence/phase2e/final-junit/；可阅读 HTML：evidence/phase2e/final-test-report/index.html；机器可读汇总：final-test-summary.json；实际构建源码清单：final-source-snapshot.json。

## 基线与修复过程

修改前已实际复跑 156/156 原有测试，原始结果在 baseline-junit/ 和 01-unmodified-156-regression.log。全部原有测试源码、schema 1—4、domain/data 文件以及旧 APK/ZIP 的 SHA-256 保持不变，见 baseline-verification.json；小组件动作、控制器、更新调度与旧源码 ZIP 比对保持不变，见 widget-logic-verification.json。

中间编译/运行失败没有删除：矢量绘图 API 拼写、测试 API 引用、提示卡参数调用、API 26 主题属性均已修正。新增错误测试需要显式推进 Robolectric PAUSED 主线程队列，解决重试与测试延迟门闩后的等待超时，没有删除断言、延长超时冒充修复或修改业务规则。最终 181 项针对修复后的源码完整执行。

## Lint

0 Error/Fatal，18 Warning：GradleDependency 14、UnusedAttribute 2、Overdraw 2。新引入的两处 API 27 主题属性已移除，由 AndroidX edge-to-edge 处理系统栏；ModifierParameter 已修正，未建立 Lint baseline 或关闭检查。

依赖更新提示留给单独的工具链升级；小组件尺寸有 minWidth/minHeight 回退，旧系统忽略 targetCell 属性；初始/错误 RemoteViews 背景保留可读性。完整 HTML/XML/TXT 在 evidence/phase2e/lint-results-debug.*，不能宣称零警告。

## 验证边界

- 上述测试在 Windows JVM/Robolectric/SQLite/Compose/Glance 主机环境执行。Native Graphics 可提高字体与布局测量真实性，仍不是模拟器或真实桌面兼容性验收。
- 320×480dp 缩小视口检查不等于实际软键盘测试；未验证真实 IME、手势导航、实际旋转和系统杀进程。原 SavedStateRegistry 重建测试继续通过，不承诺强制停止后的永久草稿恢复。
- 可选 HostRenderingProbe 使用显式 -PhostRenderProbe=true，单独记录，不计入 181 项。PNG 是 Native Graphics + View/Canvas 主机窗口绘制，非手机/模拟器截图，也非完整系统截图。
- 本轮实际安装 emulator 37.2.12 和 AOSP API 35 x86_64 镜像，但缺虚拟化驱动；Swiftshader 原生崩溃，GPU off 360 秒未启动完成。因此没有执行 APK 安装、模拟器启动导航输入、真实小组件或澎湃OS验收。
- 只运行隔离模拟器 ADB 服务 5039，USB 白名单为虚构序列号且关闭 mDNS 自动连接，只指定 emulator-5560；未连接用户手机，隔离服务与模拟器已退出。

