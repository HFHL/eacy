# 本地参考实现与已知差距

2026-12-13 进行的静态核对和临时副本测试。下文路径相对于本地参考目录 `eacy_edc-main/`。GitHub 初始提交不包含该目录、六份 HTML 原型、安装依赖或患者资料。新克隆可独立阅读文档并执行看板检查。不要从不明地址获取代码或要求其他人上传包含患者资料的整个目录。

## 可以从哪里读起

| 需求 | 参考文件 | 边界 |
|---|---|---|
| 受试者、表单和访视 | `docs/product/domain-model.md`、`docs/database/eacy-schema.sql` | 受试者、图片、候选均绑定项目。科室患者库及跨课题授权需要独立建模 |
| 原件定位与候选提交 | `apps/web/src/pages/project/OcrEvidenceReviewDialog.vue`、`FormOcrDialog.vue` | 可参考证据区域、切换与确认流程，需增加多就诊隔离和按字段核验 |
| 决策和审计 | `apps/api/src/main/java/com/eacy/edc/ai/application/AiFormCandidateTransactionService.java` | 复核原子提交、修订和审计回滚 |
| 模型和任务 | `apps/worker/src/main/java/com/eacy/worker/ai/AiJobHandler.java`、`AiProviderProperties.java` | 已有文本与视觉端点及环境凭据引用，缺个人订阅与多连接策略。兼容适配器要求 JPEG 或 PNG，PDF 需逐页处理 |
| 随访 | `apps/worker/src/main/java/com/eacy/worker/followup/FollowUpGenerationRepository.java` | 已有起算日、访视窗口和逾期逻辑。新增资料的跨课题影响需要单独计算 |
| 业务接口 | `packages/contracts/openapi.yaml` | 仅将任务所需命令包装为受限工具，禁止把全部接口直接开放给 Agent |

本地的六份设计原型涵盖待办、导入、患者、项目、核验和随访。其演示数据与交互不代表已实现服务。已有产品设计稿中的虚构案例可用于重新生成测试数据。

## 实测基线及复验范围

- 参考源码目录运行 `make verify-contracts` 通过，检查权限 JSON 和 OpenAPI 文件头。另抽查了 10 条路径的客户端、控制器和契约定义。两者均不能证明服务已经联调。
- 在临时副本 `apps/web` 运行 `npm run test`，共 1,353 项，1,349 通过，4 项失败。OCR、核验和随访等专项 128 项均通过，属于全量集合。原始包与本地版本的下载组件都在固定测试文件过期后复现 4 项失败。以 2026-09-12 22:10 +08:00 为界，前一分钟 40/40，后一分钟 36/40。修复时用可控时钟并覆盖过期与未过期两种行为。
- `npm run build` 在原始归档副本通过。本地配置额外注册 `apps/web/dev-mock-plugin.ts`，默认拦截开发服务器的 API 请求。类型检查报告 5 个可能为空的访问错误，构建失败。接入基线前明确模拟开关并修复类型检查，保留每条失败记录。
- 参考 API 专项 `mvn -f apps/api/pom.xml -Dtest=AiOcrIntegrationTest,AiFormCandidateIntegrationTest,AiFormCandidateAuditRollbackIntegrationTest test` 通过 6 项。Worker 专项 `mvn -f apps/worker/pom.xml -Dtest=FollowUpGenerationIntegrationTest,OpenAiCompatibleProviderAdapterTest test` 通过 23 项。首次下载依赖连接中断，重试成功。实测用 JDK 27 编译目标 21、H2 测试库，未证明 PostgreSQL 或生产可用。
- 尚未验证真实院内推理、实际个人订阅资格、医院系统、生产数据、全量后端及完整端到端流程。上述历史结果不能用于勾选新项目的交付状态。

如参考目录可用，按其内部开发规则和 Makefile 验证。没有参考目录时，首项任务可基于已提交的产品行为和合成数据独立实现。任何引入参考代码的决定均需明确来源、可用范围及保留的许可证。
