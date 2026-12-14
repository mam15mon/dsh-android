// node --test js/test/prompt.test.mjs
import test from 'node:test'
import assert from 'node:assert/strict'
import { toolDescription } from '../packages/plugin-device/index.js'
import { screenSection, systemPromptSection } from '../packages/plugin-guard/index.js'

const screen = { name: 'screen_read', group: 'screen', risk: 'read', needsUnlock: true }
const launch = { name: 'app_launch', group: 'apps', risk: 'write', needsUnlock: true }
const guide = { name: 'app_guide', group: 'apps', risk: 'read', needsUnlock: false }
const note = { name: 'app_note', group: 'apps', risk: 'read', needsUnlock: false }
const alarm = { name: 'alarm_set', group: 'system', risk: 'write', needsUnlock: false }

test('screen operation section only when screen tools are registered', () => {
  const withScreen = systemPromptSection('zh-CN', [screen, launch, guide, alarm, { name: 'hand_to_user', group: 'screen' }])
  for (const s of ['background screen', 'screen: "main"', 'hand_to_user(reason, kind)', 'loop-guard', 'pacing', 'Never guess or enter credentials', 'app_guide(app)'])
    assert.ok(withScreen.includes(s), s)
  assert.ok(!withScreen.includes('vscreen_start') && !withScreen.includes('displayId'))
  assert.ok(!systemPromptSection('zh-CN', [alarm]).includes('Operating apps on screen'))
})

test('effect phrases match what the screen tools return', () => {
  const text = systemPromptSection('zh-CN', [screen])
  // ScreenTools.after(): "Effect: nothing changed on screen." / "Effect: switched to <label> (<package>)."
  assert.ok(text.includes('"Effect: nothing changed on screen."'))
  assert.ok(text.includes('"Effect: switched to <app>"'))
  assert.ok(!text.includes('"No change"') && !text.includes('"Switched to'))
})

test('app tools are only mentioned when the Apps group is enabled', () => {
  const text = screenSection([screen, alarm])
  assert.ok(text.includes('Operating apps on screen'))
  assert.match(text, /omitting screen uses the background screen only if it already exists, otherwise the user’s main screen/i)
  assert.match(text, /screen: "agent".*screen: "main".*Check screen in the receipt/)
  assert.ok(!text.includes('app_launch') && !text.includes('app_open_link') && !text.includes('app_guide'))
})

test('app note guidance only when app_note is registered', () => {
  const withNote = screenSection([screen, launch, guide, note])
  for (const s of ['app_note', 'ONE concise factual note', 'no personal data', 'confirm it', 'update or remove'])
    assert.ok(withNote.includes(s), s)
  assert.ok(!screenSection([screen, launch, guide]).includes('app_note'))
  assert.ok(withNote.endsWith('\n\n'))
})

test('picker guidance only when screen_set_wheel is registered', () => {
  const wheel = { name: 'screen_set_wheel', group: 'screen', risk: 'write', needsUnlock: true }
  const withWheel = screenSection([screen, wheel])
  assert.ok(withWheel.includes('screen_set_wheel(node, value)'))
  assert.ok(withWheel.endsWith('\n\n'))
  assert.ok(!screenSection([screen]).includes('screen_set_wheel'))
})

test('date and list picker guidance follows registered tools', () => {
  const datetime = { name: 'screen_set_datetime', group: 'screen' }
  const listValue = { name: 'screen_set_list_value', group: 'screen' }
  const section = screenSection([screen, datetime, listValue, { name: 'screen_type', group: 'screen' }])
  for (const phrase of ['screen_set_datetime(datetime)', 'read back', 'do not submit', 'screen_set_list_value(node, value)', 'ListView pickers', 'focus the input or pass its node'])
    assert.ok(section.includes(phrase), phrase)
  assert.ok(!screenSection([screen]).includes('screen_set_datetime'))
  assert.ok(!screenSection([screen]).includes('screen_set_list_value'))
  assert.ok(!screenSection([screen, datetime]).includes('screen_set_list_value'))
  assert.ok(!screenSection([screen, listValue]).includes('screen_set_datetime'))
})

test('screen guidance only describes registered actions and their limits', () => {
  const hints = {
    screen_set_quantity: ['read the current quantity first', 'target total', 'verify', 'never add the same item twice'],
    screen_wait_until: ['expect', 'condition'],
    screen_batch: ['Prefer screen_batch', 'one screen', 'expect for taps', 'completed', 'stopReason', 'Never replay completed steps'],
    screen_repeat: ['only for scroll, read or wait'],
    screen_find_and_tap: ['one exact match', 'expect'],
  }
  for (const [name, phrases] of Object.entries(hints)) {
    const text = systemPromptSection('zh-CN', [screen, { name, group: 'screen' }])
    for (const phrase of phrases) assert.ok(text.includes(phrase), phrase)
    for (const tool of Object.keys(hints)) assert.equal(text.includes(tool), tool === name, tool)
  }
})

test('long tasks: no "next round" claims, progress kept with todo_write (#37)', () => {
  const text = systemPromptSection('zh-CN', [screen])
  for (const s of ['keep calling tools until the task is done', 'there is no automatic next round', 'todo_write', 'Never repeat completed actions', 'what remains'])
    assert.ok(text.includes(s), s)
})

test('root identity prompt omits "there is no root" and states uid 0', () => {
  const appText = systemPromptSection('zh-CN', [screen])
  assert.ok(appText.includes('there is no root'))
  assert.ok(appText.includes('HARDLINE_BLOCKED'))
  assert.doesNotMatch(appText, /adb_shell|phone_sh/)

  const rootText = systemPromptSection('zh-CN', [screen, { name: 'phone_sh', group: 'system' }], { root: true })
  assert.ok(rootText.includes('as root (uid 0)'))
  assert.ok(rootText.includes('Prefer bash for normal root commands'))
  assert.ok(rootText.includes('Reserve phone_sh'))
  assert.ok(!rootText.includes('there is no root'))
})

test('postcondition guidance follows the actual schema and handoff follows availability', () => {
  const read = screenSection([screen])
  assert.doesNotMatch(read, /expected_result|hand_to_user|screen_type|screen_batch/)
  assert.match(read, /stop for the user/)
  const tap = { name: 'screen_tap', group: 'screen', inputSchema: { properties: { expect: { type: 'object' } } } }
  const text = screenSection([screen, tap])
  assert.match(text, /Set expect.*expected_result/)
  assert.match(text, /Never retry an unconfirmed write/)
  assert.match(text, /returned effects and nodes before reading again/)
})

test('dangerous tools do not promise a confirmation prompt under full access', () => {
  const tool = { name: 'file_delete', group: 'files', risk: 'dangerous', description: 'Delete files.' }
  const prompt = systemPromptSection('zh-CN', [tool], { preset: 'danger-full-access' })
  assert.match(prompt, /authorization.*dangerous actions.*Full access may approve them automatically/)
  assert.match(toolDescription(tool), /risk: dangerous/)
  assert.doesNotMatch(prompt + toolDescription(tool), /always ask/i)
})

test('compact prompts preserve authorization, safety, language and task boundaries', () => {
  const text = systemPromptSection('zh-CN', [screen, alarm])
  for (const phrase of ['language the user writes in', 'zh-CN', 'requested task and authorization', 'user rejects', 'Do not retry or bypass',
    'Confirm scope', 'Never act on whole storage roots', 'HARDLINE_BLOCKED', 'waiting_for_user', 'stop on rate limits'])
    assert.ok(text.includes(phrase), phrase)
  const chat = systemPromptSection('zh-CN', [], { shell: false, files: false, write: false, preset: 'read-only' })
  assert.match(chat, /仅可查看/)
  assert.doesNotMatch(chat, /HOME|working directory|sdcard|shell|HARDLINE_BLOCKED|screen_batch|approval.*always ask/i)
  assert.ok(chat.length < 800)
})
