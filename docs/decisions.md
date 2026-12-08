# DailyFlow 独立实现决策

2026-10-27，用户授权进入 Phase 2。以下规则是独立产品设计，不作为指尖时光行为结论。

- ADR-001：Phase 1 只验收静态研究范围，用户主动豁免 A—J；不再调用手机 ADB。历史截图和 E2/E3 原始证据不删除、不伪造。
- ADR-002：日期采用 java.time.LocalDate，并以 epochDay 存储；完成状态唯一键为 taskId + date。创建/更新时间使用毫秒时间戳，二者不混用。暂不实现时刻提醒，不需要精确闹钟及通知权限。
- ADR-003：Task 保存定义；可选 RecurrenceRule 保存 DAILY/WEEKLY、正整数间隔、周几掩码和可选结束日期；Category 可选；TaskDayState 只在实际完成时保存；TaskException 保存单次标题/备注覆盖或单日删除。绝不预建未来实例。
- ADR-004：每日从 startDate 起每 interval 天；每周以周一为周起点，第一周按 startDate 截断，每 interval 周匹配所选周几；结束日期包含当天。跨月、跨年、闰年按 LocalDate 运算。无月度或年度重复，避免未经设计的月底政策。
- ADR-005：单次编辑仅覆盖标题/备注，不移动该次发生日期；系列标题/备注修改影响未覆盖的全部日期（包含历史），完成日期不变，已存在单次覆盖仍优先。改变整个系列日期/规则暂不开放，待单独设计历史保留策略。
- ADR-006：删除单个重复实例只写当天例外并移除当天完成记录；删除整个任务系列级联删除其规则、日状态和例外。非重复任务“删除单次”即删除该任务。分类删除不删除任务，仅将 categoryId 置空。
- ADR-007：Repository 中修改为 Room 事务；日清单由一条 JOIN 查询观察任务、规则、当天状态及例外，经纯规则函数过滤，避免多个 Flow 拼接产生不一致快照。排序依次为 sortOrder、createdAt、id。
- ADR-008：数据库 v1 导出并保留 Room schema；不使用 destructiveMigration。当前没有 v1 到后续版本迁移，不把开库/重开库测试当作跨版本迁移通过。
- ADR-009：应用包名 com.dailyflow.app；minSdk 26、compile/target 35；无网络权限、无登录、无原应用素材，关闭系统备份。构建依赖的联网需求与 App 运行联网权限分别记录。
- ADR-010：先交付基础工程/模型增量；基础 APK 不等于完整任务 App。Robolectric 是 Windows 主机 Android 框架测试，不能替代模拟器或红米真机测试。
