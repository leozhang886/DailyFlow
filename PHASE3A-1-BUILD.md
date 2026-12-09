# Phase 3A-1 源码与构建说明

开发候选：0.10.0-calendar-data-dev，versionCode 11，com.dailyflow.app，Room v6。它从已验收的0.9.0独立复制，正式版本未改。

当前只有年度日历数据、离线导入、基础六分类、必要的历史保护及备份兼容。高级重复规则和完整月周日视图留到后续阶段；不能把预留列当成已实现功能。

源码ZIP解压后进入DailyFlow目录。ZIP附带5个已核验的build-support文件，以及根目录inputs下四个原审计合成WAL夹具文件。夹具用于历史反例，只可复制后打开，不能修改输入。它们不是正式年度安排或用户任务数据库。

构建沿用AGP 8.7.3、Gradle 8.9、Kotlin 2.0.21、Room 2.6.1和现有依赖。Windows环境需要已安装的Android SDK35、JDK21及现有离线依赖缓存；不安装或升级依赖。

本机验证使用[LOCAL_PATH]、[LOCAL_PATH]、[LOCAL_PATH]、[LOCAL_PATH]。具体环境白名单和完整命令在交付证据的execution.json中。

源码包中的build-support可直接用于独立构建：

```powershell
.\gradlew.bat :app:assembleDebug --offline -I .\build-support\verified-google.init.gradle -I .\build-support\controlled-host.init.gradle -Ddailyflow.auditRepo=.\build-support\maven --max-workers=2 --no-daemon --console=plain
```

复现交付APK的相同签名还需要本机原有Android用户目录和调试签名环境。私钥不在源码ZIP中，也不应为复现而更换签名。完整独立重建和签名结果见交付报告。

年度数据从设置→数据管理→年度日历数据选择本地文件。正式导入需完整年度、可核对的政府来源、正确校验码及人工确认；不内置未经逐日核实的真实年度，正式入口拒绝合成夹具。
