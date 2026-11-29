// plugin-guard translate.js (#15): `android/reasoning/translate` over dsh's translator service.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { METHOD, apply, chunks, translateReasoning } from '../packages/plugin-guard/translate.js'

class FakeError extends Error { constructor(code) { super(code); this.code = code } }

function fakeTranslator({ max = 4000, down = [], code = 'TRANSLATION_REQUEST_FAILED' } = {}) {
  const calls = []
  return {
    calls,
    maxTextChars: max,
    resolve: r => ({ ...r, sourceLanguage: 'auto' }),
    translate: async spec => {
      calls.push(spec)
      if (down.includes(spec.provider)) throw new FakeError(code)
      return spec.text.toUpperCase()
    },
  }
}

test('chunks: pieces within the limit, at paragraph, then line, then space breaks; they join back', () => {
  const text = 'aaaa bbbb\n\ncccc dddd\neeee ffff gggg'
  for (const max of [2, 5, 9, 12, 40]) {
    const parts = chunks(text, max)
    assert.equal(parts.join(''), text)
    assert.ok(parts.every(p => p.length <= max), `max ${max}: ${JSON.stringify(parts)}`)
  }
  assert.deepEqual(chunks('aaaa bbbb\n\ncccc dddd', 15), ['aaaa bbbb\n\n', 'cccc dddd'])
  assert.deepEqual(chunks('aaaa\nbbbb cccc', 12), ['aaaa\n', 'bbbb cccc'])
  assert.deepEqual(chunks('', 10), [''])
  assert.deepEqual(chunks('ab😀cd', 3), ['ab', '😀c', 'd'])
})

test('translates piece by piece, keeping the whitespace between pieces', async () => {
  const tr = fakeTranslator({ max: 12 })
  const r = await translateReasoning(tr, { text: 'first part\n\nsecond one\n', targetLanguage: 'zh-CN' })
  assert.deepEqual(r, { text: 'FIRST PART\n\nSECOND ONE\n', provider: 'bing' })
  assert.deepEqual(tr.calls.map(c => c.text), ['first part', 'second one'])
  assert.ok(tr.calls.every(c => c.targetLanguage === 'zh-CN' && c.provider === 'bing' && c.sessionId === undefined))
})

test('Google when Bing cannot be reached; an error code when neither can', async () => {
  assert.deepEqual(await translateReasoning(fakeTranslator({ down: ['bing'] }), { text: 'x', targetLanguage: 'ru' }), { text: 'X', provider: 'google' })
  const r = await translateReasoning(fakeTranslator({ down: ['bing', 'google'], code: 'TRANSLATION_TIMEOUT' }), { text: 'x', targetLanguage: 'ru' })
  assert.equal(r.error.code, 'TRANSLATION_TIMEOUT')
})

test('a malformed answer is reported without trying the next provider', async () => {
  const tr = fakeTranslator({ down: ['bing', 'google'], code: 'TRANSLATION_INVALID_RESPONSE' })
  const r = await translateReasoning(tr, { text: 'x', targetLanguage: 'en' })
  assert.equal(r.error.code, 'TRANSLATION_INVALID_RESPONSE')
  assert.deepEqual(tr.calls.map(c => c.provider), ['bing'])
})

test('bad params fail the request; the method is registered under its name only', async () => {
  await assert.rejects(translateReasoning(fakeTranslator(), { text: 'x', targetLanguage: 'en; rm' }), TypeError)
  await assert.rejects(translateReasoning(fakeTranslator(), { targetLanguage: 'en' }), TypeError)
  const resolvers = []
  apply({ translator: fakeTranslator(), on: (event, fn) => { assert.equal(event, 'sdk-extensions/resolve'); resolvers.push(fn) } })
  assert.equal(resolvers[0]('android/other'), undefined)
  assert.deepEqual(await resolvers[0](METHOD)({ text: 'hi', targetLanguage: 'en' }), { text: 'HI', provider: 'bing' })
})
