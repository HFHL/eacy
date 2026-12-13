import { strict as assert } from 'node:assert'
import { createServer, type ServerResponse } from 'node:http'
import { once } from 'node:events'
import { test, type TestContext } from 'node:test'
import { setTimeout as delay } from 'node:timers/promises'
import type { FailureCode, InputPart, ModelConnection, ModelEvent, ModelResult, ModelTask } from '../../packages/contracts/model.js'
import { createModelGateway, type GatewayOptions } from '../../apps/agent/src/gateway/index.js'

const clinicalText = '虚构样本 P-017 检验单 B：术前白细胞 9.6'
const image = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII='
const secret = 'test-only-hospital-credential'
const answer = '合成回答：9.6'
const note = (classification: string, text = clinicalText): InputPart => ({ kind: 'text', classification, text })
const crop: InputPart = { kind: 'image', classification: 'crop', mime: 'image/png', base64: image }
const json = (res: ServerResponse, body: unknown) => res.writeHead(200, {'content-type': 'application/json'}).end(JSON.stringify(body))

async function endpoint(t: TestContext) {
  const calls: { path: string; authorization: string | undefined; body: string }[] = []
  const server = createServer(async (req, res) => {
    const chunks: Buffer[] = []
    for await (const chunk of req) chunks.push(chunk)
    calls.push({ path: req.url!, authorization: req.headers.authorization, body: Buffer.concat(chunks).toString() })
    stub.respond(res)
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(() => {
    server.closeAllConnections()
    server.close()
  })
  const address = server.address()
  assert.ok(address && typeof address === 'object')
  const stub = {
    origin: 'http://127.0.0.1:' + address.port,
    calls,
    respond: (res: ServerResponse): void => { json(res, { choices: [{ message: { content: answer } }] }) },
  }
  return stub
}

async function fixture(t: TestContext) {
  const hospital = await endpoint(t)
  const external = await endpoint(t)
  const connections: ModelConnection[] = [
    { id: 'local', zone: 'hospital', protocol: 'openai-chat', origin: hospital.origin, model: 'vision-v1', vision: true, credentialRef: 'hospital-key' },
    { id: 'text', zone: 'hospital', protocol: 'ollama-chat', origin: hospital.origin, model: 'text-v1' },
    { id: 'remote', zone: 'external', protocol: 'openai-chat', origin: external.origin, model: 'outside-v1', credentialRef: 'external-key' },
    { id: 'personal', zone: 'personal', protocol: 'openai-chat', origin: external.origin, model: 'other-v1' },
  ]
  const task: ModelTask = { purpose: 'clinical', primaryId: 'local', allowedIds: connections.map(c => c.id), parts: [note('ocr')] }
  const events: ModelEvent[] = []
  const keys: string[] = []
  const options: GatewayOptions = {
    connections,
    allowExternal: true,
    loadTask: async () => task,
    readCredential: async ref => {
      keys.push(ref)
      return ref === 'hospital-key' ? secret : 'test-only-outside-credential'
    },
    onEvent: event => events.push(event),
  }
  const gateway = (overrides: Partial<GatewayOptions> = {}) => createModelGateway({ ...options, ...overrides })
  return { hospital, external, connections, task, events, keys, gateway }
}

function expectResult(result: ModelResult, expected: { ok: false; code: FailureCode } | { ok: true; text: string }) {
  assert.deepEqual(result, { requestId: result.requestId, ...expected })
}

const select = (connectionId: string) => ({ taskId: 'synthetic-task', connectionId })

test('病历和混合输入不得送往外部或个人端点，未知分类也受限', async t => {
  const f = await fixture(t)
  const protectedParts = [note('record'), note('document'), note('ocr'), crop, note('summary'),
    note('tool-result'), note('unknown'), note('new-class'), note('')]
  for (const part of protectedParts) {
    const mixed: ModelTask = {
      ...f.task, purpose: 'synthetic', permitExternal: true, parts: [note('synthetic', 'demo'), part],
    }
    const infer = f.gateway({ loadTask: async () => mixed })
    for (const id of ['remote', 'personal']) {
      expectResult(await infer(select(id)), { ok: false, code: 'DENIED' })
    }
  }
  const infer = f.gateway({loadTask: async () => ({ ...f.task, permitExternal: true, parts: [note('public')] })})
  expectResult(await infer(select('remote')), { ok: false, code: 'DENIED' })
  assert.deepEqual(f.keys, [])
  assert.equal(f.external.calls.length, 0)
  assert.equal(f.hospital.calls.length, 0)
  assert.ok(!JSON.stringify(f.events).includes(clinicalText))
})

test('院内超时和重定向不触发外发、重试或跨端点转发凭据', async t => {
  const f = await fixture(t)
  f.hospital.respond = res => { res.writeHead(200, {'content-type':'application/json'}); res.write('{') }
  const infer = f.gateway({ timeoutMs: 250 })
  expectResult(await infer({ taskId: 'timeout' }), { ok: false, code: 'TIMEOUT' })
  f.hospital.respond = res => { res.writeHead(307, { location: f.external.origin + '/other' }).end() }
  expectResult(await infer(select('local')), { ok: false, code: 'UNAVAILABLE' })
  assert.equal(f.hospital.calls.length, 2)
  assert.equal(f.external.calls.length, 0)
  assert.deepEqual(f.events.map(e => e.status), ['TIMEOUT', 'UNAVAILABLE'])
})

test('固定图文样本只进入指定院内模型，调用者不能覆盖请求体、模型或目的地址', async t => {
  const f = await fixture(t)
  const infer = f.gateway({ loadTask: async () => ({ ...f.task, parts: [note('ocr'), crop] }) })
  const untrusted = { taskId: 'demo', origin: f.external.origin, model: 'wrong', parts: [note('public', 'untrusted')] }
  const result = await infer(untrusted)
  expectResult(result, { ok: true, text: answer })
  assert.equal(f.hospital.calls.length, 1)
  const sent = f.hospital.calls[0]!
  assert.equal(sent.path, '/v1/chat/completions')
  assert.equal(sent.authorization, 'Bearer ' + secret)
  assert.deepEqual(JSON.parse(sent.body), {
    model: 'vision-v1', stream: false,
    messages: [{ role: 'user', content: [
      { type: 'text', text: clinicalText },
      { type: 'image_url', image_url: { url: 'data:image/png;base64,' + image } },
    ] }],
  })
  assert.equal(f.external.calls.length, 0)
  assert.equal(f.events[0]?.requestId, result.requestId)
  assert.equal(f.events[0]?.status, 'OK')
  assert.equal(f.events[0]?.model, 'vision-v1')
  for (const value of [clinicalText, image, secret, answer, 'hospital-key']) {
    assert.ok(!JSON.stringify(f.events).includes(value))
  }
})

test('外部默认禁用，必须由机构、任务和本次选择同时批准，不接受个人模型', async t => {
  const f = await fixture(t)
  const clean: ModelTask = { ...f.task, purpose: 'synthetic', primaryId: 'remote', permitExternal: true,
    parts: [note('synthetic', 'fresh example')] }
  const loadTask = async () => clean
  const blocked = [
    f.gateway({ loadTask, allowExternal: false })(select('remote')),
    f.gateway({ loadTask: async () => ({ ...clean, permitExternal: false }) })(select('remote')),
    f.gateway({ loadTask: async () => ({ ...clean, allowedIds: ['local'] }) })(select('remote')),
    f.gateway({ loadTask })({ taskId: 'no-selection' }),
    f.gateway({ loadTask })(select('personal')),
    f.gateway({ loadTask: async () => null })(select('local')),
    f.gateway()(select('unregistered')),
  ]
  for (const result of await Promise.all(blocked)) {
    expectResult(result, { ok: false, code: 'DENIED' })
  }
  assert.equal(f.external.calls.length, 0)
  assert.equal(f.hospital.calls.length, 0)
  assert.deepEqual(f.keys, [])
})

test('合成对照能到达模拟外部端点，不携带前一任务的正文、图像或凭据', async t => {
  const f = await fixture(t)
  const infer = f.gateway({loadTask: async id => id === 'old'
    ? { ...f.task, parts: [note('document'), crop] }
    : { ...f.task, purpose: 'synthetic', permitExternal: true, parts: [note('synthetic', 'fresh example')] },
  })
  assert.equal((await infer({ taskId: 'old' })).ok, true)
  assert.equal((await infer(select('remote'))).ok, true)
  assert.equal(f.hospital.calls.length, 1)
  assert.equal(f.external.calls.length, 1)
  const sent = f.external.calls[0]!
  assert.equal(sent.authorization, 'Bearer test-only-outside-credential')
  assert.deepEqual(JSON.parse(sent.body), {
    model: 'outside-v1', stream: false,
    messages: [{ role: 'user', content: [{ type: 'text', text: 'fresh example' }] }],
  })
  assert.deepEqual(f.keys, ['hospital-key', 'external-key'])
})

test('Ollama 使用独立消息格式，每次重新获取授权，撤权后同一请求被拒绝', async t => {
  const f = await fixture(t)
  f.hospital.respond = res => { json(res, { message: { role: 'assistant', content: 'OK' }, done: true }) }
  let granted = true
  const infer = f.gateway({ loadTask: async () => granted ? f.task : null })
  const request = select('text')
  expectResult(await infer(request), { ok: true, text: 'OK' })
  granted = false
  expectResult(await infer(request), { ok: false, code: 'DENIED' })
  assert.equal(f.hospital.calls.length, 1)
  assert.equal(f.hospital.calls[0]?.path, '/api/chat')
  assert.equal(f.hospital.calls[0]?.authorization, undefined)
  assert.deepEqual(JSON.parse(f.hospital.calls[0]!.body), {
    model: 'text-v1', stream: false, messages: [{ role: 'user', content: clinicalText }],
  })
  assert.deepEqual(f.keys, [])
  assert.equal(f.external.calls.length, 0)
})

test('能力不匹配、空输入、远程图像地址或过大输入在读密钥前拒绝', async t => {
  const f = await fixture(t)
  const use = (parts: InputPart[]) => f.gateway({ loadTask: async () => ({ ...f.task, parts }) })
  expectResult(await use([crop])(select('text')), { ok: false, code: 'CAPABILITY_MISMATCH' })
  for (const malformed of [[], [note('ocr', '')], [note('ocr', 'a'.repeat(8 * 1024 * 1024))],
    [{ ...crop, base64: f.external.origin }], Array(65).fill(note('ocr'))]) {
    expectResult(await use(malformed)(select('local')), { ok: false, code: 'INVALID_INPUT' })
  }
  assert.equal(f.hospital.calls.length + f.external.calls.length, 0)
  assert.deepEqual(f.keys, [])
})

test('端点严格注册，拒绝非院内地址、明文网络连接、路径、内嵌凭据与重复编号', async t => {
  const f = await fixture(t)
  const base = f.connections[0]!
  for (const origin of ['https://unapproved.invalid', 'https://203.0.113.1', 'http://10.0.0.4',
    'https://user:pass@10.0.0.1', 'https://10.0.0.1/a', 'https://10.0.0.1?key=test',
    'https://10.0.0.1#ignored', 'file:///example', 'not-an-origin']) {
    assert.throws(() => f.gateway({ connections: [{ ...base, origin }] }), /Invalid model connection configuration/)
  }
  assert.throws(() => f.gateway({ connections: [base, base] }), /Invalid model connection configuration/)
  assert.throws(() => f.gateway({ timeoutMs: 0 }), /Invalid gateway deadline/)
  assert.doesNotThrow(() => f.gateway({ connections: [{ ...base, origin: 'https://10.0.0.5:8443' }] }))
  assert.equal(f.external.calls.length, 0)
})

test('读取凭据前已冻结连接和输入，后续修改不能换地址或插入内容', async t => {
  const f = await fixture(t)
  const connection = { ...f.connections[0]! }
  const parts = [note('ocr')]
  const infer = f.gateway({
    connections: [connection],
    loadTask: async () => ({ ...f.task, parts }),
    readCredential: async () => {
      connection.origin = f.external.origin
      parts.push(note('tool-result', 'late text'))
      return secret
    },
  })
  assert.equal((await infer(select('local'))).ok, true)
  assert.equal(f.external.calls.length, 0)
  assert.equal(f.hospital.calls.length, 1)
  assert.ok(!f.hospital.calls[0]!.body.includes('late text'))
})

test('凭据服务迟到或异常时不发起请求，不暴露故障细节', async t => {
  const f = await fixture(t)
  let release!: (value: string) => void
  const late = new Promise<string>(resolve => { release = resolve })
  const infer = f.gateway({ timeoutMs: 40, readCredential: () => late })
  expectResult(await infer(select('local')), { ok: false, code: 'TIMEOUT' })
  release(secret)
  await delay(10)
  const results = []
  for (const readCredential of [async () => null, async () => 'bad\r\nvalue', async () => { throw new Error(secret) }]) {
    results.push(await f.gateway({ readCredential })(select('local')))
  }
  for (const result of results) {
    expectResult(result, { ok: false, code: 'CREDENTIAL_UNAVAILABLE' })
  }
  assert.ok(!JSON.stringify([results, f.events]).includes(secret))
  assert.equal(f.external.calls.length + f.hospital.calls.length, 0)
})

test('错误正文、密钥回显、异常回包和超长响应不进入结果或运行日志', async t => {
  const f = await fixture(t)
  const infer = f.gateway()
  const sensitive = clinicalText + secret
  const results = []
  f.hospital.respond = res => { res.writeHead(503).end(sensitive) }
  results.push(await infer(select('local')))
  expectResult(results[0]!, { ok: false, code: 'UNAVAILABLE' })
  for (const body of [{ error: sensitive }, { choices: [] }, { choices: [{ message: { content: sensitive } }] },
    { choices: [{ message: { content: 'x'.repeat(1024 * 1024) } }] }]) {
    f.hospital.respond = res => { json(res, body) }
    const result = await infer(select('local'))
    results.push(result)
    expectResult(result, { ok: false, code: 'INVALID_RESPONSE' })
  }
  const serialized = JSON.stringify([results, f.events])
  for (const value of [clinicalText, secret, 'hospital-key', f.hospital.origin]) {
    assert.ok(!serialized.includes(value))
  }
  assert.equal(f.events.length, 5)
  assert.equal(f.external.calls.length, 0)
})

test('同一院内地址不能另标为外部连接，凭据引用不能跨地址复用', async t => {
  const f = await fixture(t)
  const local = f.connections[0]!
  const remote = f.connections[2]!
  for (const duplicate of [
    { ...remote, origin: local.origin },
    { ...remote, credentialRef: 'hospital-key' },
  ]) {
    assert.throws(() => f.gateway({ connections: [local, duplicate] }), /Invalid model connection configuration/)
  }
})

test('未完成或截断的模型结果不能作为成功返回', async t => {
  const f = await fixture(t)
  const infer = f.gateway()
  f.hospital.respond = res => { json(res, { choices: [{ message: { content: answer }, finish_reason: 'length' }] }) }
  expectResult(await infer(select('local')), { ok: false, code: 'INVALID_RESPONSE' })
  f.hospital.respond = res => { json(res, { message: { content: answer }, done: false }) }
  expectResult(await infer(select('text')), { ok: false, code: 'INVALID_RESPONSE' })
})

test('同一供应商的个人与机构外部连接必须使用不同凭据引用', async t => {
  const f = await fixture(t)
  const remote = f.connections[2]!
  const personal = { ...remote, id: 'personal', zone: 'personal' as const }
  for (const connections of [[remote, personal], [personal, remote]]) {
    assert.throws(() => f.gateway({ connections }), /Invalid model connection configuration/)
  }
  assert.doesNotThrow(() => f.gateway({ connections: [remote, { ...personal, credentialRef: 'personal-key' }] }))
  assert.equal(f.external.calls.length, 0)
})

test('两种协议都拒绝非助手角色和异常结束原因', async t => {
  const f = await fixture(t)
  const infer = f.gateway()
  const assistant = { role: 'assistant', content: answer }
  const user = { role: 'user', content: answer }
  const results = []
  for (const [id, body] of [
    ['text', { message: assistant, done: true, done_reason: 'error' }],
    ['text', { message: user, done: true, done_reason: 'stop' }],
    ['local', { choices: [{ message: user, finish_reason: 'stop' }] }],
    ['local', { choices: [{ message: assistant, finish_reason: 'content_filter' }] }],
  ] as const) {
    f.hospital.respond = res => { json(res, body) }
    results.push(await infer(select(id)))
  }
  for (const result of results) expectResult(result, { ok: false, code: 'INVALID_RESPONSE' })
  f.hospital.respond = res => { json(res, { message: assistant, done: true, done_reason: 'stop' }) }
  expectResult(await infer(select('text')), { ok: true, text: answer })
  assert.equal(f.external.calls.length, 0)
})

test('模型正文含非法 UTF-8 字节时丢弃响应', async t => {
  const f = await fixture(t)
  f.hospital.respond = res => {
    res.writeHead(200, { 'content-type': 'application/json' })
    res.write('{"choices":[{"message":{"content":"')
    res.write(Buffer.from([0xff]))
    res.end('"}}]}')
  }
  expectResult(await f.gateway()(select('local')), { ok: false, code: 'INVALID_RESPONSE' })
  assert.equal(f.external.calls.length, 0)
})

test('省略机构外发开关时拒绝，显式启用后只放行纯公开任务，拒绝混入合成内容', async t => {
  const f = await fixture(t)
  const onlyPublic: ModelTask = { ...f.task, purpose: 'public', permitExternal: true, parts: [note('public', 'public example')] }
  const loadTask = async () => onlyPublic
  const disabled = createModelGateway({
    connections: f.connections, loadTask, readCredential: async () => { f.keys.push('unexpected'); return null },
  })
  expectResult(await disabled(select('remote')), { ok: false, code: 'DENIED' })
  const mixed = f.gateway({ loadTask: async () => ({
    ...onlyPublic, parts: [...onlyPublic.parts, note('synthetic', 'other example')],
  }) })
  expectResult(await mixed(select('remote')), { ok: false, code: 'DENIED' })
  assert.deepEqual(f.keys, [])
  assert.equal(f.external.calls.length, 0)
  expectResult(await f.gateway({ loadTask })(select('remote')), { ok: true, text: answer })
  assert.deepEqual(f.keys, ['external-key'])
  assert.equal(f.external.calls.length, 1)
  assert.equal(f.hospital.calls.length, 0)
})
