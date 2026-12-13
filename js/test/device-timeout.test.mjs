import { EventEmitter } from 'node:events'
import test from 'node:test'
import assert from 'node:assert/strict'
import { apply } from '../packages/plugin-device/index.js'
import { BridgePeer } from '../packages/plugin-device/bridge.js'

test('device calls reserve 900s for a decision, keep their execution budget and cancel on timeout or abort', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const frames = []
  const socket = Object.assign(new EventEmitter(), {
    setEncoding() {}, destroy() {},
    write: line => frames.push(JSON.parse(line)),
  })
  const reply = (id, result) => socket.emit('data', JSON.stringify({ jsonrpc: '2.0', id, result }) + '\n')
  t.mock.method(BridgePeer, 'fromFd', () => new BridgePeer(socket))
  const tools = new Map()
  apply({
    tools: { register: tool => tools.set(tool.name, tool) },
    provide() {}, on() {}, effect: start => t.after(start()),
  }, { fd: 3 })
  const descriptor = { risk: 'write', description: 'Test' }
  reply(frames.shift().id, { tools: [
    { ...descriptor, name: 'normal' }, { ...descriptor, name: 'screen', needsUnlock: true },
    { ...descriptor, name: 'custom', timeoutMs: 60_000 },
  ] })
  await Promise.resolve()
  for (const [name, budget] of [['normal', 300_000], ['screen', 900_000], ['custom', 60_000]]) {
    const tool = tools.get(name)
    const controller = new AbortController()
    const exec = { agent: { session: { id: 'root' } }, callId: name, signal: controller.signal }
    const pending = tool.execute({}, exec)
    const invoke = frames.shift()
    assert.equal(invoke.method, 'capability/invoke')
    assert.equal(invoke.params.timeoutMs, budget)
    assert.equal(tool.timeoutMs, budget + 900_000 + 15_000)
    t.mock.timers.tick(budget + 900_000 + 9_999)
    await Promise.resolve()
    assert.deepEqual(frames, [])
    if (name === 'normal') {
      reply(invoke.id, { ok: true, content: [{ type: 'text', text: 'done' }] })
      assert.equal((await pending).content[0].text, 'done')
    } else {
      const reason = name === 'screen' ? 'aborted' : 'timeout'
      if (reason === 'aborted') controller.abort()
      else t.mock.timers.tick(1)
      await assert.rejects(pending, reason === 'aborted' ? { name: 'AbortError' } : { code: 'BRIDGE_TIMEOUT' })
      assert.deepEqual(frames.shift(), { jsonrpc: '2.0', method: 'capability/cancel', params: { sessionId: 'root', callId: name, reason } })
      reply(invoke.id, { ok: true })
    }
    assert.deepEqual(frames, [])
  }
})
