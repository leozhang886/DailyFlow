# DailyFlow 后续开发基线

正式验收版本为 DailyFlow 1.1A 周视图。独立审计 A 适用范围为 Windows 主机。请从受保护的完整本地源码 ZIP，或从已核验源码开始建立隔离工作区。

| 项 | 值 |
| --- | --- |
| 正式验收标签 | [v1.1A-audited](https://github.com/leozhang886/DailyFlow/releases/tag/v1.1A-audited) |
| 已验收源码 commit | a1939dff5239eb435d2faac1331b77c33ba7ae84 |
| 原始完整源码 SHA-256 | 3d00fde6b26e3f8ef3881bd227353e017a71e45cd18fd5cabfb404a8ed868c49 |
| 可公开恢复源码 | [节点 54 公开源码 ZIP](https://github.com/leozhang886/DailyFlow/releases/download/v1.1A-audit-fix1/DailyFlow-54-1.1.0-week-view-audit-fix1-public-source.zip) |
| Debug APK | [节点 54 原始 Debug APK](https://github.com/leozhang886/DailyFlow/releases/download/v1.1A-audit-fix1/DailyFlow-1.1.0-week-view-audit-fix1-archive-54-debug.apk) |
| Debug APK SHA-256 | 937a8517efe6a45e73e94fb123d1583c00d2d12493ac8d23a2f20ab86607f077 |
| 包名与版本 | com.dailyflow.app，1.1.0-week-view-audit-fix1，versionCode 14 |
| 数据库 | Room v7 |

已完成周视图、冷启动恢复浏览周、本地日期变化时重算统计。API 28／35 冷启动与 API 28／31／35 可控香港时钟跨午夜通过。主机影响回归 77/80，3 条与正式 Round 4 旧断言一致。真实设备安装、自然跨午夜与 Redmi K80 Pro 行为未取得本轮验证。

节点 54 公开 ZIP 含可移植源码和项目配置。完整本地验收包另包括审计时选用的 5 个离线构建支持文件。main 按原始字节保留这些文件，其中 AndroidX Lifecycle LiveData 2.8.7 三个 Maven 工件与 Google Maven 公开工件相同，许可见 [Apache 2.0](third-party/androidx-lifecycle-livedata-LICENSE.txt)。签名素材与依赖缓存留在受保护的本地位置。

## 计划

- 1.1B 每月指定日期重复任务
- 1.1C 任务分类与筛选
- 1.1D 月视图
