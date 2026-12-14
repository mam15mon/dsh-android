import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const source = readFileSync(new URL('../../app/src/main/java/io/github/mam15mon/dsh/core/capability/tools/BrowserTools.kt', import.meta.url), 'utf8')
const rawScript = name => source.split(`val ${name} = """`)[1].split('"""')[0]
const script = name => rawScript(name).replaceAll('$HEIGHT_JS', rawScript('HEIGHT_JS'))

// Exercise the WebView scripts with real layout, Range geometry and event handlers.
function runInChrome(body, code, doctype = '<!doctype html>') {
  const html = `${doctype}<meta charset="utf-8"><style>body{margin:0;font:16px/20px monospace}</style>
    <body>${body}<script>
    const read = ${script('READ_JS')}
    const click = ${script('CLICK_JS')}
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
    Object.defineProperty(document.body, 'innerText', { get() { throw Error('full page scan') } })
    const signature = () => state().split('|')[1]
    const initial = signature()
    scrollTo(0, document.scrollingElement.scrollHeight)
    document.querySelector('input').focus()
    document.querySelector('input').value = 'submitted'
    const moved = signature()
    await new Promise(resolve => setTimeout(resolve, 650))
    document.querySelector('span').firstChild.data = 'arrived'
    await Promise.resolve()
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

test('hidden text updates every 100 ms leave scroll stable while visible and height changes still count', () => {
  const [stable, changed, hidden, taller] = runInChrome(`
    <div style="height:1200px"></div><p>ready</p>
    <span hidden>0</span><div style="display:none"><span>0</span></div>
    <span style="visibility:hidden">0</span><div style="opacity:0"><span>0</span></div>`, `
    scrollTo(0, 1000)
    const initial = state()
    const spans = document.querySelectorAll('span')
    let stable = 0
    for (let i = 1; i <= 20; i++) {
      await new Promise(resolve => setTimeout(resolve, 100))
      for (const span of spans) {
        if (i % 2) span.textContent = String(i)
        else span.firstChild.data = String(i)
      }
      if (i % 2) await Promise.resolve()
      if (state() === initial) stable++
    }
    const p = document.querySelector('p')
    p.textContent = 'saved'
    const updated = state()
    p.style.visibility = 'hidden'
    const hidden = state()
    spans[3].textContent = 'line '.repeat(500)
    return [stable, updated !== initial, hidden !== updated, state() !== hidden]
  `)
  assert.equal(stable, 20)
  assert.equal(changed, true)
  assert.equal(hidden, true)
  assert.equal(taller, true)
})

test('click and submit can show stable Loading at 800 ms before navigation at 1500 ms', () => {
  for (const submit of [false, true]) {
    const result = runInChrome('<form><input><button>Go</button></form><p>Ready</p>', `
      read(true)
      const status = document.querySelector('p')
      document.querySelector('form').onsubmit = e => {
        e.preventDefault()
        status.textContent = 'Loading'
        setTimeout(() => {
          history.pushState(null, '', '#result')
          status.textContent = 'Done'
        }, 1500)
      }
      const before = ${submit} ? type(0, 'changed', true, state).slice(3) : click(1, state)
      const loading = state()
      await new Promise(resolve => setTimeout(resolve, 800))
      const intermediate = [status.textContent, location.hash, before !== loading, loading === state()]
      await new Promise(resolve => setTimeout(resolve, 800))
      return [...intermediate, status.textContent, location.hash, loading !== state()]
    `)
    assert.deepEqual(result, ['Loading', '', true, true, 'Done', '#result', true])
  }
})

test('invalid actions do not start monitoring the document', () => {
  const result = runInChrome('<a href="#next">next</a>', `
    read(true)
    let calls = 0
    const sample = () => ++calls
    return [click(1, sample), type(1, 'text', true, sample), type(0, 'text', false, sample), calls]
  `)
  assert.deepEqual(result, ['missing', 'missing', 'not_editable', 0])
})

test('submit snapshots a contenteditable edit before dispatching Enter', () => {
  const result = runInChrome('<div contenteditable="true">old</div>', `
    read(true)
    const editor = document.querySelector('div')
    let atEnter
    editor.onkeydown = e => { if (e.key === 'Enter') atEnter = state() }
    const old = state()
    const before = type(0, 'changed', true, state).slice(3)
    return [editor.innerText, old !== before, before === atEnter, atEnter === state()]
  `)
  assert.deepEqual(result, ['changed', true, true, true])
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

test('ancestor overflow clips text, labels and controls without renumbering visible actions', () => {
  const [full, visible, clicked] = runInChrome(`
    <div style="overflow:hidden;height:20px"><div style="height:80px">shown</div><button>cropped</button></div>
    <div style="overflow:auto;height:20px"><div style="white-space:pre">first line\nsecond line</div></div>
    <div style="overflow-x:clip;width:100px">
      <a href="#more" style="white-space:nowrap">visible part ------ hidden suffix</a>
      <div style="margin-left:120px"><button>outside</button></div>
    </div>
    <button onclick="this.textContent='clicked'">next</button>`, `
    const full = read(false).split('--- interactive ---')[1]
    const visible = read(true)
    const next = document.querySelector('[data-dsh-id="3"]')
    next.click()
    return [full, visible, next.textContent]
  `)
  assert.match(full, /\[3\] button:submit "next"/)
  assert.match(visible, /shown/)
  assert.match(visible, /first line/)
  assert.match(visible, /\[1\] a "visible/)
  assert.match(visible, /\[3\] button:submit "next"/)
  assert.doesNotMatch(visible, /cropped|second line|hidden suffix|outside|\[0\]|\[2\]/)
  assert.equal(clicked, 'clicked')
})

test('fixed and absolute controls escape overflow only up to their containing blocks', () => {
  const [hits, visible] = runInChrome(`
    <main style="position:relative">
      <div style="height:20px;overflow:hidden">
        <button style="position:fixed;bottom:10px;left:10px"><span>Accept</span></button>
        <button style="position:absolute;top:1100px;left:10px">Details</button>
      </div>
      <div style="position:relative;overflow:hidden;height:20px">
        <button style="position:absolute;top:1150px">clipped absolute</button>
      </div>
      <div style="transform:translateZ(0);overflow:hidden;height:20px">
        <button style="position:fixed;top:1200px">clipped fixed</button>
      </div>
      <div style="height:3000px"></div>
    </main>`, `
    scrollTo(0, 1000)
    const hits = [...document.querySelectorAll('button')].map(button => {
      const r = button.getBoundingClientRect()
      return button.contains(document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2))
    })
    return [hits, read(true)]
  `)
  assert.deepEqual(hits, [true, true, false, false])
  const [text, controls] = visible.split('--- interactive ---')
  assert.match(text, /Accept/)
  assert.match(text, /Details/)
  assert.match(controls, /\[0\] button:submit "Accept"/)
  assert.match(controls, /\[1\] button:submit "Details"/)
  assert.doesNotMatch(visible, /clipped|\[2\]|\[3\]/)
})

test('disabled controls remain readable without actionable ids in either read mode', () => {
  const [full, visible, ids] = runInChrome(`
    <button disabled>disabled action</button>
    <fieldset disabled><input placeholder="locked"></fieldset>
    <span role="button" aria-disabled="true">unavailable</span>
    <div inert><button>inactive</button></div>
    <button>enabled</button>`, `
    const full = read(false).split('--- interactive ---')[1]
    const visible = read(true)
    return [full, visible, [...document.querySelectorAll('[data-dsh-id]')].map(e => e.dataset.dshId)]
  `)
  assert.match(visible, /disabled action/)
  assert.equal(full.trim(), '[4] button:submit "enabled"')
  assert.equal(visible.split('--- interactive ---')[1].trim(), full.trim())
  assert.deepEqual(ids, ['4'])
})

test('quirks mode with a null scrollingElement supports bottom, viewport read and form submission', () => {
  const bottom = source.match(/"bottom" -> "([^"]+)"/)[1].replace('$HEIGHT_JS', script('HEIGHT_JS'))
  const result = runInChrome(`
    <style>html,body{overflow:auto}</style><div style="height:2500px">top text</div>
    <form><input name="q"><button>Search</button></form>`, `
    ${bottom}
    const visible = read(true)
    const form = document.querySelector('form')
    const submitted = []
    form.onsubmit = e => { e.preventDefault(); submitted.push(new FormData(form).get('q')) }
    const reply = type(0, 'query', true, state)
    return [document.compatMode, document.scrollingElement === null, scrollY, visible, reply.startsWith('ok:'), submitted]
  `, '')
  const [mode, noScroller, y, visible, typed, submitted] = result
  assert.equal(mode, 'BackCompat')
  assert.equal(noScroller, true)
  assert.ok(y > 2000)
  assert.ok(visible.startsWith(`Scroll: ${y}/${y} px`))
  assert.match(visible, /\[0\] input:text/)
  assert.doesNotMatch(visible, /top text/)
  assert.equal(typed, true)
  assert.deepEqual(submitted, ['query'])
})
