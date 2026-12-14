package io.github.mam15mon.dsh.core.capability.tools

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.mam15mon.dsh.core.capability.CallContext
import io.github.mam15mon.dsh.core.capability.InvalidArgsException
import io.github.mam15mon.dsh.core.capability.Tool
import io.github.mam15mon.dsh.core.capability.ToolResult
import io.github.mam15mon.dsh.core.capability.ToolSet
import io.github.mam15mon.dsh.core.capability.bool
import io.github.mam15mon.dsh.core.capability.int
import io.github.mam15mon.dsh.core.capability.reqStr
import io.github.mam15mon.dsh.core.capability.str
import io.github.mam15mon.dsh.core.model.Risk
import io.github.mam15mon.dsh.core.model.ToolGroup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.TimeSource

/** A headless in-app browser (WebView laid out off-screen) the agent can drive. */
@Singleton
class BrowserTools @Inject constructor(@ApplicationContext private val context: Context) : ToolSet {
    private var web: WebView? = null

    /**
     * One navigation the tool is waiting for. onPageFinished only completes it after a page *started*
     * since the wait began, so a late finish from an earlier page, frame or redirect cannot end it early.
     */
    internal class Nav {
        @Volatile var done = CompletableDeferred<Unit>()
            private set
        @Volatile var started = false
            private set

        fun start() {
            if (done.isCompleted) done = CompletableDeferred()
            started = true
        }

        fun finish(url: String?, currentUrl: String?) {
            if (started && url == currentUrl) done.complete(Unit)
        }
    }
    @Volatile private var nav = Nav()
    private fun newNav(): Nav = Nav().also { nav = it }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun view(): WebView = withContext(Dispatchers.Main) {
        web ?: WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) { nav.start() }
                override fun onPageFinished(view: WebView?, url: String?) { nav.finish(url, view?.url) }
            }
            val m = context.resources.displayMetrics
            measure(View.MeasureSpec.makeMeasureSpec(m.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(m.heightPixels, View.MeasureSpec.EXACTLY))
            layout(0, 0, m.widthPixels, m.heightPixels)
        }.also { web = it }
    }

    private suspend fun js(script: String): String = withContext(Dispatchers.Main) {
        val d = CompletableDeferred<String>()
        view().evaluateJavascript(script) { d.complete(it ?: "null") }
        d.await()
    }.let { raw -> runCatching { (Json.parseToJsonElement(raw) as? JsonPrimitive)?.content }.getOrNull() ?: raw }

    /** True when the page finished loading within the timeout. */
    private suspend fun awaitLoad(n: Nav, timeoutMs: Long = 20_000): Boolean {
        val ok = withTimeoutOrNull(timeoutMs) { n.done.await() } != null
        delay(600)
        return ok
    }

    internal enum class Action(val unchangedMs: Long, val timeoutMs: Long, val graceMs: Long) {
        CLICK(4_000, 4_800, 800), SUBMIT(6_000, 6_700, 800),
        TYPE(700, 1_500, 300), SCROLL(900, 2_000, 700),
    }

    // Scrolling/focusing alone is not a page response. Keep the navigation window open
    // for unchanged clicks/submits, and give lazy content time to arrive after a scroll.
    internal class PageWait(private val before: String, private val action: Action) {
        private var last = ""
        private var since = 0L

        fun settled(n: Nav, sample: String, elapsedMs: Long): Boolean {
            if (sample == "null" || n.started && !n.done.isCompleted) {
                last = ""
                return false
            }
            if (last != sample) {
                last = sample
                since = elapsedMs
                return false
            }
            if (elapsedMs - since < 300) return false
            if (n.done.isCompleted) return true
            val changed = sample.substringAfter('|') != before.substringAfter('|')
            return elapsedMs >= if (changed) action.graceMs else action.unchangedMs
        }
    }

    private suspend fun awaitChange(n: Nav, before: String, action: Action) {
        val wait = PageWait(before, action)
        val start = TimeSource.Monotonic.markNow()
        withTimeoutOrNull(action.timeoutMs) {
            while (!wait.settled(n, js(STATE_JS), start.elapsedNow().inWholeMilliseconds)) delay(100)
        }
    }

    /** Page text plus numbered interactive elements (data-dsh-id). */
    private suspend fun read(maxChars: Int = 8000, viewport: Boolean = false): String =
        js("($READ_JS)($viewport)").take(maxChars)

    override val tools = listOf(
        object : Tool("browser_open", ToolGroup.Browser, Risk.read, false,
            "Open a web page in the agent's browser and return its text and numbered interactive elements.", {
                string("url", "URL", required = true)
            }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                var url = args.reqStr("url")
                if (!url.contains("://")) url = "https://$url"
                val n = newNav()
                withContext(Dispatchers.Main) { view().loadUrl(url) }
                val loaded = awaitLoad(n)
                return ToolResult.text((if (loaded) "" else "(the page was still loading after 20s; content may be partial)\n") + read())
            }
        },
        object : Tool("browser_read", ToolGroup.Browser, Risk.read, false, "Re-read the current page (text + interactive elements).", {
            int("maxChars", "Default 8000")
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext) = ToolResult.text(read((args.int("maxChars") ?: 8000).coerceIn(500, 40000)))
        },
        object : Tool("browser_click", ToolGroup.Browser, Risk.write, false, "Click a numbered element by [id].", {
            int("id", "Element id", required = true)
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                val id = args.int("id") ?: throw InvalidArgsException("id")
                val before = js(STATE_JS)
                val n = newNav()
                val r = js("(()=>{const e=document.querySelector('[data-dsh-id=\"$id\"]');if(!e)return 'missing';e.scrollIntoView({block:'center'});e.click();return 'ok'})()")
                if (r == "missing") throw InvalidArgsException("No element $id; call browser_read")
                awaitChange(n, before, Action.CLICK)
                return ToolResult.text("Clicked $id.\n" + read())
            }
        },
        object : Tool("browser_type", ToolGroup.Browser, Risk.write, false, "Type into an input by [id]; submit=true presses Enter / submits the form.", {
            int("id", "Element id", required = true); string("text", "Text", required = true)
            bool("submit", "Press Enter / submit the form afterwards")
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                val id = args.int("id") ?: throw InvalidArgsException("id")
                val text = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(args.reqStr("text")))
                val submit = args.bool("submit") == true
                val n = newNav()
                val r = js("($TYPE_JS)($id,$text,$submit,()=>$STATE_JS)")
                if (r == "missing") throw InvalidArgsException("No element $id; call browser_read")
                if (r == "not_editable") throw InvalidArgsException("Element $id is not a text field; pick an input/textarea from browser_read")
                if (!r.startsWith("ok:")) return ToolResult.error("failed", "Typing failed in the page: $r")
                awaitChange(n, r.removePrefix("ok:"), if (submit) Action.SUBMIT else Action.TYPE)
                return ToolResult.text("Typed.\n" + read())
            }
        },
        object : Tool("browser_scroll", ToolGroup.Browser, Risk.read, false, "Scroll and return visible text, position and [id]s.", {
            string("direction", "", required = true, enum = listOf("down", "up", "top", "bottom"))
        }) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                val before = js(STATE_JS)
                val n = newNav()
                js(when (args.reqStr("direction")) {
                    "up" -> "window.scrollBy(0,-window.innerHeight*0.8)"; "top" -> "window.scrollTo(0,0)"
                    "bottom" -> "window.scrollTo(0,document.scrollingElement.scrollHeight)"; else -> "window.scrollBy(0,window.innerHeight*0.8)"
                })
                awaitChange(n, before, Action.SCROLL)
                return ToolResult.text(read(viewport = true))
            }
        },
        object : Tool("browser_back", ToolGroup.Browser, Risk.read, false, "Go back in browser history.", {}) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult {
                if (!withContext(Dispatchers.Main) { view().canGoBack() }) return ToolResult.error("no_history", "There is no previous page in the browser history.")
                val n = newNav()
                withContext(Dispatchers.Main) { view().goBack() }
                awaitLoad(n, 10_000)
                return ToolResult.text(read())
            }
        },
        object : Tool("browser_screenshot", ToolGroup.Browser, Risk.read, false, "Screenshot of the visible part of the page.", {}) {
            override suspend fun invoke(args: JsonObject, call: CallContext): ToolResult = withContext(Dispatchers.Main) {
                val v = view()
                val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
                v.draw(Canvas(bmp))
                ToolResult.image(Images.MIME, Base64.encodeToString(Images.encode(bmp).bytes, Base64.NO_WRAP))
            }
        },
    )

    private companion object {
        // Keep the comparison local to the renderer, including same-length text replacements.
        val STATE_JS = """
(()=>{
 if(document.readyState!=='complete'||!document.body)return null;
 const text=document.body.innerText;
 let hash=0;
 for(let i=0;i<text.length;i++)hash=(31*hash+text.charCodeAt(i))|0;
 return scrollX+','+scrollY+'|'+[performance.timeOrigin,location.href,document.title,document.scrollingElement.scrollHeight,hash].join('\n');
})()
""".trimIndent()

        // On submit, snapshot after typing so the edit itself cannot mask a delayed navigation.
        val TYPE_JS = """
(id,text,submit,state)=>{
 const e=document.querySelector('[data-dsh-id="'+id+'"]');
 if(!e)return 'missing';
 let before=submit?null:state();
 e.focus();
 if(e.isContentEditable){document.execCommand('selectAll',false,null);document.execCommand('insertText',false,text);}
 else if(!('value' in e))return 'not_editable';
 else{const s=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e),'value');s&&s.set?s.set.call(e,text):(e.value=text);
 e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));}
 if(submit){
  before=state();
  e.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',keyCode:13,bubbles:true}));
  if(e.form)e.form.requestSubmit?e.form.requestSubmit():e.form.submit();
 }
 return 'ok:'+before;
}
""".trimIndent()

        val READ_JS = """
viewport=>{
const intersects=r=>r.width>0&&r.height>0&&r.bottom>0&&r.top<innerHeight&&r.right>0&&r.left<innerWidth;
function shown(e){
 if(getComputedStyle(e).visibility!=='visible')return false;
 for(;e;e=e.parentElement)if(getComputedStyle(e).opacity==='0')return false;
 return true;
}
function visibleText(root,limit){
 const walker=document.createTreeWalker(root,NodeFilter.SHOW_TEXT),range=document.createRange();
 let out='';
 // A single text node may span the entire article. Bisect only partially visible ranges.
 function append(node,start,end){
  if(out.length>=limit)return;
  range.setStart(node,start);range.setEnd(node,end);
  const r=range.getBoundingClientRect();
  if(!intersects(r)||(start===0&&end===node.length&&!shown(node.parentElement)))return;
  if(end-start>1&&(r.left<0||r.right>innerWidth||((r.top<0||r.bottom>innerHeight)&&range.getClientRects().length>1))){
   const mid=Math.floor((start+end)/2);
   append(node,start,mid);append(node,mid,end);
  }else out+=node.data.slice(start,Math.min(end,start+limit-out.length));
 }
 for(let node;out.length<limit&&(node=walker.nextNode());){
  if(!node.length)continue;
  const start=out.length;
  append(node,0,node.length);
  if(out.length>start)out+='\n';
 }
 return out.trim().replace(/\n{3,}/g,'\n\n');
}
document.querySelectorAll('[data-dsh-id]').forEach(e=>e.removeAttribute('data-dsh-id'));
const sel='a[href],button,input:not([type=hidden]),textarea,select,[role=button],[role=link],[onclick],[contenteditable=true]';
let n=0;
const items=[];document.querySelectorAll(sel).forEach(e=>{const r=e.getBoundingClientRect();if(r.width<2||r.height<2)return;
 const id=n++;e.setAttribute('data-dsh-id',id);
 if(viewport&&(!intersects(r)||!shown(e)))return;
 const t=((viewport?visibleText(e,80):e.innerText)||e.value||e.placeholder||e.getAttribute('aria-label')||e.title||e.alt||'').trim().replace(/\s+/g,' ').slice(0,80);
 items.push('['+id+'] '+e.tagName.toLowerCase()+(e.type?':'+e.type:'')+' "'+t+'"'+(e.href?' → '+e.href.slice(0,120):''));});
const text=!document.body?'':viewport?visibleText(document.body,3000):document.body.innerText.replace(/\n{3,}/g,'\n\n').slice(0,6000);
const header=viewport?'Scroll: '+Math.round(scrollY)+'/'+Math.max(0,document.scrollingElement.scrollHeight-innerHeight)+' px (viewport '+innerHeight+' px)':
 'URL: '+location.href+'\nTitle: '+document.title;
return header+'\n\n'+text+'\n\n--- interactive ---\n'+items.slice(0,viewport?30:150).join('\n');}
""".trimIndent()
    }
}
