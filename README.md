# DailyFlow

DailyFlow 是本地运行的 Android 日程、任务与提醒应用。main 当前对应 **DailyFlow 1.1A 周视图（Windows 主机独立验收 A）**。包名 com.dailyflow.app，versionCode 14，Room v7，应用无 INTERNET 权限。

- [下载验收 Debug APK](https://github.com/leozhang886/DailyFlow/releases/download/v1.1A-audit-fix1/DailyFlow-1.1.0-week-view-audit-fix1-archive-54-debug.apk)
- [1.1A 验收说明与第二轮独立审计证据](https://github.com/leozhang886/DailyFlow/releases/tag/v1.1A-audited)
- [54 个历史节点总索引](VERSION-INDEX.md)
- [开发基线与路线](docs/development-baseline.md)
- [版本管理规则](docs/version-management.md)

1.1A 新增周视图。浏览位置可跨冷启动恢复，周页可以在本地日期变化后重算每日统计。验收基线沿用原送审 APK，内部 versionName 为 1.1.0-week-view-audit-fix1。它使用原有 Debug 签名。

第二轮独立验收使用 Windows 与 Robolectric。API 28、35 复验冷启动，API 28、31、35 使用可控香港时钟覆盖午夜。Android 模拟器、Redmi K80 Pro 真机和真实设备自然跨午夜均未在本轮执行。

旧版维护记录和独立验收范围见 [0.6.0 验证说明](docs/verification-v0.6.0.md)。
