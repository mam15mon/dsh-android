// DSH_STAGE_NM=<WORK_DIR>/stage/node_modules node --test js/test/deepseek-badge.test.mjs
import test from 'node:test'
import assert from 'node:assert/strict'
import { join } from 'node:path'

test('DeepSeek model listing validates badges without Intl.Segmenter', async t => {
  t.mock.method(Intl, 'Segmenter', function () { assert.fail('native segmentation is unavailable') })
  const dsh = join(process.env.DSH_STAGE_NM, '@deepseek-ai')
  const { parseModelListing } = await import(join(dsh, 'dsh-llm-deepseek/lib/index.js'))
  const { APP_IDENTITY } = await import(join(dsh, 'dsh-llm/lib/index.js'))
  function badge(text) {
    const client_metadata = { [APP_IDENTITY.product]: { badge: { text } } }
    return parseModelListing({ data: [{ id: 'deepseek-flash', client_metadata }] }).entries[0].badge
  }

  for (const unit of ['A', '新', 'e\u0301', '👨‍👩‍👧‍👦', '🇨🇳']) {
    const limit = unit.repeat(12)
    assert.equal(badge(' ' + limit + ' ').badge.text, limit)
    assert.equal(badge(limit + unit).kind, 'invalid')
  }
  assert.deepEqual(badge({ en: ' New ', 'zh-cn': ' 新 ' }).badge.text, { en: 'New', 'zh-cn': '新' })
  for (const text of [
    '', '   ', '\u200b', 'New\n', 'a\u0000b', 'a\u2028b', 'a\u2029b', 'a\u202eb',
    { zh: '新' }, { en: 'New', ZH: '新' }, { en: 'New', zh: '新'.repeat(13) },
  ]) {
    assert.equal(badge(text).kind, 'invalid', JSON.stringify(text))
  }
})
