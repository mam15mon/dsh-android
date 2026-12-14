import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const source = readFileSync(new URL('../../app/src/main/java/io/github/mam15mon/dsh/core/capability/tools/BrowserTools.kt', import.meta.url), 'utf8')
const script = name => source.split(`val ${name} = """`)[1].split('"""')[0]

// Exercise the WebView scripts with real layout, Range geometry and event handlers.
function runInChrome(body, code) {
  const html = `<!doctype html><meta charset="utf-8"><style>body{margin:0;font:16px/20px monospace}</style>
    <body>${body}<script>
    const read = ${script('READ_JS')}
    const type = ${script('TYPE_JS')}
    const state = () => ${script('STATE_JS')}
    window.onload = async () => {
      const result = await (async () => { ${code} })()
      document.body.textContent = encodeURIComponent(JSON.stringify(result))
    }
    </script>`
  const page = execFileSync('google-chrome', [
    '--headless', '--disable-gpu', '--window-size=600,500', '--virtual-time-budget=3000',
    '--dump-dom', 'data:text/html;charset=utf-8,' + encodeURIComponent(html),
  ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 15000 })
  return JSON.parse(decodeURIComponent(page.match(/<body[^>]*>([^<]+)<\/body>/)[1]))
}

test('one long text node yields only the current lines and explicit read still starts at the top', () => {
  const { middle, bottom, full } = runInChrome('<article style="white-space:pre-wrap"></article>', `
    const article = document.querySelector('article')
    article.textContent = Array.from({length: 2000}, (_, i) => '正文行' + (10000+i)).join('\\n')
    scrollTo(0, 20000)
    const middle = read(true)
    scrollTo(0, document.scrollingElement.scrollHeight)
    return { middle, bottom: read(true), full: read(false).split('Title: ').pop() }
  `)
  assert.match(middle, /^Scroll: 20000\//)
  assert.match(middle, /正文行11000/)
  assert.doesNotMatch(middle, /正文行10000|正文行10999|正文行11030|正文行11999/)
  assert.match(bottom, /正文行11999/)
  assert.doesNotMatch(bottom, /正文行10000|正文行11000/)
  assert.match(full, /正文行10000/)
})

test('visible controls past the full-page list limit keep actionable ids even in an otherwise empty viewport', () => {
  const { empty, visible, clicked, value } = runInChrome(`
    <div>${'<button>above</button>'.repeat(160)}</div><div style="height:3000px"></div>
    <button onclick="this.textContent='clicked'">next</button><input placeholder="query">
    <button style="visibility:hidden">secret</button><div style="opacity:0"><button>transparent</button></div>`, `
    read(false)
    scrollTo(0, 1000)
    const empty = read(true)
    scrollTo(0, document.scrollingElement.scrollHeight)
    const visible = read(true)
    const byId = id => document.querySelector('[data-dsh-id="' + id + '"]')
    byId(160).click()
    type(161, 'typed', false, state)
    return { empty, visible, clicked: byId(160).textContent, value: byId(161).value }
  `)
  assert.doesNotMatch(empty, /above|next|query|secret|\[\d+\]/)
  assert.match(visible, /\[160\] button:submit "next"/)
  assert.match(visible, /\[161\] input:text "query"/)
  assert.doesNotMatch(visible, /above|secret|transparent/)
  assert.equal(clicked, 'clicked')
  assert.equal(value, 'typed')
})

test('scroll and focus alone preserve the content signature, late same-length text and height changes invalidate it', () => {
  const [initial, moved, lazy, taller, visible] = runInChrome(`
    <div style="height:3000px"></div><input><span>pending</span>`, `
    const signature = () => state().split('|')[1]
    const initial = signature()
    scrollTo(0, document.scrollingElement.scrollHeight)
    document.querySelector('input').focus()
    document.querySelector('input').value = 'submitted'
    const moved = signature()
    await new Promise(resolve => setTimeout(resolve, 650))
    document.querySelector('span').textContent = 'arrived'
    const lazy = signature()
    document.body.style.paddingBottom = '40px'
    return [initial, moved, lazy, signature(), read(true)]
  `)
  assert.equal(initial, moved)
  assert.notEqual(moved, lazy)
  assert.notEqual(lazy, taller)
  assert.match(visible, /arrived/)
  assert.doesNotMatch(visible, /pending/)
})

test('submit measures after the edit and before delayed navigation', () => {
  const result = runInChrome('<div contenteditable="true">old</div>', `
    read(true)
    const editor = document.querySelector('div')
    editor.addEventListener('keydown', e => {
      if (e.key === 'Enter') setTimeout(() => { history.pushState(null, '', '#result') }, 1500)
    })
    const old = state()
    const before = type(0, 'changed', true, state).slice(3)
    const edited = state()
    await new Promise(resolve => setTimeout(resolve, 1600))
    return [editor.innerText, old !== before, before === edited, before !== state(), location.hash]
  `)
  assert.deepEqual(result, ['changed', true, true, true, '#result'])
})

test('a soft-wrapped link spanning many screens cannot leak its opening text through the label', () => {
  const visible = runInChrome('<a href="https://example.test/" style="display:block;width:300px"></a>', `
    const link = document.querySelector('a')
    link.textContent = 'article-start ' + 'paragraph '.repeat(3000) + 'article-end'
    scrollTo(0, document.scrollingElement.scrollHeight)
    return read(true)
  `)
  assert.match(visible, /article-end/)
  assert.match(visible, /\[0\] a "/)
  assert.doesNotMatch(visible, /article-start/)
})
