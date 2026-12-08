# Phase 3A-0 基线核验

## Phase 3A-1 当前变更（2026-11-18）

正式0.9.0/versionCode10/Room v5继续只读。开发候选现为0.10.0-calendar-data-dev/code11/Room v6，包名和依赖版本不变。开发目录中的变化不能计入正式基线；原192源码和七份原设计已另行封存。最终APK、签名及历史保护结果以本阶段交付报告为准。

三项冻结决策：缺失月日跳过；起止日期均包含、结束可空的本地日期范围；完成标题、备注、日期、时间受保护。详细字段、校验和兼容语义统一见[当前数据模型](PHASE3A-DATA-MODEL.md)，避免多份描述漂移。下文保留3A-0时点记录；原文件在evidence/phase3a-1/before，不覆盖历史证据。

## 3A-0 保留记录

核验日期：2026-11-17，Asia/Hong_Kong。此次只建立开发副本、检查基线和编写设计，不实现 Phase 3A 功能。

我确认可以继续使用正式 0.9.0 基线，没有用较旧源码替代。正式目录只进行读取，没有设置文件属性、修改内容或覆盖交付物。

## 核验结果

| 对象 | 本轮实际检查 | 结果 |
| --- | --- | --- |
| 正式候选 | `[LOCAL_PATH]` | 源码 ZIP、APK、SHA 清单及构建支持文件均存在 |
| 正式源码 ZIP | 原交付 SHA-256、ZIP CRC、安全路径、192 个文件 | 通过，与独立审计冻结源码清单逐项一致 |
| 独立报告 | `audit-round3-fix5/FINAL-INDEPENDENT-AUDIT.md` | 文件与封存证据 ZIP 内同名文件逐字节一致，原判定为 Windows 主机范围 A |
| 独立证据 ZIP | SHA-256、侧载哈希、全包 CRC | 通过，没有重新打包或修改原证据 |
| APK | 原交付 SHA-256；本机 apksigner/aapt 重新检查 | 签名有效，包名、版本、权限符合基线 |
| Room | `DailyFlowDatabase.kt`、五份历史 Schema、审计源码指纹 | v5，10 张用户表；未执行迁移或打开历史用户数据库 |
| 新开发目录 | 建立前检查不存在 | 从正式 ZIP 解压至 `[LOCAL_PATH]`，192 个文件完整 |
| 本地工具链 | JDK、Gradle wrapper、SDK35、已存在测试依赖目录 | 可用；`gradlew --version --offline --no-daemon` 退出 0 |

实际 APK 身份：`com.dailyflow.app`，versionName `0.9.0-stability-polish`，versionCode `10`，minSdk 26，targetSdk/compileSdk 35。没有 `android.permission.INTERNET`；现有 `ACCESS_NETWORK_STATE` 不等于联网权限。

APK SHA-256：`bb7da9801cf4203828b86aadfc22bdcd70261236c41f910e4aba34085a6a3228`。

源码 ZIP SHA-256：`c3fa063b0da01fd1809e4227bb162e4a6512e896cfd5f785b30e0cccfb4f35b0`。

独立审计证据 ZIP SHA-256：`93a85435f6911d850d7d9cf2e46ad7d72f8b82c778b8947db3371c82b77bb351`。

公共签名证书 SHA-256：`f7502fdfc74a6d3206ddf9646c37a65fb778675d5c89e8331b7147b0f4db0ff2`。与已验收审计的证书记录相同；没有读取、复制或输出私钥。

Room v5 identityHash：`dfd0c6c3a1d63f61c9f1a6986793b0e1`。APK 与已验收 APK 字节相同，Room 结论由源码、Schema 和原审计交叉核对；本轮没有进行 DEX 逆向或新构建。

## 工具链保持原样

Gradle 8.9，Android Gradle Plugin 8.7.3，Kotlin/Compose 编译插件 2.0.21，KSP 2.0.21-1.0.28，Compose BOM 2024.10.01，Room 2.6.1，WorkManager 2.9.1，Glance 1.1.1，Robolectric 4.14.1。主机运行 JDK 21.0.12.1，源码与字节码目标仍为 Java/Kotlin 17。

`gradlew --version` 显示的内嵌 Kotlin 1.9.23 是 Gradle 自身版本，不是项目 Android Kotlin 插件版本。没有升级任何依赖。版本命令不等于 APK 编译或完整依赖解析成功；现有干净构建结果属于 Phase 2J 证据。

## 原审计结果的使用边界

772/772 历史回归、1,076 次布局测量、26+2 项建库、最终 Worker 探针 4/4 和立即关闭 2/2、两次离线 Lint 0 错误/5 警告，均是已核验的 Phase 2J 既有证据，不是本轮新执行的测试。33 条正式 SQLite 关闭提示、另 1 条早期探针提示以及 9 次早期探针失败继续保留。

原 470,737 文件最终保护扫描及 131 个 Git 文件结果只作历史证据引用；本轮没有重复全量扫描。该扫描没有单独保存进程退出码文件的留存边界不变。

真实 Launcher、TalkBack、自然午夜派送、澎湃 OS 后台限制、设备断电及真实设备磁盘耗尽仍未验证。本轮未使用手机、ADB、模拟器、GitHub、Git 历史修改或系统安全设置变更。

## 本轮证据

- [核验对象及初始哈希](evidence/baseline-verification.json)
- [192 文件初始清单](evidence/source-before.json)
- [结构及声明扫描](evidence/source-inventory.json)
- [实际命令、时间和退出码](evidence/verification-commands.json)
- [签名原始日志](evidence/apk-signature.log)、[APK 身份](evidence/apk-badging.log)、[权限](evidence/apk-permissions.log)
- [JDK](evidence/java-version.log)、[Gradle](evidence/gradle-version.log)

文档完成后还需核对开发副本和上述正式文件的最终哈希，结果保存为 `evidence/final-preservation.json`。它只检查本轮保护对象，不冒充新的全历史保护扫描。


## Phase 3A-1 冻结补充（2026-11-17）

已获授权进入3A-1，原文“未进入/未实现”描述3A-0交付时点。缺失月日固定SKIP；范围为起止均包含、结束可空的单区间。最高优先级历史要求进一步明确：已完成标题、备注、日期及完成时间保留；重复系列删除改为停止未来，不再级联删除历史。完成内容快照加入completedAt，tasks新增stoppedFrom以记录停止边界；14张表总数不变。旧记录的当前可读内容标LEGACY_CURRENT，不伪造完成时内容。3A-1同时实现必要历史保护，完整月周日视图及高级规则界面仍不进入本阶段。
