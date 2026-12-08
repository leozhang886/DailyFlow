# 编译与安装（基础工程增量）

## Android Studio

打开 DailyFlow 根目录；使用完整 JDK 17 或 21、Android SDK Platform 35 和 Build Tools 34/35。local.properties 中 sdk.dir 由 Android Studio 在本机生成；该文件不进入源码交付。固定版本：Gradle 8.9、AGP 8.7.3、Kotlin/Compose Compiler 2.0.21、KSP 2.0.21-1.0.28、Room 2.6.1、Compose BOM 2024.10.01。为复用已验证工具链，本轮不升级到最新大版本。

Windows PowerShell（首次构建会从官方仓库下载依赖）：

~~~powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
~~~

Wrapper 分发包的 SHA-256 已固定。Room schema 保存在 app/schemas/。源码目录可直接被 Android Studio 打开，日常开发不依赖 REA、原 APK 或原应用账号。

## 本机已配置构建入口

仅本机 toolchain.local.json 存在时，可运行：

~~~powershell
& '[LOCAL_PATH]/node.exe' './scripts/build-local.mjs' :app:testDebugUnitTest :app:assembleDebug '-ProbolectricDependencyDir=[LOCAL_PATH]'
~~~

该脚本只运行构建和主机测试，拒绝设备、安装及 connected 测试任务；默认离线，可加 --online。Gradle 可只读复用已存在依赖缓存，新文件写入本项目。Robolectric Android 运行库是本机测试依赖，不进入源码 ZIP；其他电脑可不传离线目录参数，使用官方 Maven 仓库自动获取。

## 安装

基础 APK 路径为 app/build/outputs/apk/debug/app-debug.apk。复制到安卓设备，手动打开 APK 并按系统提示安装即可。当前不自动连接或操作任何手机；不要求用户为开发验收执行安装。

这是 Debug 基础工程包，不是完整任务管理版本，也不是 Release 发行包。当前界面提供日期前后切换、今天按钮、空状态和数据列表接线；尚无任务新建/编辑入口、日历选择器及系列范围交互。不要用它替代已有清单工具。真机安装和澎湃OS兼容性未经验证。

Windows 中文路径可能导致 Gradle 测试类加载错误，本机脚本按 toolchain.local.json 使用英文路径工作副本，并校验源码哈希。源码 ZIP 在其他电脑上建议解压到英文路径；不需要复用本机缓存配置。
