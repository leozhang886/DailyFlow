# 0.6.0 主机测试与证据口径

2026-11-02 整改候选新增审计回归10项及补充17项，原285项源码未变。复现和整改过程见 [整改说明](phase2g-remediation.md)；下文2026-10-30数量保留为历史执行记录，不能当作本次结果。

基线原219项测试文件保持原文，新增ReminderDatabase、Flow、Planner、Android、Navigation、Draft和UI共7类专项。本轮最终数量以实际JUnit为准，不按源码注解数量宣布通过。
原219项通过数、提醒新增通过数、失败、错误、跳过及新生成XML时间分别核对。先数据库，再业务/调度，再Android适配，再UI，最后完整组合testDebugUnitTest、lintDebug、assembleDebug。

业务/时区测试为纯JUnit；持久化/迁移/协调器为Native SQLite与fake系统端口；系统适配用API35 Robolectric真实Android适配器和shadows，UI及广播/导航链用API28 Robolectric。均是Windows主机执行，不是设备、模拟器或真实桌面通知验收。
数据库测试按冻结v4 schema创建含分类、任务、字段、规则版本、完成和单日覆盖的数据文件，执行生产Room v5升级、逐表逐列保留比较、新提醒读写和关闭重开；原迁移回归继续运行v1—v4带数据路径。
UI专项初次有1条本轮新断言误用默认精确匹配，实际文本正确，改为核对完整日期/时间。旧测试和断言未修改，失败日志保留，最终看完整重跑。
历史结果仅供对照：[0.5.0候选历史](phase2f-testing-history.md)、[0.4.0基线](phase2e-baseline-20261029.md)。构建参数见 [构建说明](build-guide.md)。实际完整命令、时间、退出码、JUnit、HTML、Lint及原始日志均随本阶段交付。

## 阶段05完整执行（API检查修正前）

2026-10-30T21:27:08.9732556+08:00 至 2026-10-30T21:38:10.5843252+08:00，完整任务组合退出码0。原219项实际通过，新增66项实际通过，总285项，失败0、错误0、跳过0，共29类。原22个测试文件哈希一致，逐项classname/name无缺失。

Lint：0错误、15警告，分类{"InlinedApi": 1, "UnusedAttribute": 2, "GradleDependency": 10, "Overdraw": 2}，相对0.5.0新增1、消失4；实际细目与原始报告随交付。没有将Kotlin编译器的测试Shadow弃用提示混计为Lint警告。

## 最终06完整主机执行

2026-10-30T21:41:41.9430034+08:00 至 2026-10-30T21:50:49.1171516+08:00，完整任务组合退出码0。原219项实际通过，新增66项实际通过，总285项，失败0、错误0、跳过0，共29类。原22个测试文件哈希一致，逐项classname/name无缺失。

Lint：0错误、16警告，分类{"UnusedAttribute": 2, "GradleDependency": 12, "Overdraw": 2}，相对0.5.0新增0、消失2；实际细目与原始报告随交付。没有将Kotlin编译器的测试Shadow弃用提示混计为Lint警告。
