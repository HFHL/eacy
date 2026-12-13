# Eacy 后端

[EA-16](../../docs/ACCEPTANCE.md#ea-16) 提供一个能独立启动的 Spring Boot 服务。PostgreSQL 保存任务身份和状态事件。[EA-17](../../docs/ACCEPTANCE.md#ea-17) 增加身份校验和本人权限查询。默认仅监听本机。前端、真实医院登录、模型、病历、文件存储和任务执行均未接入。

## 验证与启动

从仓库根目录用 JDK 21、Maven 3.9 和普通用户执行。验证用临时 PostgreSQL 17.12 进程，退出后清理。临时数据库的 TCP 只绑定回环地址，Linux 上还会创建本机 Unix 套接字。测试使用本机信任认证，请在隔离开发机或 CI 中运行。首次构建需要能下载 Maven 依赖，临时目录要允许执行。Linux x86-64 为默认平台，其他平台可附加对应的 `-Dpostgres.platform=darwin-arm64v8`、`darwin-amd64`、`linux-arm64v8` 或 `windows-amd64`。

```sh
mvn -f apps/api/pom.xml clean verify
```

如要手动启动，请先准备专用空开发库，推荐 PostgreSQL 17（至少 15）。通过环境注入 `EACY_DB_URL`、`EACY_DB_USER`、`EACY_DB_PASSWORD`，例如 URL 为 `jdbc:postgresql://127.0.0.1:5432/eacy_dev`。不要在 URL 中附加凭据。首次启动时 Flyway 创建 `eacy` schema、任务表和授权表，需要对应权限。禁止连接真实医院数据库。没有配置数据库时服务启动失败。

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
- 权限只覆盖指定范围的动作。仍须校验资源归属、患者授权、版本和高风险确认。内部存储层不自动鉴权，未来对外任务入口需先通过上述服务，再用服务端确认的范围调用存储。异步 Worker 需要单独的身份与重验流程。

## 任务记录的调用约定

[RunStore](src/main/java/com/eacy/api/runs/RunStore.java) 是内部 Java 服务。没有任务 HTTP 路由。调用方必须先鉴权并从服务端生成 `RunScope`，机构、科室、操作者和可选课题要逐一匹配。空课题只匹配尚未建课题的任务。范围匹配不能代替鉴权、权限撤销检查或患者授权。

| 调用 | 行为 |
|---|---|
| `create` | 提供 UUID 幂等键和规范化输入的 SHA-256 小写十六进制摘要。同一范围、键和摘要重放返回原始创建事件。更换摘要抛出 `Conflict` |
| `snapshot` | 读取当前版本。范围不符与编号不存在统一抛出 `NotFound` |
| `advance` | 提供期望版本和目标状态。过期、非法跳转或并发落败会抛出 `Conflict`，调用方应重读当前状态 |
| `eventsAfter` | 从 0 开始或传入已处理的最后版本，每次按升序取最多 100 条，游标本身不返回 |

版本从 1 开始，主键保证同一任务的同一版本只能追加一次。最新事件即快照。状态从 `QUEUED` 到 `RUNNING`，可等待人工或作业，恢复后继续运行。成功、失败和取消都是终态，详见[状态转换](src/main/java/com/eacy/api/runs/RunStatus.java)。

恢复范围限于任务状态和事件。执行参数引用、步骤结果、Worker 租约、业务幂等、临床审计和患者级授权均需后续交付。任务事件不能充当临床审计记录。不要把病历正文、凭据或对话写进任务表。
