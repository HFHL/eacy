# Eacy Agent 院内试点交付计划

> 开发 Agent 按 Superpowers 的 executing-plans 流程逐项执行。默认在当前会话实现。状态只写[交付看板](../../PROGRESS.md)，每次按[验收手册](../../ACCEPTANCE.md)和[根目录规则](../../../AGENTS.md)复验。

**目标**　让医生上传病历或 Excel，完成五例试填、原件核验、随访更新和两版可追溯的研究表。

**设计依据**　[业务场景](../specs/2026-12-12-eacy-product-design.md)与[Agent 架构](../specs/2026-12-13-eacy-agent-architecture.md)。Vue 工作台与 Agent 都经 Spring Boot 领域服务操作研究数据。TypeScript 运行时负责对话和工具选择，Worker 处理长任务，PostgreSQL 保存业务与进度，院内对象存储保存原件。

**执行边界**　后端启动和验证命令见[后端说明](../../../apps/api/README.md)。计划中的路径和接口以实际交付为准。EA-01 确定前端的目录、启动与验证命令后，后续任务沿用其约定，若命名调整同步更新本文。任何阶段均不得提交真实资料、个人密钥或未经授权的参考源码。试点核心流程不依赖个人订阅和外部服务。

## 每项任务的执行顺序

1. 核对同编号验收场景和依赖。记录基线、范围、最小正常用例和拒绝用例，在任务记录中写下本次实际步骤。
2. 把表中反例写成可重复测试，先确认它因缺少预期行为而失败。外部接口使用可统计请求次数的隔离替身。测试与业务实现分开保存。
3. 实现一条可操作路径，运行定向测试及受影响模块的类型检查、构建和回归。保存真实结果。不把模拟联调计作实网验证。
4. 交给独立审查者核对差异，修复并复验。给用户最短检验路径、预期结果、未验证部分。获得明确结论再更新验收状态。

## EA-16 后端基础（独立于工作台）

以 [EA-16](../../ACCEPTANCE.md#ea-16) 单独验收。使用 Java 21、Spring Boot、PostgreSQL 和 Flyway，在 `apps/api` 先跑通空库启动、健康检查、任务幂等创建、状态变更与事件恢复。使用临时库测试竞争、越界、回滚和恢复。任务仅有服务内部调用入口，暂不定义患者、课题规则、模型提供商或 UI 契约。后续 EA-03 复用同一套持久化记录，另验真实身份授权、人工决定、调度、SSE 和前端交互。

### 不依赖界面的开发顺序

| 范围 | 可以先落实的约束 | 暂缓决定 |
|---|---|---|
| EA-16 任务记录 | 数据库版本、幂等创建、事件顺序、并发冲突、取消与恢复 | 具体任务名称、输入内容、面板与交互 |
| 服务端身份与授权 | 开放业务入口前，从可信身份建立范围。按动作重验，拒绝越权与撤权后的访问 | 医院登录协议、角色配置和科室工作流 |
| EA-02 模型网关 | 未知数据按受限处理，院内失败不自动外发，隔离替身统计调用次数 | 模型厂商、提示词、外部连接 |
| EA-03 执行与恢复 | 将任务与步骤、租约和结果引用关联，恢复前重验，拒绝迟到结果 | 业务工具清单、页面与人工决定具体内容 |

本表只说明设计边界。后续若需脱离原有界面依赖单独交付，先拆出独立验收场景。临床表结构、取值算法、随访窗口等留到业务口径确认后。

## 第一阶段 · 工作台能安全接任务

### EA-01 从干净克隆开始

交付第一条可运行的产品路径。可独立实现合成演示，参考代码获准范围由负责人确认。无需复制旧仓库或病历目录。

- [ ] 在 `tests/fixtures/p017.ts` 生成仅含虚构编号和两次就诊的对象。在 `tests/smoke/workspace.spec.ts` 写两个断言，缺入口时先记录失败。
- [ ] 在 `apps/web/src/Workspace.vue` 提供固定的演示标识和可刷新定位的患者视图。在 `apps/web/src/dataSource.ts` 显式选择演示或真实适配器，禁止真实接口失败后回落到样本。
- [ ] 建立根目录依赖清单、锁文件和脚本，将实际工具版本与命令写入 README。建议将 `npm ci`、`npm run dev:demo`、`npm run test:smoke`、`npm run build` 作为首个前端运行约定。测试自行启动并关闭临时服务。
- [ ] 在不含参考目录的干净副本中验证。演示界面刷新后仍显示 P-017，真实模式未配置端点时显示不可用。记录命令、结果及回退方法。

建议首个浏览器测试表达如下，路径和选择器由该任务建立。

```ts
import { test, expect } from '@playwright/test'

test('演示状态可见，刷新后仍在同一患者', async ({ page }) => {
  await page.goto('/demo/patients/P-017')
  await page.reload()
  await expect(page.getByTestId('source')).toHaveText('合成演示')
  await expect(page.getByTestId('patient')).toHaveText('P-017')
})

test('真实服务未配置时不显示演示病例', async ({ page }) => {
  await page.goto('/live/patients/P-017')
  await expect(page.getByRole('alert')).toContainText('服务不可用')
  await expect(page.getByTestId('patient')).toHaveCount(0)
})
```

### EA-02 到 EA-03

| 编号 | 建议文件或模块 | 输入与交付 | 先验证的反例 |
|---|---|---|---|
| EA-02 | `packages/contracts/model.ts`、`apps/agent/src/gateway/`、`tests/gateway/egress.test.ts` | 从服务端取得数据分类、允许连接及能力，输出获准的院内连接或拒绝原因，默认拒绝未知范围 | 院内超时、个人模型被选中、混入一段病例摘要三种场景下模拟外网请求都为零 |
| EA-03 | `apps/agent/src/runtime/`、`apps/api/` 任务与事件模块、`apps/web/src/panels/`、`tests/smoke/runs.spec.ts` | 先以假工具实现暂停与恢复，再接 Pi 事件流，输出任务 ID、序号、待决引用。刷新通过快照恢复 | 重复提交只推进一次，跨账号订阅失败，取消后的迟到事件无效 |

## 第二阶段 · 让一个字段从原件走到研究表

| 编号 | 建议文件或模块 | 输入与交付 | 先验证的反例 |
|---|---|---|---|
| EA-04 | `skills/record-import/SKILL.md`、`apps/worker/` 文档作业、`tests/ingestion/` | 文件摘要和页码生成导入批次、分组建议、失败页及拆分确认 | 异人页未确认不得归档，重复页不新增事实 |
| EA-05 | `apps/api/` 患者、就诊及证据模块、`apps/web/src/panels/Timeline.vue`、`tests/evidence/` | 从已确认归属生成时间线，按页和证据区域定位原件 | 切换患者后迟到响应不串图，另一住院的 99.0 不进入本次 |
| EA-06 | `skills/excel-to-crf/SKILL.md`、`apps/agent/src/tools/workbook.ts`、`tests/workbook/` | 表头坐标生成字段草稿、歧义与选择题。可独立于导入任务演示 | 重名列不折叠，第一列不丢失，未选口径不能发布 |
| EA-07 | `apps/api/` 规则版本、`apps/worker/` 试填作业、`tests/rules/` | 固定规则和样本快照生成候选、缺失、冲突与证据。先试填后发布 | 术前值不取 11.2，缺起点不计算时长，批次重试不生成重复候选 |
| EA-08 | `apps/web/src/panels/Verification.vue`、`apps/api/` 核验事务、`tests/review/` | 提交决定、依据和预计版本，输出正式修订及审计 ID | 审计失败不落值，过期请求不覆盖，关键结局拒绝批量确认 |

本阶段的用户检验入口是研究表中 P-017 的“术前白细胞”。点开要同时看到 9.6、原件 B、采样时间和排除其他观测的原因。改动规则应先产生差异预览。

## 第三阶段 · 跨课题、随访与交付

| 编号 | 建议文件或模块 | 输入与交付 | 先验证的反例 |
|---|---|---|---|
| EA-09 | `apps/api/` 课题授权与入组、`skills/cohort-screening/SKILL.md`、`tests/scope/` | 根据当前授权与入排规则提出建议，研究者确认后建立课题映射，按各自口径引用事实 | 撤销授权后旧链接不可用，异口径不复用确认结论 |
| EA-10 | `apps/worker/` 随访调度、`apps/web/src/panels/Followup.vue`、`tests/followup/` | 以起算事件和窗口生成日程，待办与日历共享任务，补录证据触发定向复核 | 未联系上不能写否，乙不产生无关待办，重试不重复通知 |
| EA-11 | `apps/api/` 冻结与下载、`apps/worker/` 导出、`tests/exports/` | 按列序生成 A、B 两版文件、摘要与变更清单 | 旧版摘要不变，过期链接被拒，重复请求不多发制品 |
| EA-15 | `tests/acceptance/`、`docs/records/EA-15.md` | 按主线回放，核对 PostgreSQL、对象权限、院内推理、恢复与回退，报告主动操作时间 | 断网、撤权和重启后仍不串档、不外传、不重复写入。缺少真实依赖时明确阻塞项 |

## 可选接入 · 与试点主线分开验收

| 编号 | 建议文件或模块 | 输入与交付 | 先验证的反例 |
|---|---|---|---|
| EA-12 | `apps/agent/src/providers/`、`apps/web/src/panels/Models.vue`、`tests/providers/` | 机构连接和个人偏好产生版本化路由，分开文本和视觉，测试预算与撤销 | 禁止未批准地址、凭据泄漏和静默切换到付费连接 |
| EA-13 | `apps/agent/src/auth/`、`tests/subscription/` | 按客户端资格分别启用官方授权，显示额度来源及断开按钮 | 未获资格不展示可连接，不共享令牌。未做真实授权时保留未验证说明 |
| EA-14 | `apps/agent/src/connectors/`、`tests/mcp/` | 只读模拟检验服务按项目取数，返回证据引用与审计 ID | 工具输出含恶意指令仍不可外传，不允许跨项目查询 |

每项计划以同编号验收场景为交付依据。计划中的示范代码、未来命令和建议路径都不能作为已实现证据。
