import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'

const states = ['待办', '开发中', '待审查', '待验收', '已验收', '阻塞']
const evidenceFields = new Map([
  ['待审查', ['验证结果']],
  ['待验收', ['验证结果', '审查结论']],
  ['已验收', ['验证结果', '审查结论', '用户验收']]
])
const header = '| 编号 | 交付结果 | 依赖 | 状态 | 负责人 | 下一步或阻塞原因 |'
const present = value => value && value !== '-'

export function summarize(board, cases, readRecord) {
  const tasks = new Map()
  const lines = board.trim().split(/\r?\n/).map(line => line.trim())
  const start = lines.indexOf(header)
  if (start < 0 || !/^\|(?:\s*-{3,}\s*\|){6}$/.test(lines[start+1])) throw Error('看板表头无效')
  for (const line of lines.slice(start+2)) {
    if (!line) continue
    const [id, title, deps, state, owner, next, ...extra] = line.slice(1,-1).split('|').map(s => s.trim())
    if (!line.startsWith('|') || !line.endsWith('|') || extra.length || !/^EA-\d{2,}$/.test(id)
        || !present(title) || !deps || !owner || !states.includes(state) || !next) throw Error('看板行无效 ' + line)
    if (tasks.has(id)) throw Error('编号重复 ' + id)
    if (state !== '待办' && !present(owner)) throw Error(id + ' 缺负责人')
    if (state !== '已验收' && !present(next)) throw Error(id + ' 缺下一步或阻塞原因')
    const matches = cases.split(/\r?\n/).filter(line => line.trim() === '## ' + id)
    if (matches.length !== 1) throw Error(id + ' 需唯一的验收标题')
    const dependencies = deps === '-' ? [] : deps.split(',').map(d => d.trim())
    tasks.set(id, { id, title, dependencies, state, owner, next })
  }
  if (!tasks.size) throw Error('看板为空')

  const visiting = new Set(), visited = new Set()
  function visit(id) {
    if (visiting.has(id)) throw Error('依赖循环 ' + id)
    if (visited.has(id)) return
    const task = tasks.get(id)
    if (!task) throw Error('未知依赖 ' + id)
    visiting.add(id)
    task.dependencies.forEach(visit)
    visiting.delete(id)
    visited.add(id)
  }
  for (const id of tasks.keys()) visit(id)

  const report = []
  let done = 0
  for (const {id, title, dependencies, state, owner, next} of tasks.values()) {
    const ready = dependencies.every(d => tasks.get(d).state === '已验收')
    if (state === '待办') {
      if (ready) report.push('可开始  ' + id + ' ' + title + ' · ' + next)
      continue
    }
    if (state !== '阻塞' && !ready) throw Error(id + ' 依赖未验收')
    const fields = evidenceFields.get(state)
    if (fields) {
      const record = readRecord(id) || ''
      for (const field of fields) {
        const entries = record.split(/\r?\n/).filter(line => line.startsWith(field + '：'))
        if (entries.length !== 1 || !new RegExp('^' + field + '：通过[ \\t]+\\S').test(entries[0])) {
          throw Error(id + ' 需在 docs/records/' + id + '.md 记录唯一的 ' + field + '：通过 依据')
        }
      }
    }
    if (state === '已验收') done++
    else report.push(state + '  ' + id + ' ' + title + ' · ' + owner + ' · ' + next)
  }
  return ['已验收 ' + done + '/' + tasks.size, ...report].join('\n')
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const read = file => readFileSync(new URL('../docs/' + file, import.meta.url), 'utf8')
  try {
    console.log(summarize(read('PROGRESS.md'), read('ACCEPTANCE.md'), id => read('records/' + id + '.md')))
  } catch (error) {
    console.error('看板检查失败 · ' + error.message)
    process.exitCode = 1
  }
}
