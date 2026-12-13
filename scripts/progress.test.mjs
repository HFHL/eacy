import test from 'node:test'
import assert from 'node:assert/strict'
import { summarize } from './progress.mjs'

const header = '| 编号 | 交付结果 | 依赖 | 状态 | 负责人 | 下一步或阻塞原因 |\n|---|---|---|---|---|---|\n'
const a = '| EA-01 | 架构 | - | 待办 | - | 建立样例 |'
const b = '| EA-02 | 验证 | EA-01 | 待办 | - | 跑样例 |'
const cases = '## EA-01\n启动工作台\n## EA-02\n核对证据\n'
const run = (rows, records = {}, spec = cases) =>
  summarize(header + rows.join('\n'), spec, id => records[id])
const accepted = a.replace('待办 | -', '已验收 | developer')
const record = '验证结果：通过 3 项\n审查结论：通过 独立审查员复验见 PR 1\n用户验收：通过 2026-12-13 | 项目负责人 | PR 1 | 已确认演示结果'

test('只显示依赖已验收的待办，按看板顺序推荐', () => {
  assert.match(run([a,b]), /可开始.*EA-01.*架构/)
  assert.doesNotMatch(run([a,b]), /可开始.*EA-02/)
  assert.match(run([accepted,b], {'EA-01': record}), /可开始.*EA-02/)
})
test('拒绝残缺表、空表、错号、重号、未知状态、缺验收项', () => {
  for (const rows of [[], [a,a], [a.slice(0,-6)], [a.replace('EA-01','EA-X')], [a.replace('待办','完成')]]) {
    assert.throws(() => run(rows))
  }
  assert.throws(() => run([a,b], {}, '## EA-01\n'), /验收/)
})
test('拒绝无效依赖、循环、提前开工和缺负责人', () => {
  assert.throws(() => run([a,b.replace('EA-01','EA-03')]), /依赖/)
  assert.throws(() => run([a.replace(' | - |',' | EA-02 |'), b]), /循环/)
  assert.throws(() => run([a,b.replace('待办 | -','开发中 | dev')]), /依赖/)
  assert.throws(() => run([a.replace('待办','开发中')]), /负责人/)
})
test('列出阻塞原因，不把待审查当作验收', () => {
  const blocked = a.replace('待办 | -','阻塞 | dev').replace('建立样例','缺少授权')
  assert.match(run([blocked,b]), /阻塞.*EA-01.*缺少授权/)
  const pending = a.replace('待办 | -','待审查 | dev')
  assert.match(run([pending,b], {'EA-01':'验证结果：通过 3 项'}), /已验收 0\/2/)
})
test('完成必须有证据、独立审查结论与用户验收记录', () => {
  for (const evidence of [undefined, '', '验证结果：已跑', record.replace('用户验收：',''), record.replace('审查结论：',''), record.replace('通过', '失败'), record.replace('通过', '失败：通过'), record + '\n用户验收：未通过']) {
    assert.throws(() => run([accepted,b], {'EA-01': evidence}))
  }
})
test('待验收需审查结论，不能提前解锁下游', () => {
  const pending = accepted.replace('已验收', '待验收')
  assert.throws(() => run([pending,b], {'EA-01':'验证结果：通过 3 项'}), /审查结论/)
  const report = run([pending,b], {'EA-01':record.split('\n').slice(0,2).join('\n')})
  assert.match(report, /待验收.*EA-01/)
  assert.doesNotMatch(report, /可开始.*EA-02/)
  assert.throws(() => run([a,b], {}, cases + '## EA-02\n'), /唯一/)
})
test('看板不允许静默丢掉末项，验收正文不能为空', () => {
  assert.throws(() => run([a]), /看板/)
  assert.throws(() => run([a,b], {}, cases.replace('启动工作台','')), /正文/)
  assert.throws(() => run([a,b], {}, cases.replace('核对证据',' ')), /正文/)
})
test('缩进的矛盾结论、占位值、无版本和无效验收日期均不能放行', () => {
  const invalid = [
    record + '\n   用户验收：未通过',
    record.replace('3 项','-'),
    record.replace('独立审查员复验见 PR 1','待填写'),
    record.replace('PR 1 |','- |'),
    record.replace('项目负责人 |',' |'),
    record.replace('2026-12-13','2026-02-30'),
    record.replace(' | 已确认演示结果',''),
    '验证结果：通过 -\n审查结论：通过 -\n用户验收：通过 -'
  ]
  for (const evidence of invalid) {
    assert.throws(() => run([accepted,b], {'EA-01':evidence}), /EA-01/)
  }
})
