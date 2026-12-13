# Eacy 后端

[EA-16](../../docs/ACCEPTANCE.md#ea-16) 提供一个能独立启动的 Spring Boot 服务。PostgreSQL 保存任务身份和状态事件。[EA-17](../../docs/ACCEPTANCE.md#ea-17) 增加身份校验和本人权限查询。[EA-19](../../docs/ACCEPTANCE.md#ea-19) 增加服务内部的步骤队列和执行器。默认仅监听本机。前端、真实医院登录、模型、病历和文件存储均未接入。

## 验证与启动

从仓库根目录用 JDK 21、Maven 3.9 和普通用户执行。验证用临时 PostgreSQL 17.12 进程，退出后清理。临时数据库的 TCP 只绑定回环地址，Linux 上还会创建本机 Unix 套接字。测试使用本机信任认证，请在隔离开发机或 CI 中运行。首次构建需要能下载 Maven 依赖，临时目录要允许执行。Linux x86-64 为默认平台，其他平台可附加对应的 `-Dpostgres.platform=darwin-arm64v8`、`darwin-amd64`、`linux-arm64v8` 或 `windows-amd64`。

```sh
mvn -f apps/api/pom.xml clean verify
```

如要手动启动，请先准备专用空开发库，推荐 PostgreSQL 17（至少 15）。通过环境注入 `EACY_DB_URL`、`EACY_DB_USER`、`EACY_DB_PASSWORD`，例如 URL 为 `jdbc:postgresql://127.0.0.1:5432/eacy_dev`。不要在 URL 中附加凭据。首次启动时 Flyway 创建 `eacy` schema、任务表、授权表和执行步骤表，需要对应权限。禁止连接真实医院数据库。没有配置数据库时服务启动失败。

```sh
java -jar apps/api/target/eacy-api-0.1.0-SNAPSHOT.jar
```

在第二个终端执行以下检查，完成后在启动终端按 Ctrl+C 停止。

```sh
curl -fsS http://127.0.0.1:8090/actuator/health/liveness
curl -fsS http://127.0.0.1:8090/actuator/health/readiness
```

正常时两者均返回 HTTP 200 和 `{"status":"UP"}`。数据库连接中断后，就绪检查返回 HTTP 503，存活检查仍可通过。健康检查不返回组件详情。新增迁移前保留可恢复副本，回退时停服务并切回相配的版本与数据库副本，不修改已应用的迁移。

## 身份与权限

唯一新增的 HTTP 路由为 `GET /api/access/me`，读取当前操作者的有效授权。没有注册、登录、签发令牌、修改授权或任务写入接口。健康探针无需登录。测试自己生成临时密钥、签名和两个虚构身份，不需要配置任何账号或连接外部身份服务。

```sh
mvn -f apps/api/pom.xml test -Dtest=AccessTest
```

手动启用时同时提供以下三个环境变量。全部留空时请求受保护路由返回 401。缺项或公钥无效时启动失败。使用本地公钥，不从令牌或远端取密钥。更换配置后需重启。

| 变量 | 内容 |
|---|---|
| `EACY_AUTH_ISSUER` | 可信签发方，与 `iss` 区分大小写精确匹配 |
| `EACY_AUTH_AUDIENCE` | 本 API 专用的受众标识，必须在 `aud` 内 |
| `EACY_AUTH_PUBLIC_KEY` | RSA 公钥，至少 2048 位，X.509 SubjectPublicKeyInfo DER 的单行标准 Base64，不含 PEM 头尾或私钥 |

客户端通过 `Authorization: Bearer <access-token>` 传递 RS256 签名的访问令牌。签发方应使用稳定且唯一的字符串作为 `sub`。服务要求非空 `sub` 和有效 `exp`，校验 `nbf`，时钟容差为零。令牌不要放入 URL 或日志。服务不读取自报的用户编号、角色和权限。部署前还需落实院内签发方、时钟同步、公钥轮换、传输加密和凭据撤销策略。

- 401 表示缺少有效认证。403 表示没有本地有效身份或授权。200 仅返回 `actorId` 和 `grants`，每项包含 `institutionId`、`departmentId`、可空 `projectId` 和 `action`。回复禁用缓存，不建立浏览器会话。
- [V2 迁移](src/main/resources/db/migration/V2__access_control.sql) 不预置任何用户或权限。由可信管理流程将 `(issuer, subject)` 映射到唯一的本地操作者。停用用 `enabled=false`，撤权设置 `revoked_at`，重新授权另加记录。已提交的变更在下次访问时生效，令牌自身的有效期不改变。
- [AccessService.authorized](src/main/java/com/eacy/api/access/AccessService.java) 对短事务逐次检查当前身份与精确范围。服务端选择 `RUN_CREATE`、`RUN_READ` 或 `RUN_CANCEL`，按实际资源确定机构、科室和课题。检查通过后将本地操作者编号传入回调。在事务内共享锁定身份和授权行，撤销与该操作按数据库锁顺序生效。回调不做长任务或远程调用。不要用旧的权限列表代替重验。
- 权限只覆盖指定范围的动作。仍须校验资源归属、患者授权、版本和高风险确认。内部存储层不自动鉴权，未来对外任务入口需先通过上述服务，再用服务端确认的范围调用存储。异步 Worker 使用独立的授权绑定，见下文。

## 任务记录的调用约定

[RunStore](src/main/java/com/eacy/api/runs/RunStore.java) 是内部 Java 服务。没有任务 HTTP 路由。调用方必须先鉴权并从服务端生成 `RunScope`，机构、科室、操作者和可选课题要逐一匹配。空课题只匹配尚未建课题的任务。范围匹配不能代替鉴权、权限撤销检查或患者授权。

| 调用 | 行为 |
|---|---|
| `create` | 提供 UUID 幂等键和规范化输入的 SHA-256 小写十六进制摘要。同一范围、键和摘要重放返回原始创建事件。更换摘要抛出 `Conflict` |
| `snapshot` | 读取当前版本。范围不符与编号不存在统一抛出 `NotFound` |
| `advance` | 仅适用未登记执行计划的任务。提供期望版本和目标状态。过期、非法跳转或并发落败会抛出 `Conflict`，调用方应重读当前状态 |
| `eventsAfter` | 从 0 开始或传入已处理的最后版本，每次按升序取最多 100 条，游标本身不返回 |

版本从 1 开始，主键保证同一任务的同一版本只能追加一次。最新事件即快照。状态从 `QUEUED` 到 `RUNNING`，可等待人工或作业，恢复后继续运行。成功、失败和取消都是终态，详见[状态转换](src/main/java/com/eacy/api/runs/RunStatus.java)。

已登记执行计划的任务还会保存步骤、输入与结果引用、执行次数、租约和失败码。任务事件不能充当临床审计记录。不要把病历正文、凭据或对话写进任务表。

## 任务执行引擎

运行以下命令验证 [StepQueue](src/main/java/com/eacy/api/runs/StepQueue.java) 与 [RunWorker](src/main/java/com/eacy/api/runs/RunWorker.java)。[测试](src/test/java/com/eacy/api/runs/StepQueueTest.java)自动启动隔离数据库，模拟执行器、撤权、写入失败和重启。无需模型账号、业务数据或额外进程。

```sh
mvn -f apps/api/pom.xml test -Dtest=StepQueueTest
```

[V3 迁移](src/main/resources/db/migration/V3__step_execution.sql)新增 `run_step` 和 `worker_grant`，旧任务没有计划，默认不会被领取。没有预置工具、后台轮询器或 Worker 账号。宿主按需要调用一次 `runOnce`，自行控制轮询频率和并发上限。不得让模型或客户端选择处理器、身份或授权绑定。

1. 经身份校验的服务端在同一短事务中创建任务并调用 `enqueue(scope, runId, steps)`。按 1 至 1000 个串行步骤冻结工具名称、正整数契约版本、输入 UUID 和小写 SHA-256。使用 `RunStore.create` 的请求键和输入摘要保证任务幂等。相同计划可重放，修改计划须新建任务。
2. 可信管理员为执行器分配限定机构、科室、课题、工具和版本的 `worker_grant`。空课题只匹配空课题。宿主从可信配置取绑定编号，调用 `runOnce(binding, tool, handler)`。编号是内部授权引用，宿主还需验证执行器身份，不能将编号用作网络认证凭据。
3. 每次轮询最多领取一步。在数据库事务外运行处理器。处理器收到 `Work`，按 `stepId` 去重，验证输入引用、摘要、对象版本和业务授权，响应线程中断，只返回结果 UUID。宿主不得传入真实业务写入工具，直至具备相应的患者授权、业务幂等和审计机制。
4. 调用 `progress(scope, runId)` 按顺序读取步骤编号、次数、结果引用和失败码。调用 `cancel(scope, runId, expectedVersion)` 取消待处理或运行中的计划。取消保留已完成步骤，立即使现有租约失效，停止后续步骤。

任务操作者的 `RUN_CREATE` 授权在登记时固定，领取、续约、写回都要重验原授权、账号状态和当前 Worker 绑定。撤销授权设置 `revoked_at`，重新授权另建记录。旧授权失效的任务不会自动换用新授权继续。读取和取消分别要求操作者仍有 `RUN_READ`、`RUN_CANCEL`。对外接入时仍须在 `AccessService.authorized` 内生成真实的 `RunScope`。执行器无法代替患者级授权或使用结果引用直接访问原件。

### 运行和恢复

- 任务推进、登记和取消要求 PostgreSQL `READ COMMITTED` 隔离级别，拒绝使用旧快照的写事务。`runOnce` 不允许外层事务。领取、续约、结束分别用短事务，配置 5 秒事务超时。PostgreSQL 行锁和唯一索引保证每个任务同时只有一步可领取。占用中的任务可跳过。每次领取更新随机租约令牌，只有当前令牌且未过期时才能提交。接管保持任务为 `RUNNING`，步骤编号不变，次数加一。
- 每步成功后结果和任务事件同时提交。还有下一步时进入 `WAITING_JOB`，最后一步完成后进入 `SUCCEEDED`。单次轮询返回 `COMPLETED` 只表示本步完成。失去租约返回 `LOST_LEASE`，本次未领取返回 `IDLE`。应继续按需轮询，不能据此判定队列已清空。
- `eacy.worker.lease-seconds` 默认 30 秒，可设 3 至 300 秒，按租期的三分之一续约。以数据库时钟判定过期。失联后由下一次获准轮询接管，连续三次领取均失联时，下次获准轮询以 `ATTEMPTS_EXHAUSTED` 结束任务。
- `eacy.worker.timeout-seconds` 为每次处理的等待上限，默认 900 秒，可设 1 至 86400 秒。独立计时线程到期后请求中断处理器，心跳等待数据库锁不会阻碍中断。数据库可用且仍持有租约时，超时记录 `TIMEOUT`，异常或空结果记录 `HANDLER_ERROR`。两者返回 `FAILED`，不保存异常原文，不自动重试。数据库故障向宿主报错，恢复后先核对任务状态。
- 取消或撤权在下次心跳或写回时被执行器发现。超时或中断会请求处理器停止，无法强制终止不响应中断的进程或撤回已发生的外部操作。失联接管可能重复计算，幂等仅覆盖本库的步骤结果和状态。外部系统必须自行按步骤编号去重。
