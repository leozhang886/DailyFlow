# DailyFlow Phase 2 基础工程与核心模型交付

日期：2026-10-27，Asia/Hong_Kong。范围：增量 2A / 2B；开发侧编译与主机自动测试完成。

## 阶段策略

Phase 1 已按用户决定标记为“静态研究范围完成，真机验证由用户主动豁免”。A—J 全部结案为“未执行，用户决定跳过”，不记通过。全部既有 REA 证据、原 APK 和中止前局部观察保留。从策略变更后没有再调用 ADB 或连接手机，没有修改原 APK 或原应用数据。

## 已实现

- Kotlin / Compose / Material 3 / Room / MVVM / Repository / Flow / Coroutines 基础工程，包名 com.dailyflow.app。
- Task、RecurrenceRule、TaskDayState、TaskException、Category 五类数据职责；Room v1 schema 已生成并归档。
- Repository 支持新建、内容修改、删除、完成/撤销、单日例外、每日/每周重复、日清单响应式查询和本地持久保存。
- 每天完成记录按任务和日期隔离，未来实例按规则计算；单次修改及删除与整个系列分开。
- 最小界面接入 ViewModel，可切换前一天/后一天/今天，显示所选日期、空状态、任务行和完成状态。

本轮仅是基础工程增量。UI 尚无新建、编辑、详情、日历选择器、单次/系列范围选择与排序操作入口；提醒、组件、统计未实现。数据层支持不等于所有产品交互已完成。

## 实际验证

| 类别 | 执行结果 | 证据 |
| --- | --- | --- |
| Kotlin 规则/日期/输入约束 | 19 通过 | RecurrenceEngineTest JUnit XML |
| Room / Repository / SQLite | 21 通过 | RoomTaskRepositoryTest JUnit XML |
| ViewModel 日期切换及错误处理 | 3 通过 | DailyViewModelTest JUnit XML |
| 主机应用启动和 Manifest 权限 | 2 通过 | FoundationActivityTest JUnit XML |
| 总计 | **45 通过，0 失败，0 跳过** | docs/evidence/phase2/test-summary.json |
| 最终 Debug APK 编译 | 成功 | 17-final-foundation.log |
| APK 包名/SDK/权限/签名 | 静态核验通过；v2 Debug 签名；无 INTERNET 权限 | apk-badging-ascii.json / apk-permissions-ascii.json / apk-signature.json |
| 完整 UI 交互 / Android 模拟器 | 未执行；完整交互尚未实现，SDK 无 emulator | 未标为通过 |
| 红米真机安装/运行/兼容性 | 未执行；按用户新策略不连接手机 | 未标为通过 |
| 跨数据库版本迁移 | 未执行；当前只有 schema v1 | 未使用破坏性迁移回退 |

45 项测试实际执行在 Windows 主机、Robolectric API 28 与本机 SQLite 运行库上。不是模拟器或真机测试，也未验证 UI 滚动。1000 条历史任务测试验证的是数据库日期过滤和稳定排序。

首次完整成功测试见 15-ascii-source-tests.log；最终可复现构建中测试任务为 UP-TO-DATE，复用同一源码的通过结果，没有把缓存任务重复计数。

## 解决的问题与复现

初次编译/测试失败记录均保留：缺失依赖、KSP/Guava 变体选择、Windows 中文路径导致 Gradle worker/测试类加载失败，以及 Debug 签名路径配置。补齐官方源校验依赖、固定兼容版本、使用英文路径源码副本及标准 Debug 签名配置后完成构建。

源码主目录保持在 DailyFlow。自动化测试/最终编译在 [LOCAL_PATH]；scripts/build-local.mjs 逐文件验证副本与源码 SHA-256，source-snapshot.json 保留对应清单，结果写回源项目。未使用其他项目的业务代码或测试结果。

构建工具：Gradle 8.9 / AGP 8.7.3 / Kotlin 2.0.21 / KSP 2.0.21-1.0.28 / Room 2.6.1。处理器与主机测试的 Kotlin stdlib、KSP API、Guava 及 tracing 依赖明确固定，Gradle Wrapper SHA-256 已核对官方值。

部分构建记录有 SDK metrics 目录不可写、路径检查实验选项和 graphics.path 原生库无法 strip 的警告；构建结果为成功。这些不作为真机兼容性通过的依据。

## APK

- 文件：deliverables/DailyFlow-0.1.0-foundation-debug.apk
- 原始构建结果：app/build/outputs/apk/debug/app-debug.apk
- 包名：com.dailyflow.app
- versionName：0.1.0-foundation；versionCode：1
- minSdk：26；targetSdk：35
- 大小：8938183 字节
- SHA-256：c77b86f080d41f7fbd13fc7a3d4aa30ed7c1aa643f194b518280ea65ff3f050d
- Debug 签名，不是正式发行包；未分发签名私钥。

## 后续增量

2C：新建/编辑/详情、日历选择和删除范围交互；2D：重复规则编辑与历史回归；2E：完整 UI 自动化、最终功能 APK 和交付。提醒、桌面组件及统计继续延后。无需恢复原应用人工验证。

编译与安装见 build-and-install.md；独立规则见 decisions.md；项目计划见 project-plan.md。
