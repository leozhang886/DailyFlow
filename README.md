# DailyFlow

纯本地 Android 每日清单：Kotlin、Compose、Material 3、Room、MVVM、Repository、Flow/Coroutines。

Phase 2C-W 开发侧完成。0.2.1-widget（versionCode 3）Debug APK 已构建，115/115 主机测试通过（原有 76 + 新增 39），Android Lint 0 错误、21 警告；签名和包名验证通过。无 INTERNET 权限。

已具备任务新建/编辑/详情/日历/完成撤销/删除确认，以及桌面 Glance 今日清单。小组件直接完成或撤销并写入同一 Room，无需打开 App；标题点击打开对应任务详情。小/大布局显示 3/5 条，所有今日任务参与计数；支持日夜配色、空/错误状态与多实例刷新。

重复任务按具体日期保存完成状态；按钮携带日期和修订号，防止过期和重复点击反转新状态。schema v3 为增量升级，保留 v1/v2 数据与迁移链。

## 编译与使用

源码解压到英文路径，以 Android Studio 打开；使用 JDK 17/21 与 SDK 35，首次构建需获取依赖。

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
~~~

APK 位于 app/build/outputs/apk/debug/app-debug.apk。桌面可从小组件列表添加“DailyFlow 今日清单”，拖动边缘调整尺寸。此说明不要求用户人工执行验收。

115 项测试包括实际 Glance RemoteViews 按钮→广播→Room 完成/撤销、无 Activity 启动断言，以及真实数据库迁移/重开。没有 Android 模拟器、真机或澎湃OS验证；实际桌面调度、大小屏/字体/软键盘与视觉体验未验收。省电策略可能延迟午夜画面更新，旧日期操作会拒绝写库。未保存草稿的进程终止恢复尚未实现。

- [本轮阶段报告与风险](docs/phase2cw-report.md)
- [小组件实现与使用说明](docs/widget-implementation.md)
- [自动测试](docs/test-report.md)
- [编译与安装](docs/build-and-install.md)
- [产品决策](docs/decisions.md)
- [架构](docs/architecture.md)
- [功能规范](docs/feature-specification.md)
- [计划](docs/project-plan.md)

Phase 1 保持“静态研究范围完成，真机验证由用户主动豁免”；A—J 为“未执行，用户决定跳过”。不连接手机，不操作原应用，不宣称复刻一致。原研究证据保留本地，源码交付排除原 APK、反编译原件、私钥、个人配置和用户数据库。本轮不进入下一阶段。
