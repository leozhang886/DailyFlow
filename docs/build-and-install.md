# DailyFlow 编译与安装（Phase 2E）

## Android Studio 与标准构建

源码建议解压到英文路径，例如 [LOCAL_PATH]。Android Studio 打开工程根目录，使用 SDK Platform 35、Build Tools 35.0.0、JDK 17/21（本机实际为 21）。固定版本：Gradle 8.9、AGP 8.7.3、Kotlin/Compose Compiler 2.0.21、KSP 2.0.21-1.0.28、Room 2.6.1、Glance 1.1.1、WorkManager 2.9.1。首次构建需下载依赖。

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
~~~

Room schema 仍为 v4，保留 1→2→3→4 显式迁移，无新增结构变更，禁止破坏性迁移。测试按类隔离 JVM。源码不依赖原 APK 或 REA。

## 本机已配置构建入口

本机 toolchain.local.json 存在时，可运行：

~~~powershell
& '[LOCAL_PATH]/node.exe' './scripts/build-local.mjs' :app:testDebugUnitTest :app:assembleDebug :app:lintDebug '--online' '-ProbolectricDependencyDir=[LOCAL_PATH]'
~~~

脚本按 SHA-256 核对英文路径镜像，避免中文路径兼容问题，拒绝安装和设备测试任务。其他电脑使用 Gradle Wrapper 与标准依赖仓库即可，无需本机缓存配置。源码包不含 toolchain.local.json、local.properties 或私钥。

可选主机原生绘制探针与标准测试分开运行：

~~~powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*HostRenderingProbe' '-PhostRenderProbe=true'
~~~

输出位于 app/build/host-renders；实际来源为 Robolectric Native Graphics + View/Canvas，包含系统测试字体，并非模拟器截图。该源集只在显式开启属性时加入主机测试，不进入 APK。截图由合成测试任务生成，不含用户数据。

## 可选安装试用

新版：DailyFlow/deliverables/DailyFlow-0.4.0-ui-polish-debug.apk，包名 com.dailyflow.app，versionCode 5。0.2.1、0.3.0 APK 和源码 ZIP 均保留原文件。

将 APK 传到安卓手机后按系统提示安装即可；本轮不要求用户执行设备验收，也不连接用户手机。静态签名校验与旧版一致且版本号递增，满足覆盖升级的静态条件；实际覆盖升级未设备验证。请直接覆盖安装，不要先卸载，否则会删除本地数据。旧 APK 不保证能带数据降级读取较新的数据库。

App 没有 INTERNET 权限，无账号及云同步。桌面组件仍可直接完成/撤销今日任务，标题进入详情；如果系统延迟刷新，旧日期/旧修订按钮会安全失效并请求刷新，不能保证午夜即时更新。

这是 Debug 试用包。其他电脑重新生成的 Debug 密钥可能不同；本机现有 Debug 私钥未导出到源码包。设备实际安装、启动器和澎湃OS兼容性未经验证。

## 环境验证限制

本机为本阶段隔离安装 emulator 37.2.12 和 AOSP API 35 x86_64 镜像，但缺少可用虚拟化驱动；两种软件渲染启动尝试分别出现原生崩溃和 360 秒未完成启动。没有完成模拟器启动/安装/导航/键盘/小组件验收。隔离 ADB 5039 仅允许虚构 USB 序列号并指定 emulator-5560，未连接物理手机，结束后已关闭该隔离服务；默认 ADB 服务未操作。

未自动安装虚拟化驱动或重启电脑。scripts/try-emulator.mjs 是本机隔离环境的可复现实验脚本，默认不接受手机目标，不能将其失败日志视作设备测试通过。详细证据及风险见 phase2e-report.md。
