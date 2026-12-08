# DailyFlow 编译与安装（Phase 2D）

## Android Studio

源码建议解压到英文路径，例如 [LOCAL_PATH]。Android Studio 打开工程根目录，使用 SDK Platform 35、Build Tools 35.0.0、JDK 17/21（本机实际为 21）。固定版本：Gradle 8.9、AGP 8.7.3、Kotlin/Compose Compiler 2.0.21、KSP 2.0.21-1.0.28、Room 2.6.1、Glance 1.1.1、WorkManager 2.9.1。首次构建需访问依赖仓库。

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
~~~

Room 导出 schema 保留于 app/schemas/，迁移链 1→2→3→4；禁止用清库或破坏性迁移绕过升级问题。Wrapper 分发包校验值固定在属性文件中。源码不依赖原 APK、REA、用户原应用账号或签名私钥。

## 本机已配置构建入口

本机 toolchain.local.json 存在时，可运行：

~~~powershell
& '[LOCAL_PATH]/node.exe' './scripts/build-local.mjs' :app:testDebugUnitTest :app:assembleDebug :app:lintDebug '--online' '-ProbolectricDependencyDir=[LOCAL_PATH]'
~~~

脚本按 SHA-256 核对英文路径镜像，避开 Windows 中文路径工具兼容问题。它拒绝安装和设备测试任务；本轮未运行 ADB。其他电脑不需要本机缓存配置，可以通过 Gradle Wrapper 和标准仓库构建。测试按类隔离 JVM，避免 Robolectric/Compose 全局状态干扰。

## 可选安装试用

新版文件：DailyFlow/deliverables/DailyFlow-0.3.0-repeat-history-debug.apk。0.2.1-widget-debug.apk 仍保留同目录，作为原试用基线。用户可自行将新版 APK 传到安卓设备并按系统提示安装；开发过程不要求用户执行设备验收。

包名 com.dailyflow.app；新版 versionCode 4。APK 静态签名与 0.2.1 相同，设备实际覆盖安装和澎湃OS兼容性仍未实测。不要通过卸载来升级，否则会删除本地数据。保留旧 APK 不代表可以带数据降级：schema v4 的库不能假定由旧版本正常打开。

App 运行无 INTERNET 权限，不需要账号。桌面组件仍可直接完成/撤销今日任务；新版列表顶部增加重复管理与历史入口。新建重复任务后，可到重复管理设置间隔、周几、生效日和结束日期。

这是 Debug 开发试用包，非正式稳定发行版。新源码在其他电脑生成的 Debug 密钥可能不同，无法保证覆盖本机构建的 APK；私钥不进入源码 ZIP。

## 验证范围

主机自动测试、Android Lint、aapt/apksigner 结果见 phase2d-report.md 与 evidence/phase2d/。没有 Android 模拟器或真机结果。系统后台调度、实际桌面显示、真实进程被杀后恢复及 OEM 行为仍须区分为未验证，不能由主机 Activity 重建测试替代。
