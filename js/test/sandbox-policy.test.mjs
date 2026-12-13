// Exercise the staged tools through their real schema and session policy resolution.
// Stop at the executor boundary so no shell command or file mutation takes place.
import test from 'node:test'
import assert from 'node:assert/strict'
import { join } from 'node:path'

const dsh = join(process.env.DSH_STAGE_NM, '@deepseek-ai')
const bash = await import(join(dsh, 'dsh-tool-bash/lib/index.js'))
const fs = await import(join(dsh, 'dsh-tool-fs/lib/index.js'))
const full = 'danger-full-access'
const workspace = 'workspace-write'
const retry = { sandbox_permissions: workspace, justification: 'Write the file' }

function harness(mode) {
  const tools = new Map()
  const policy = { mode, workspaceRoot: '/home/test' }
  const approvals = []
  const session = { id: 's' }
  const exec = { agent: { session }, signal: new AbortController().signal }
  const services = {
    sandboxPolicy: { resolve: input => { assert.equal(input.session, session); return policy } },
    approval: { request: async request => { approvals.push(request); return 'rejected' } },
  }
  const dispatched = new Error('reached executor')
  const capture = actual => { assert.equal(actual, policy); throw dispatched }
  const ctx = {
    get: name => services[name],
    tools: { register: tool => tools.set(tool.name, tool) },
    systemPrompt: { section() {}, getSectionOrder() {} },
    workingDirectory: { ensure: () => policy.workspaceRoot },
    shellEnv: { collect: () => ({}) },
    shell: { sandboxMode: full, resolve: spec => capture(spec.sandboxPolicy) },
    fs: { sandboxMode: full, resolve: path => ({ path }), writeText: (...args) => capture(args.at(-1)) },
    waterfall() {},
  }
  bash.apply(ctx, { enableRunInBackground: false })
  fs.apply(ctx, { write: true, readLimit: 1, readMaxLineLength: 1, readMaxBytes: 1, readStreamMinSize: 1 })
  const run = (name, fields) => {
    const args = name === 'bash' ? { command: 'pwd', description: 'Print working directory' } : { file_path: 'a', content: 'x' }
    return tools.get(name).execute(Object.freeze({ ...args, ...fields }), exec)
  }
  return { run, approvals, inherited: error => error === dispatched }
}

for (const name of ['bash', 'write']) {
  test(name + ' inherits the current session policy when omitted', async () => {
    for (const mode of ['read-only', workspace, full]) {
      const h = harness(mode)
      await assert.rejects(h.run(name, {}), h.inherited)
      assert.deepEqual(h.approvals, [])
    }
  })

  test(name + ' ignores a redundant workspace retry only on full-access Android', async t => {
    const platform = Object.getOwnPropertyDescriptor(process, 'platform')
    t.after(() => Object.defineProperty(process, 'platform', platform))
    Object.defineProperty(process, 'platform', { value: 'android' })
    const h = harness(full)
    await assert.rejects(h.run(name, retry), h.inherited)
    await assert.rejects(h.run(name, { sandbox_permissions: workspace }), h.inherited)
    assert.deepEqual(h.approvals, [])
    Object.defineProperty(process, 'platform', { value: 'linux' })
    await assert.rejects(h.run(name, retry), /not strictly wider/)
  })

  test(name + ' still requires paired fields and real approval to widen a restricted session', async t => {
    const platform = Object.getOwnPropertyDescriptor(process, 'platform')
    t.after(() => Object.defineProperty(process, 'platform', platform))
    Object.defineProperty(process, 'platform', { value: 'android' })
    const h = harness('read-only')
    await assert.rejects(h.run(name, { sandbox_permissions: workspace }), /requires a justification/)
    await assert.rejects(h.run(name, retry), /user rejected/)
    assert.deepEqual(h.approvals.map(r => r.toolName), [name])
  })
}
