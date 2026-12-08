# 编译与安装（Phase 2C-W）

## Android Studio

打开 DailyFlow 根目录；使用完整 JDK 17 或 21、Android SDK Platform 35 和 Build Tools 34/35。local.properties 中 sdk.dir 由 Android Studio 在本机生成；该文件不进入源码交付。固定版本：Gradle 8.9、AGP 8.7.3、Kotlin/Compose Compiler 2.0.21、KSP 2.0.21-1.0.28、Room 2.6.1、Compose BOM 2024.10.01。为复用已验证工具链，本轮不升级到最新大版本。

Windows PowerShell（首次构建会从官方仓库下载依赖）：

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
~~~

Wrapper 分发包的 SHA-256 已固定。Room schema 保存在 app/schemas/。源码目录可直接被 Android Studio 打开，日常开发不依赖 REA、原 APK 或原应用账号。

## 本机已配置构建入口

仅本机 toolchain.local.json 存在时，可运行：

~~~powershell
& '[LOCAL_PATH]/node.exe' './scripts/build-local.mjs' :app:testDebugUnitTest :app:assembleDebug '--online' '-ProbolectricDependencyDir=[LOCAL_PATH]'
~~~

该脚本只运行构建和主机测试，拒绝设备、安装及 connected 测试任务；默认离线，可加 --online。Gradle 可只读复用已存在依赖缓存，新文件写入本项目。Robolectric Android 运行库是本机测试依赖，不进入源码 ZIP；其他电脑可不传离线目录参数，使用官方 Maven 仓库自动获取。

## 安装

基础 APK 路径为 app/build/outputs/apk/debug/app-debug.apk。复制到安卓设备，手动打开 APK 并按系统提示安装即可。当前不自动连接或操作任何手机；不要求用户为开发验收执行安装。

当前为 0.2.1-widget Debug 开发包，增加可直接完成/撤销的 Glance 桌面组件；包含新建、编辑、详情、日历、时间、优先级及删除范围交互；既有重复规则编辑留到 2D。模拟器、真机安装与澎湃OS兼容性未经验证。

Room schema v1→v2→v3 为增量迁移，主机测试验证旧任务、规则、完成状态、例外均保留。不要通过卸载旧版本来升级。新包与基础版使用相同 Debug 签名；实际设备覆盖安装未经实测。

测试按类隔离 JVM（forkEvery=1，maxParallelForks=1），避免 Robolectric/Compose 全局主循环状态干扰。原始失败及最终通过日志均保留在 docs/evidence/phase2c/，没有跳过用例。

Windows 中文路径可能导致 Gradle 测试类加载错误，本机脚本按 toolchain.local.json 使用英文路径工作副本，并校验源码哈希。源码 ZIP 在其他电脑上建议解压到英文路径；不需要复用本机缓存配置。


本轮新依赖通过在线构建解析，未宣称所有依赖可离线构建。桌面小组件入口和系统调度因启动器而异；未执行设备安装和澎湃OS验证。签名与基础版及 2C 一致，版本号更高，设备覆盖升级仍未经实测。
