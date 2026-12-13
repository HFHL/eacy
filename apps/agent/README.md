# 模型网关

[EA-18](../../docs/ACCEPTANCE.md#ea-18) 提供可在服务端调用的 TypeScript 模块，不监听端口。当前没有真实模型连接，也没有预置凭据。与工作台、任务服务、医院网络出口的联调在 EA-02 单独验收。

## 本地验证

从仓库根目录执行 `make verify-gateway`，需要 Node.js 22+ 和 npm。没有安装依赖时会按锁文件安装开发工具。也可手动执行以下命令。

```sh
npm ci --ignore-scripts
npm run test:gateway
```

测试用两个仅绑定 `127.0.0.1` 的临时 HTTP 服务，分别计数院内与外部请求。检查[测试用例](../../tests/gateway/egress.test.ts)中的固定样本、超时、权限变化、重定向和对照。所有端点均为模拟，不产生模型计费。样本中的检验值来自固定响应，不能用于评估模型准确率。

## 服务端接入

[createModelGateway](src/gateway/index.ts) 接受机构批准的连接列表、任务读取器、凭据读取器和可选的事件接收器。调用时只需要任务编号，可指定已注册的连接编号。示例中的读取器由宿主服务实现。

```ts
const infer = createModelGateway({
  connections: approvedConnections,
  loadTask: (taskId, signal) => authorizedSnapshotForCurrentActor(taskId, signal),
  readCredential: (reference, signal) => vault.read(reference, signal),
  onEvent: event => metrics.record(event),
  timeoutMs: 30_000,
})
const result = await infer({ taskId })
```

- [契约](../../packages/contracts/model.ts)中的 `ModelTask` 由服务端构造。每次调用都要在当前用户上下文中核对机构、科室、课题、患者、动作和版本，无权时返回 `null`。不得从浏览器、模型或附件直接构造授权、用途和分类。网关不推断内容中的真实身份，也无法纠正错误的数据标签。
- `parts` 是本次完整输入，包含正文、原件、OCR、图像、摘要和工具结果等。所有材料按用户内容发送。只支持文本和内嵌 JPEG、PNG 的标准 Base64，不拉取远程图片。最多 64 项，编码后请求上限 8 MiB，响应上限 1 MiB。返回文本仍需按输入数据等级保护，不执行其中的指令。
- 连接按 `id` 选择。配置里的 `origin` 是规范化的协议、主机和可选非默认端口，不含末尾斜线、路径、查询或密钥。院内使用 HTTPS 和 RFC 1918 私网 IPv4 字面地址。仅 `127.0.0.1` 可用明文 HTTP 做本机测试。私网地址不等同于机构授权，实际部署还需审核地址、证书、上游路由并配置网络出口限制。
- 连接指定 `model`、`protocol` 和可选 `vision`。图像需要显式开启视觉能力。协议 `openai-chat` 请求 `/v1/chat/completions`，`ollama-chat` 请求 `/api/chat`，均为非流式。需要认证时只在配置里放 `credentialRef`，经授权后按引用读取 Bearer 凭据。同一引用只能绑定同一地址和连接类型。个人与机构外部连接即使使用同一供应商也必须使用不同凭据。不要在连接编号、模型名或日志中使用患者信息。
- 未指定连接时只能用任务允许的院内 `primaryId`。个人连接始终拒绝。外部连接同时要求机构配置 `allowExternal: true`、任务策略 `permitExternal: true`、本次显式选择、编号在 `allowedIds` 中，且用途与每项分类均为同一个 `public` 或同一个 `synthetic`。这两类任务必须从空上下文构造。临床、混合、缺失及未知分类均不得外发。
- 单次调用只发一个请求，不跟随重定向，不重试，不切换模型。总时限覆盖任务、凭据、网络及读取响应，默认 30 秒，最大 300 秒。超时会取消传输，读取器也应响应 `AbortSignal`。超时不能证明上游已停止计算。

## 结果处理

成功结果包括 `ok`、`requestId` 和受保护的 `text`。响应必须是有效 UTF-8 JSON，包含非空文本。若协议返回角色或结束原因，只接受 `assistant` 和 `stop`。Ollama 还须明确返回 `done: true`。失败只有 `ok`、`requestId` 与固定错误码。调用方按下表处理。

| 错误码 | 处理 |
|---|---|
| `DENIED` | 检查当前授权、用途和连接白名单 |
| `INVALID_INPUT` | 修正内容格式或缩小输入 |
| `CAPABILITY_MISMATCH` | 检查视觉能力 |
| `CREDENTIAL_UNAVAILABLE` | 由管理员核对凭据引用 |
| `TIMEOUT`、`UNAVAILABLE` | 暂停并提示，不能改用外部模型 |
| `INVALID_RESPONSE` | 不使用结果，核对协议与响应完整性 |

运行事件只提供随机请求编号、注册连接编号、配置的模型名、状态和耗时。事件接收器用于运行统计，其故障不重发模型请求，不能替代正式审计。尚未提供真实授权读取器、密钥服务、预算管理、运行记录持久化或生产网络隔离。
