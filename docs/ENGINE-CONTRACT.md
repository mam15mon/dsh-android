# Engine ↔ App contract

The Android app (Kotlin) and the embedded dsh engine (Node 24 in process `:engine`) talk over exactly two channels. This file is the single source of truth for both sides.

## 1. Launch

`NodeRuntime.nativeStart(argv, stdinFd, stdoutFd, stderrFd)` (JNI, `libdshengine.so`) runs:

```
node --expose-internals <NODE_OPTIONS flags> --require <ENGINE_DIR>/node_modules/@dsh-android/bundle-android/android-env.cjs \
     <ENGINE_DIR>/node_modules/@dsh-android/bundle-android/main.mjs
```

`main.mjs` is dsh's own CLI (`@deepseek-ai/dsh/lib/bin.js --profile android`) plus the plugin bookkeeping of
[`PLUGINS-CONTRACT.md`](PLUGINS-CONTRACT.md) §1 (crash attribution, safe mode, the app layer as a `--patch` overlay,
the bundled pnpm as dsh's package manager). Arguments after it reach the booted app like bin.js's inner arguments.

`--expose-internals` replaces the `node-addon-require-builtin` native addon (js patch 02); Node rejects it in
`NODE_OPTIONS`, so it is argv-only (`EngineRuntimeEnv.nodeArgv`). stderr goes to `<filesDir>/logs/engine.log`
(previous runs rotated to `engine.log.1..3`).

**AT_SECURE.** Zygote-forked app processes run with `AT_SECURE=1`, so Node's `SafeGetenv` ignores
`NODE_OPTIONS`, `NODE_COMPILE_CACHE`, `NODE_EXTRA_CA_CERTS` and the `TMPDIR` lookup behind `os.tmpdir()` (which
then falls back to the nonexistent `/tmp`), although `process.env` still shows them. The app therefore also
passes the `NODE_OPTIONS` flags in argv, and the `android-env.cjs` preload restores `os.tmpdir()`, the compile
cache and the extra CA certificates from `process.env` (it logs `android-env: … restored …` when it acts).

Environment (set with `Os.setenv` before start):

| Var | Value |
|---|---|
| `DSH_HOME` | `<filesDir>/dsh-home` |
| `HOME` | `<filesDir>/home` (also the default workspace / cwd) |
| `TMPDIR` | `<cacheDir>/tmp` |
| `SHELL` | `/system/bin/sh` |
| `PATH` | `<filesDir>/bin:/system/bin:/system/xbin` (`files/bin/rg` → `<nativeLibraryDir>/librg.so`, `files/bin/node` → `<nativeLibraryDir>/libdshnode.so`) |
| `DSH_NODE_BIN` | `<nativeLibraryDir>/libdshnode.so`, the node launcher for engine children (pnpm, npm stdio MCP servers). Optional: the engine falls back to `$DSH_NATIVE_DIR/libdshnode.so` and exports the value it uses |
| `DSH_PLUGIN_REGISTRY`, `DSH_PLUGIN_FALLBACK_REGISTRIES`, `DSH_ANDROID_SAFE_MODE`, `DSH_MCP_*` | plugin download source, safe-mode start, MCP header secrets: [`PLUGINS-CONTRACT.md`](PLUGINS-CONTRACT.md) §1 |
| `DSH_NATIVE_DIR` | `<nativeLibraryDir>` (native addons ship there as `libdsh_pty.so`, `libdsh_flock.so`) |
| `DSH_BRIDGE_FD` | fd number of the capability socket (see §3) |
| `DEEPSEEK_API_KEY` | decrypted key (never logged); **absent** when the user has no API key (account login, or nothing yet) |
| `DSH_ANDROID_KEY_<ID>` | one per enabled third-party provider with a stored key (`<ID>` = route id upper-cased, non-alphanumerics → `_`); decrypted from Keystore-encrypted storage, never logged, never written to disk in plaintext. Named by the provider's `apiKeyEnv` in the patch layer (§1.1) |
| `DSH_ANDROID_HDR_<ID>_<HEADER>` | one per secret extra request header of an enabled provider (same mangling over `<route id>_<header name>`); stored and passed like the key. Named by the provider's `headerEnv` (§1.1) |
| `DSH_ANDROID_PACKAGE` | the app's package name (the sign-in completion page's `intent:` link) |
| `DSH_ANDROID_LOCALE` | e.g. `zh-CN` (system prompt language hint) |
| `TZ`, `DSH_ANDROID_TZ` | the device's IANA zone (`TimeZone.getDefault().id`, e.g. `Asia/Shanghai`). Node's ICU finds no zone on Android otherwise (UTC). `android-env.cjs` assigns `process.env.TZ` from `DSH_ANDROID_TZ` when the resolved zone differs, which resets ICU; drives the time context (patch 11), budget day rollover and log times. A zone change needs an engine restart. |
| `NODE_EXTRA_CA_CERTS` | `<filesDir>/certs/android-ca.pem`: `AndroidCAStore` (system minus user-disabled, plus user-installed CAs), re-exported when its digest changes |
| `NODE_COMPILE_CACHE` | `<cacheDir>/node-compile-cache` (V8 code cache) |
| `NODE_OPTIONS` | `--max-old-space-size=768`; composed only in `EngineRuntimeEnv` (app options + runtime options, de-duplicated) |
| `DSH_TELEMETRY_DISABLED` | `1` |
| `HTTP_PROXY`, `HTTPS_PROXY`, `NO_PROXY` (+ lowercase), `NODE_USE_ENV_PROXY=1` | only when Android has a proxy for the default network (`ConnectivityManager.getDefaultProxy()`, else the `http(s).proxyHost` properties): `http://host:port`; `NO_PROXY` = Android's exclusion list verbatim + loopback. dsh's launcher (`dsh-http-proxy`) installs fetch's global dispatcher from these; Android globs such as `192.168.*` need patch 15. argv also gets `--use-env-proxy` (`NODE_USE_ENV_PROXY` itself is ignored under AT_SECURE). PAC proxies are not applied (logged). Read at engine start; a proxy change applies on the next start. Mirrors what `HttpURLConnection` (获取模型列表) uses, so the connection test and chat take the same route. |

`ENGINE_DIR` = `<filesDir>/engine/<first 16 hex chars of engine.sha256>/`, unpacked from the APK asset `engine.zip` (flat tree, **no symlinks**) when its `.installed` marker is missing; other version directories are deleted. The hash only keys the directory; it is not re-verified on the device (the APK signature covers the asset).

### 1.1 App settings layer (third-party providers)

Before every engine start the app writes `$DSH_HOME/android/app-layer.patch.yml` (atomically, only when the
text changed; `core/provider/Providers.kt` `renderProfilePatch`). The engine entry passes it to dsh as a `--patch`
overlay, the highest layer (after every bundle, the profile's `cordis.patch.yml` and `$DSH_HOME/cordis.patch.yml`).
The profile's own `cordis.patch.yml` belongs to dsh (plugin manager, config editor; PLUGINS-CONTRACT §1.2), so each
entry replaces that row's whole `config`. The app is the file's only writer (no Web settings surface runs on the
phone) and fully regenerates it; it holds no secret. Values are JSON (valid YAML). Contents:

```yaml
# Generated by DSH-Android …
- id: llm-service-lite          # mounted dormant by bundle-android (@snnh/dsh-llm-service-lite, vendored)
  config: {"providers":{"<route id>":{"displayName":"Kimi","interfaceType":"openai-chat-completions",
           "baseURL":"https://api.moonshot.cn/v1","apiKeyEnv":"DSH_ANDROID_KEY_KIMI","includeUsage":true,
           "models":[{"id":"kimi-k3","contextWindow":131072,"maxTokens":16384,"defaults":{"maxTokens":16384}}]}}}
- id: compaction-basic          # per third-party model: headroomTokens 16384 (compacts at ~75 % of 128K, not 37 %)
  config: {"modelPolicies":[{"provider":"<route id>","model":"kimi-k3","headroomTokens":16384}]}
- id: tool-web                  # only when web search is unavailable (below)
  config: {"search":false,"fetch":true,"searchTimeoutMs":60000}
- id: agent-default-model       # dsh-base's default model: the 默认模型 route (#53), for plugins' own sessions
  config: {"provider":"deepseek-account","model":"deepseek-flash","reasoningEffort":"low"}
```

`agent-default-model` is the default model's route, the same as `initialize`'s (below; the level only when the stored
catalog lists it). Plugins that create sessions themselves (heartbeat, chat bots) read it through dsh's
`agentDefaultModel` service, so they run on the default, never on a model the user picked for one conversation.
(Without any row the file is just `[]`, when no provider is enabled and web search is available.) Only enabled providers with ≥ 1 model are
written; `apiKeyEnv` only when a key is stored (an open endpoint gets no credential). Each model gets its effective
`contextWindow` and output cap `maxTokens` (also `defaults.maxTokens`, sent as `max_tokens`; some vendors default to
1–4K and truncate tool calls): per-model override › provider-level override (设置 → 模型服务 「上下文窗口」「最大输出」) ›
the value `/models` reported (`context_length`, `context_window`, `max_model_len`, `max_context_length`,
`top_provider.*`, `max_completion_tokens`, …) › 131072 / 16384. Window clamped to 4096–10M; the output cap to half the
window when set by hand, a quarter otherwise; `headroomTokens` is min(16384, window/8). The composer's context ring
uses the same window and names its source.

Reasoning control (#46): without a user declaration a model's `capabilities` carry only `modalities`, and the adapter's
family table (matched on the model id) decides its levels and default level. 设置 → 模型服务 → 模型设置 「推理控制」
declares it for ids the table does not know or misreads, written into `capabilities` (js patch 22 makes a declaration
replace the family's levels and default; a `thinkingStyle` is what marks it declared, since the schema turns an absent
list into `[]`):

| 推理控制 | `capabilities` | Levels (wire) |
|---|---|---|
| 自动 | (nothing) | the family's |
| 无 | `effort: [], thinking: [], thinkingStyle: "effort_only"` | none; nothing is sent, not even a family default |
| 推理档位 | `effort: [<ticked>], thinking: [], thinkingStyle: "effort_only"` | the ticked levels (`reasoning_effort`) |
| 思考开关 | `effort: [], thinking: ["enabled","disabled"], thinkingStyle: "enable_thinking" \| "thinking"` | enabled / disabled (`enable_thinking: bool` or `thinking: {type}`) |

The composer offers exactly the levels the engine reports (`android/models/reasoning`, §2) plus 默认.
Route ids are the preset id (`kimi`, then `kimi-2`, …), never `deepseek-*`.

Protocol (#59): `interfaceType` is the provider's `api`, `openai-chat-completions` (default) or `openai-responses`
(OpenAI Responses API, `POST {baseURL}/responses`; offered for the OpenAI, Ollama, LM Studio and custom presets).
`includeUsage: true` is written for Chat Completions only (Responses reports usage itself and the adapter refuses the
flag there). On Responses the adapter sends a level as `reasoning: {effort, summary: "auto"}`; it has no thinking switch,
so the editor offers 自动 / 无 / 推理档位 only.
Responses routes also set `extraBody: {"store":false}` and each model's
`capabilities.responsesEncryptedReplay: true`. Patch 29 retains encrypted-only reasoning items and
each assistant message's id and `phase` when replaying history after a tool result or into the next turn.
Commentary and final-answer items stay separate. Replay metadata is used only on the same provider/model.
Function definitions explicitly use `strict: false`, matching the app's existing optional tool arguments;
the connection probe uses the same non-strict, non-storing request settings. Protocol selection remains
explicit or uses the editor's automatic detection; a hostname does not override a saved protocol choice.

Provider headers (js patch 18; 设置 → 模型服务 → 高级设置, the OpenCode Go preset): `"headers":{name:value}` for
plain extra headers, `"headerEnv":{name:"DSH_ANDROID_HDR_…"}` for secret ones (a name containing key / token /
secret / auth…, or a value starting `sk-` / `Bearer`; the value lives in SecretStore and reaches the engine only as
env), `"sessionHeader":"x-opencode-session"` when the provider wants a per-conversation id (the engine sends the
first 32 hex of sha256(tag, route, session id): stable for the conversation, new per conversation, a fresh random id
for requests outside a session), and `"userAgent":"DSH-Android/<version>"` on every route (engine User-Agent
`DSH-Android/<version> deepseek-harness/<v> (+url)`). Keys are omitted when empty. 获取模型列表 and 测试 send the same
extra headers, the same User-Agent and a fresh session id.

Output cap field (patch 28): the adapter asks for `max_tokens`. OpenAI's reasoning models, and gateways in front of them
(a relay cannot be told from its address), refuse it with 400 "Unsupported parameter: 'max_tokens' … Use
'max_completion_tokens' instead". A 400 that names the field is asked once more with the other spelling and the endpoint
remembers it for the process (the reverse refusal flips it back); everything else about the request is unchanged. The
app's 测试 does the same on its own probe (`probeCapped`, ModelVerify.kt), and 自动识别 in the editor (`detectApi`) asks a
model once on Chat Completions and, only when that is not served, on Responses.

The provider editor's **测试勾选模型** snapshots exactly the checked model ids in display order and
tests every one. Listing is a separate action: testing does not refresh the list, rank candidates,
substitute the default/preset model, skip ids based on a name heuristic, or stop after a success.
Only an actual successful tool-call response marks that id verified. A provider-wide error stops
later requests and lists the remaining ids as untested. Results name every attempted/skipped id;
partial success is not shown as an all-passed result, and testing never changes the checked set.

Errors: a third-party turn that fails because the account may not use the model (403 `Model.AccessDenied`, 您无权访问,
未开通 / Ark `ModelNotOpen`, SiliconFlow 30011, an OpenAI project without access) ends with code `MODEL_NOT_AVAILABLE`
and message `llm-service-lite: model "<id>" is not available to this account: <server text>` (not retried; the app
says the model is not enabled for the account instead of blaming the key).

Web search (`web_search`, DeepSeek search) needs a DeepSeek credential: `DEEPSEEK_API_KEY`, or the account login while
the session runs on `deepseek-account`. The app therefore turns the tool off when a third-party model is selected and
no API key is stored; `web_fetch` stays.

The patch layer and the `DSH_ANDROID_KEY_*` environment are read once per process: when either changes (the app
compares a fingerprint of the rendered patch + keys) the engine restarts the next time it is idle, like a route change.

## 2. SDK channel (stdin/stdout)

Unmodified dsh SDK JSON-RPC 2.0, newline-delimited (`packages/sdk/protocol`). The app is the client and handles
notifications strictly in wire order. dsh notifies `session.event`s before they are durable: after an `:engine` crash
the resumed session re-issues seqs the dead process had already sent, so the app logs each engine generation's events at
an offset past its log (`LogSeqs`), never treating a seq as a cross-generation identity.

- `initialize { cwd: HOME, provider, model, reasoningEffort, approvalRequests: true, capabilities: { userQuestions: true } }` —
  `provider` is `deepseek-official` when an API key is set, else `deepseek-account` when a DeepSeek account is signed in
  (dsh's `initializeDefaultModel` precedence: the account route only without a key), else `deepseek-official` (the engine
  still starts so the user can sign in; the app refuses prompts with "当前模型暂不可用，请登录后再试"). With a third-party model selected
  (设置 → 模型服务), `provider` is that provider's route id (§1.1), `model` its model id, and `reasoningEffort` the level
  the user picked for that model in the composer (saved per route + model), sent only while the engine's last
  `android/models/reasoning` answer lists it for the model; 默认, or a saved level the model no longer offers, omits it
  (the adapter then applies the family's default level, or nothing). dsh refuses any other level
  (`UNSUPPORTED_REASONING_EFFORT`), which would fail the route. If that route fails `initialize`, the engine is initialized on the DeepSeek route instead (so sign-in still
  works) and prompts fail with the route's error until the configuration changes. The app reads
  `account/state`, then `android/models/reasoning` (below), before `initialize`. A route change (provider, model or effort) re-sends `initialize` while no SDK
  session is open in the process (patch-free: the server just replaces its route), otherwise restarts the idle engine.
  This route is the **default** (设置 → 模型服务 → 新会话的默认模型): each conversation then runs on its own model,
  sent with `android/session/model` (below).
- `android/models/reasoning { models: [{ provider, model }] }` → `{ models: [{ provider, model, efforts: [{ id, name }],
  defaultEffort? } | { provider, model, error }] }` (plugin-guard, through patch 10; #46): each third-party model's
  reasoning selector as dsh's llm runtime resolves it (`resolveModelInfo` → the adapter's family table or the profile's
  declaration, §1.1): the levels `initialize` accepts, the adapter's labels, the level applied when none is sent.
  `efforts: []` = no reasoning control. Works before `initialize`. The app sends it after every engine start for all
  enabled third-party models and stores the answer; the composer's 推理强度 section lists exactly these levels plus
  默认 (none when `efforts` is empty or the engine has not answered yet).
- `android/models/list` → `{ providers: [{ id, name?, models: [{ id, name?, description?, inputModalities? }] }] }` (plugin-guard,
  `engine-models.js`; #97): every provider route registered in dsh's `llm` service, in registration order, with what
  its adapter lists now (`llm.listModels`, asked in parallel, 20 s per route; a route that cannot list answers
  `models: []`). Includes the DeepSeek routes and the app's own providers; the app shows only the others (routes a
  plugin registered with `registerAdapter` / `registerModelDiscovery`) as read-only sections after its own providers.
  Asked after every engine start (not awaited) and whenever the model menu opens; the last answer is stored
  (`Settings.engineCatalog`). For a route with no app provider entry the directory decides availability: listed =
  available, route listed without the model = gone (the conversation falls back), no answer / `models: []` = unknown,
  kept. Such a model is routed by `android/session/model` with no effort; it gets images unless its `inputModalities` omit `image`.
- `session/prompt`, `session/resume`, `shutdown`. There is no per-session cancel: stopping a run stops the engine.
  `session/prompt` creates a session the process does not have open; one stored by an earlier engine process must be
  `session/resume`d first (the app does that once per generation for a conversation with logged engine events),
  else dsh refuses with `session "<id>" already exists`. The app answers that refusal (a session whose events never
  reached it) with `session/resume` and the prompt again (#57, js/test/session-open-engine.test.mjs). A deleted
  conversation's id is never sent again: the engine keeps its log.
  `session/prompt` also accepts an optional `clientTimeZone` (IANA); the app does not send it, so the engine uses its
  process `TZ` (patch 11). Each request carries a
  `dsh-time-context` reading (date, time, zone, elapsed time) so relative requests ("tomorrow 7:00") resolve.
  `session/prompt` takes an optional `mode: 'followup' | 'steer'` (patch 21; default `followup`, dsh's own: a new turn
  after the running one). **插话发送 / 立即发送 send `mode: 'steer'` while the session runs**: dsh's `Agent.steer` puts
  the message into the running turn, claimed at its next step boundary (after the current tool calls finish, before
  the next model request), where it is logged as the turn's next `user/message` (`data.id` = the returned
  `messageId`). The result is `{ messageId, delivery: 'step' | 'turn' }`: `turn` when the session was idle (a new
  turn, as `followup`). A steer that arrives as the turn is ending runs as the next turn, with no idle gap; one left
  unclaimed by a failed turn runs right after it as a turn of its own. The app
  shows the message at once as pending and replaces it with the logged `user/message`; if the request fails it
  moves to the app-side queue (sent after the turn). `session/resume` drops input the dead process never claimed;
  the app hands undelivered steers back to the composer (stop, failure) or queues them (engine-loss continuation).
- `android/session/permission { sessionId, preset: 'read-only' | 'workspace-write' | 'danger-full-access' | null }` → `{}`
  (plugin-guard, through patch 10). **The app sends it before each `session/prompt` and whenever the user changes the
  conversation's permission mode** (`PermissionPreset.id`; `null` forgets it). With it the engine refuses actions that
  need approval up front in 仅可查看 and tells the model the mode is why (instead of "the user rejected tool …"), and
  auto-allows `write`/`edit` inside `HOME`/`TMPDIR` in the other modes. Until the app sends it the engine treats the
  mode as unknown: those writes still ask, and a refusal says "declined, or the mode is 仅可查看".
- `android/session/model { sessionId, provider, model, reasoningEffort? } | { sessionId, model: null }` →
  `{ selected: { provider, model, reasoningEffort? } }` (plugin-guard `session-model.js`, through patch 10; #53). Each
  conversation's own model (the app's `sessions.modelProvider/modelId/modelEffort`: a copy of the default taken at its
  first message, changed by the composer's model chip; rows without one follow the default). **The app sends it before
  each `session/prompt`, after `android/session/mode`, and right away when the user switches the model of a running
  conversation.** `provider` / `model` / `reasoningEffort` follow `initialize`'s rules (DeepSeek: the key or account
  route and its Effort id; third-party: the level only while `android/models/reasoning` lists it). The engine validates
  it like `initialize` (dsh `llm.resolveCallConfig`: a registered route, an accepted level; else a JSON-RPC error, which
  fails the prompt) and installs it on the conversation's root Agent with dsh's Agent-scoped selection
  (`installModelSelection` from `@deepseek-ai/dsh-agent`, the mechanism behind the Web host's `session/selectModel`):
  it routes the Agent's next model request (between steps, also inside a running turn), names the model in the system
  prompt, and adds dsh's switch notice (`user/message` `source { kind: 'model-selection', form: 'notice', summary:
  'from → to' }`, the app shows a quiet line) to the first request after a provider/model change. Subagents take the
  route of their parent's latest request (dsh-subagent). Sent before the Agent exists, it is installed at
  `agent/created` (new or resumed). `model: null` forgets it. Not persisted in the engine: the app re-sends it.
  A conversation whose own model is no longer available (provider removed or disabled, model dropped) runs on the
  default, which then becomes its own; the composer says so before the next message.
- `android/session/mode { sessionId, mode: null | SessionMode }` → `{}` (plugin-mode, through patch 10; §2.5). **The app
  sends it right after `android/session/permission`, before each `session/prompt`** (also after a resume).
- handles server requests `approval/request` (answer `allowed-once | rejected | cancelled`; requests from subagents carry `rootSessionId`, which owns the approval) and `user-question/ask` (`ask_user_question` tool, plan mode); consumes `session.event` / `session.status` notifications.
- In attended conversations, plugin-guard allows read-only shell commands (as classified by the command rules)
  and `sensitive` device reads without a tool approval, including in 仅可查看. Built-in `write`/`edit` inside
  `HOME`/`TMPDIR` run without approval in `workspace-write` and `danger-full-access`. Mode restrictions and Android
  permissions still apply.
- For calls requiring approval, `read-only` refuses and `workspace-write` normally shows a card. The app remembers
  本会话允许 for that tool in the root session. A `dangerous` tool cannot use a session grant. Under
  `danger-full-access`, `SessionStore.approve` automatically allows even `file_delete` and `setting_put`.
  `sms_send`, `notification_reply` and `rule_get` still need confirmation. In both writable presets,
  `rule_create` and `rule_update` ask separately on the exact validated automation before saving.
- Unattended (`auto_…`) sessions: the model gets a runtime-context note (nobody is watching, only the rule's tools run,
  unlock-waiting tools listed from metadata, finish with a notification-sized result); `user-question/ask` is never sent
  for them — plugin-guard answers "nobody is available" itself. No engine-side auto-allow of writes there.
- dsh 0.2.1-rc.5's SDK server (the 0.2.1 release line) lacks SDK approval/question requests; `js/patches/08` backports them from the upstream development line (drop once a bundled dsh ships them).

### 2.4 Account (DeepSeek login) — `@dsh-android/plugin-account`, patch 10

dsh-base already mounts the account provider (`deepseek-account` → `@deepseek-ai/dsh-deepseek-account-platform`: system
browser OAuth + PKCE S256 against `https://platform.deepseek.com`, grant in `$DSH_HOME`'s credential store, `resolveToken`
for model / web-search requests to `api.deepseek.com`, profile / balance, 401 → session expired, sign-out with background
revocation) and the `deepseek-account` model route. dsh's account RPC is a Web (Typert) controller, so the plugin
re-exposes the same operations as SDK methods (patch 10 lets profile plugins add SDK methods through an
`sdkExtensions` service and emit SDK notifications through the `sdk-extensions/notify` event). Methods work before
`initialize`. `client` (optional) = dsh `AccountClientMetadata` `{ locale, timezoneOffsetSeconds, version? }`
(version defaults to the engine's dsh version).

| App → engine | Result |
|---|---|
| `account/state {}` | `AccountView { status: 'signed-out' \| 'credential-stored', links: { usageUrl, topUpUrl }, attempt: null \| { id, phase, authorizeUrl?, expiresAt?, errorCode? } }` |
| `account/details { client? }` | `{ profile: null \| {status:'ready', value:{id,name,contact,avatarUrl}} \| {status:'failed'}, balance: null \| {status:'ready', value: Wallet[], bonusWallets: Wallet[]} \| {status:'failed'} }`, `Wallet = { currency: 'CNY'\|'USD', balance: decimal string }` |
| `account/sign-in/start { client? }` | `AccountView` (new or joined attempt; `phase` initializing → waiting-browser with `authorizeUrl` → exchanging → committing → succeeded \| failed \| expired \| cancelled) |
| `account/sign-in/cancel { attemptId }` | `AccountView` |
| `account/sign-out { client? }` | `AccountView` (local grant removed; Platform logout retried in the background; API keys untouched) |
| `account/tasks/running {}` | `{ running: boolean }` (running work on the account route; sign-out would interrupt it) |

Engine → app notifications: `account.changed { view }` (every state change, initial snapshot first),
`account.session-expired {}`, `account.signed-out {}`, `account.model-sign-in-required {}` (an account-model request was
refused for lack of a usable login), `account.callback { result: 'ok' | 'failed' | 'cancelled' }` (the browser reached the
callback).

Browser round trip on Android: `account/sign-in/start` opens a loopback HTTP server on `127.0.0.1:<random port>` (the
provider's `webServer`), sends `redirect_uri = http://127.0.0.1:<port>/oauth/callback` to Platform's `auth_init` and
returns; the app shows `authorizeUrl` (+ `theme=light|dark`) in its own sign-in screen, a WebView inside MainActivity
(feature/account/PlatformWebScreen.kt; no Custom Tab, so OEM browsers cannot turn it into a separate browser task).
Platform redirects the page to the loopback callback (cleartext allowed for 127.0.0.1 / localhost only, via
`network_security_config`); the provider validates `state`, exchanges the code with the PKCE verifier and commits the
grant. Instead of Platform's completion page (or dsh's "close this tab" page), the callback answers with a local page that
opens `intent://account/login?result=…#Intent;scheme=dsh-android;package=<pkg>;end` (automatically, and from a 返回 DSH
button); the WebView intercepts that navigation and closes the screen, which also closes when the attempt settles.
Closing the screen (✕, or Back with no page history) cancels the attempt (`account/sign-in/cancel`).

Inside that WebView every http(s) navigation stays put — tapped links, scripted navigations, redirects and popups
(`window.open` / `target=_blank` get a child WebView over the page, same session, so `window.opener` works): the
provider steps (Google's `signin/oauth/v3/consent?as=…&xsrf=…`, AWS WAF) are bound to the WebView's cookies, and handing
one to another browser broke the flow (#13, #49: Google 400 malformed). Only non-web schemes leave (`intent:` for other
apps, `mailto:`, …; `feature/account/SignInRouting.kt`).

用浏览器登录 (#49): Google may refuse OAuth in an embedded WebView (RFC 8252; `Error 403: disallowed_useragent` on
`accounts.google.com/signin/oauth/error?authError=…`, or "This browser or app may not be secure" on `…/signin/rejected`).
The screen detects those (URL, Google page text, an HTTP error page from Google Accounts) and offers 用浏览器登录; a link
under the page offers it at any time. It cancels the attempt shown in the WebView, starts a new one and opens its
`authorizeUrl` in a Custom Tab (default browser's provider; plain `ACTION_VIEW` when there is none) launched from
MainActivity, so it sits on top of the app's task; later attempts in the same process go there directly. Nothing changes
on the engine side: the browser follows Platform's redirect to `http://127.0.0.1:<port>/oauth/callback` (loopback is
shared by every app on the device; the engine runs in a foreground service while the attempt is active), and the
completion page's `intent://account/login?…;scheme=dsh-android;package=<pkg>;end` (automatic, or the 返回 DSH button)
reaches MainActivity's VIEW filter `dsh-android://account` (singleTask, which clears the Custom Tab); that filter also
serves a sign-in link copied into another browser. The PKCE verifier and `state` stay in the engine's memory: if
Android kills the app process while the user is in the browser, the loopback is gone with them and the user signs in
again (the browser shows a connection error, the dialog no attempt).

**Session id convention:** attended sessions use a random UUID. Sessions started by automations use `auto_<ruleId>_<uuid>`; the app auto-answers `approval/request` for these (allowed only if the tool is in the rule's whitelist, else `rejected`).

### 2.5 Session modes — `@dsh-android/plugin-mode`

A conversation's mode (issue #3) limits its tools and adds prompt text. The app owns the definitions
(`core/model/SessionMode.kt`, Settings → 会话模式) and sends the resolved mode; the engine stores nothing.

```ts
interface SessionMode {          // `mode` of android/session/mode, null forgets the selection
  id: string                     // "default" | "phone" | "code" | "chat" | "u_…" (user modes)
  name: string                   // display name (model-facing heading)
  prompt?: string                // extra system-prompt text (≤ 8000 chars)
  deviceGroups?: string[]        // device ToolGroup ids offered; absent = every group
  tools?: string[]               // built-in categories offered; absent = all
                                 //   shell: bash, pwsh, terminal_*, job_*   files_read: read, read_image, glob, grep
                                 //   files_write: write, edit   web: web_search, web_fetch
                                 //   subagent: subagent, subagent_fork, list_subagent_models, send_message, interrupt_agent, list_agents, wait_agent
                                 //   extensions: tools of third-party plugins (js patch 19 ownership) and of MCP servers (mcp__*)
  skills?: boolean               // false hides the `skill` tool (and with it dsh's skill catalog); default true
  allowedTools?: string[]        // exact names approved by the automation owner, [] permits none
}
```

Category filters leave uncategorized tools such as `ask_user_question` and `todo_write` available. The built-in
`chat` mode keeps questions and web tools and additionally hides `schedule_*`, `working_directory` and subagent tools.
An explicit `allowedTools` list excludes every unlisted name, including uncategorized tools. A listed name may bypass
only these extra chat exclusions. It must still pass `skills`, `deviceGroups` and `tools` as applicable. For example,
chat can expose a listed `schedule_view`, but `wait_agent` still requires the `subagent` category. An `auto_…` root
without a list exposes no tools. The same checks apply to its subagents, including after resume.

`extensions` must be listed for a restricted mode to keep plugin and MCP tools: the read-only built-in modes leave it
out (nothing says a plugin tool only reads); a user mode that lists every built-in category should get it on migration.
Unknown category ids are ignored; the default mode (`{ id: "default" }`, nothing restricted) changes nothing.

Per root session (subagents resolve to their root, like approvals), for every agent of the conversation —
on `agent/created` (new, resumed, cleared, compacted) and when the app sends the mode:
- `agent.ctx.tools.restrict({ deny })` with the excluded names that exist in the agent's view (dsh rejects unknown
  names), re-derived on `tools/change` (device tools re-register after a bridge reconnect);
- a global `ctx.tools.guard` refuses an excluded call outright ("not available in this conversation's mode");
- the prompt text, a `# Conversation mode: <name>` heading and (when tools are limited) a note that missing tools are
  unavailable here go into a per-agent section `android:mode` (order 150, not interpolated); the `system-prompt/assemble`
  waterfall drops `tool:<name>` guidance sections of excluded tools (bash and jobs render theirs unconditionally);
  plugin-guard's phone context uses the root permission preset and the agent's available tools, including the catalog.
  The `ui:deliverable-file-references` section gives a short `present` hint, omitted in chat or when `present` is excluded.
- the root session's log gets the plugin record `plugin:android-mode/selected { id, name }` when the mode differs from
  the last record (a log without one is the default mode). It is `ignorable` and never model-visible; the app does not
  store it (`UNLOGGED`), the session row already has `modeId`.

The app lets the user pick the mode only before the conversation's first message, so a mode never changes mid-history
(an edited user mode applies from the next prompt). CapabilityHub additionally refuses device calls of a group the
session's mode excludes (`not_authorized`). `capability/list` stays global.

#### 2.5.1 Deferred tools (issue #36)

Tool definitions are input on every request; with all device groups a bare "Hi" cost ~19k input tokens, ~90 % of
them schemas. plugin-mode (`deferred.js`) loads eligible definitions on demand. Sessions with `allowedTools` get the
permitted intersection up front, without a catalog or loader.

- **Always loaded** (when the mode offers them): bash, read, read_image, write, edit, glob, grep, web_search, web_fetch,
  skill, ask_user_question, todo_write, the goal tools, and any built-in outside the deferred groups. The loader
  itself is available only with a catalog.
- **Deferred**: every device tool, every third-party plugin / MCP tool, and the built-in groups `jobs` (job_*),
  `subagents` (the entire `subagent` category including `wait_agent`), `schedule` (`schedule_*`) and `session`
  (working_directory, exit_plan_mode). They are hidden with the same per-agent `tools.restrict({ deny })` as excluded
  tools and listed in a per-agent section `android:deferred-tools` (order 160; `# Tools loaded on demand`, one line per
  group: id, short summary, tool names; extension tools with a one-sentence hint). Fewer than 3 deferrable tools are
  simply loaded (no catalog, no loader).
- `load_tools { names: string[] }` prefers all exact names needed next in one call. Group ids and `group:<id>`
  are also accepted. The next request offers the additions throughout the root session, including to subagents.
  Excluded or unknown names are reported back. Loading grants no execution approval. The catalog retains the
  `tool:schedule` rule to create or modify schedules only on explicit request, including prior explicit authorization
  for the running scheduled task.
- **Caching**: loading only adds tools. The catalog lists every deferred tool whether loaded or not, the `tool:<name>`
  guidance sections of deferred built-ins are always dropped (the catalog line carries their gist), and plugin-guard's
  phone section counts deferred tools as available (`androidToolScope.deferred(name, agent)`), so the system prompt does
  not change on a load. dsh logs the addition (`developer/message` tool-addition); routes with mid-conversation tool
  changes (official DeepSeek, `toolUpdate: addition-only`) send the new definitions after the cached prefix
  (`defer_loading` + a `tool_addition` system block), other routes resend the tool list once per load.
- **Persistence**: the loaded set is the deferrable tools the session's logged request header already offers plus the
  plugin records `plugin:android-mode/tools-loaded { names }` (ignorable, never model-visible) the loader writes, so a
  resumed conversation keeps previously loaded tools within its current permissions.
- Row config `deferTools: false` (android-mode) loads all permitted tools up front.

### 2.6 Extensions — `@dsh-android/plugin-extensions`

Plugins, skills and MCP servers: `android/ext/*` methods and `android.ext.*` notifications, specified in
[`PLUGINS-CONTRACT.md`](PLUGINS-CONTRACT.md) §3–§5.

### 2.7 Turn ends and continuation — `@dsh-android/plugin-guard` (`continuation.js`, #37)

dsh's loop has no step limit. A turn ends (`turn/end.reason.kind`) when the model answers without a tool call
(`completed`), on the output cap (`max-tokens`), when a pre-step hook refuses (`blocked`: a budget, an archived
session), on an error (`error`) or when the run is stopped (`aborted`; the app stops the engine). The phone profile
disables dsh's same-session goals (`tool-goal`, `goal-round-driver`, `command-goal`): a goal round is a new turn
started while the session is idle, which the app showed as the run ending; long tasks continue inside the turn.

- **Continuation.** At dsh's `agent/turn-stopping` of a root session, when the model's last answer has no tool call
  and the turn's own todo list (`todo/write` since its `turn/start`) has `pending`/`in_progress` items — or the answer
  claims the work goes on by itself ("下一轮会自动继续") — and it does not ask the user anything, plugin-guard injects
  a next-step `user/message` with `source { kind: "android-continue", form: "notice", summary }` (model-facing:
  continue now, do not repeat what succeeded, or stop and say why). The turn and the session status stay running.
  No second nudge when the model answered the previous one without calling a tool; at most 8 per turn.
- **Outcome record.** Before `turn/end`, an ignorable `plugin:android-guard/turn-outcome { turn, reason, todos:
  { pending, inProgress, completed } | null, nudges }` with `reason` `done` | `needs_user` | `pending_work` (stopped
  with work left despite a nudge) | `continue_limit`; a budget refusal records `{ turn, reason: "budget", kind, used,
  limit }` (then `turn/end` `blocked`).
- **App.** `Turn.endReason` (Projection.kt) maps both: `done`/`needs_user` read as a normal reply; `pending_work`,
  `continue_limit`, `budget` and `max-tokens` get an end card (reason, todo progress, next item, 继续). Without a
  record (older engine) a `completed` turn whose todo list has open items counts as `pending_work`. 继续 logs an
  `app/notice { kind: "user_continue" }` and sends an app prompt (`[DSH] …`, do not repeat what succeeded); the
  continuation turn folds into the ended one. The nudge shows as a notice inside the turn.

### 2.8 WorkBuddy — `@dsh-android/plugin-workbuddy`

WorkBuddy (Tencent's CodeBuddy plan; the China build `workbuddy` at `https://copilot.tencent.com/v2`, WorkBuddy AI
`workbuddy-ai` at `https://www.workbuddy.ai/v2`) is an ordinary `openai-chat-completions` route the app writes into the
patch layer (§1.1; presets of the same ids, `ProviderPreset.workbuddy`). What its gateway needs on top is done below
the adapter, in the engine, by the plugin; the wire facts follow `magpie-community/plugins` `packages/workbuddy`
(MIT), measured there against real accounts.

- **A `fetch` wrapper** signs every request to `<endpoint>/v2/chat/completions` and passes all other URLs through:
  the client headers (`User-Agent: WorkBuddy/<app> …`, `X-IDE-*`, `X-Product`, `X-Agent-*`; the gateway refuses an
  unknown User-Agent with code 10085), and the account. A request that carries a bearer is an **API key's** (made on the
  build's keys page): sent as WorkBuddy's CLI sends one, `X-API-Key` and the bearer both the key, `X-User-Id:
  anonymous_<last 8 characters>`, no `X-Domain`; one account, no rotation, no credits. A request without one is the
  **stored sign-ins'**.
- **Sign-in.** `workbuddy/sign-in/start` asks `/v2/plugin/auth/state` for the page, returns it (the app opens it in
  the browser) and polls `/v2/plugin/auth/token` then `/v2/plugin/login/account` every second for 5 minutes. Each
  account (access and refresh tokens, expiry, uid, domain, enterprise) is kept in
  `$DSH_HOME/android/workbuddy/<site>.json` (`{accounts: […]}`, 0600), written only by the plugin; the app never holds
  it. Several accounts per build: an account is `uid|enterpriseId`, signing in as one already there renews it. A team /
  education account the sign-in page chose is asked for as that enterprise (`X-Enterprise-Id`, `X-Tenant-Id`).
  Cloud-hosted enterprise hosts are not routed.
- **Refresh.** A token within 60 s of its end is renewed before the chat (`/v2/plugin/auth/token/refresh`, one refresh
  token spent once however many requests ask); a 401 on a chat renews once and sends it again; a refused refresh marks
  the account expired (sign in again). The old token is used while it lasts if a renewal fails otherwise.
- **Credits.** `POST <endpoint>/billing/meter/get-user-resource-summary` (no `/v2`; the billing API is not asked with a
  key): the plan's credits used of the cycle's total, plus prepaid packages that state only what is left. Cached for a
  minute per account; read after each successful chat in the background and by `workbuddy/usage`.
- **Rotation.** A chat goes to the account last used while it can serve, else the one with the most credits left (an
  account known to have none goes last). When the gateway turns an account away — 429 (rests 5 min), 402 or a body
  that says the credits are gone (rests 1 h), 403 code 11140 "restricted for unusual activity" (rests 24 h) — or its
  sign-in is gone (expired until signed in again), the **same chat** goes to the next account that can serve. Any
  other error (a refused prompt, a 5xx) is the chat's own and is not rotated. Rests live in the engine's memory.
- **The request.** The gateway serves chat streamed only (non-stream: 11101; the adapter always streams) and takes
  `max_tokens` (not `max_completion_tokens`), `system` (not `developer`), an assistant turn's thinking as `reasoning` (it
  drops `reasoning_content`), and a system message first. It also refuses a chat whose system or assistant text holds
  a line it knows from another agent (11128, "Illegal API invocation from an unapproved channel"); the plugin rewords
  those lines (`FLAGGED` in `core.js`: DSH's own opening line gets a comma).
- **Request/response compatibility** follows the upstream WorkBuddy helpers in `compatibility.js`
  (MIT, upstream commit `716ba754712b593f83006472fbc8d12ed428e7be`, license included). Tool schemas are
  normalized for the gateway; unsafe tool names are renamed without collisions, including history
  and tool choice, then restored in streamed replies. Object `tool_choice` uses WorkBuddy's string
  spelling. A 400/11128 gets the upstream bounded retry sequence: pause the opener with a comma,
  then, if still refused, send the system text inside an `<instructions>` user block under the
  gateway's default system prompt. The effective prompt adaptation is remembered per site/system
  prompt. A tool-result/user boundary rejected with 11153 gets the upstream assistant separator.
  Other errors do not trigger these retries or rotate accounts. The gateway's `code`, `msg` and
  request id survive as an OpenAI-compatible error instead of a generic 400.
- **Probe context.** The WorkBuddy connection probe includes DSH's real harness identity, Android
  persona and phone instructions and runs through the same compatibility wrapper as normal chats.
  It still sends only a synthetic no-argument tool; it does not execute phone actions or guarantee
  that every future tool/history shape will be accepted.
- **Reasoning.** `/v3/config` states each model's levels (`reasoning.supportedEfforts`, else low / high / max when it
  `supportsReasoning`) and its default (`defaultEffort`); `none` (thinking off) is a level unless the model only
  reasons. `workbuddy/models` returns them as `efforts` (`[]` = no control) and `effort`; the app declares them as the
  model's 推理控制 (patch 22 path), writing `none` as DSH's lowest level `minimal` (DSH's level names are fixed). The
  plugin keeps each model's `{efforts, effort}` from the last config read (`<site>.models.json`) and, per chat:
  `minimal` becomes `none` for a model that lists it; a chat that names no level gets the model's default (the gateway
  does not think without one, as its own client sends it), unless its output budget is 1024 tokens or less (titles,
  classifications, the connection test).
- **Models** come from `/v3/config` (the `cli` agent's models and the enterprise's own `custom:` ids, with the window
  and output cap) for a sign-in and for `ck_` / `pt_` keys; any other key, and an empty config, use the build's known
  list. The listing is **not** `/models`: the app's 获取模型列表 asks `workbuddy/models`.
- **Not done** (magpie's plugin does them): daily check-in credits, the cloud-hosted enterprise hosts, the OpenAI SDK
  fingerprint headers, the free-model window (WorkBuddy's own rate window for `deepseek-v4.1-flash`).

Methods (app → engine), `site` is `workbuddy` or `workbuddy-ai`:

| Method | Params | Result |
|---|---|---|
| `workbuddy/state` | `{site}` | `{ site, signedIn, name, expired, accounts, attempt }`, no network. `accounts[]`: `{ id, name, expired, current, resting: {until, why} \| null, plan, left, total, used, creditsError }`; `attempt` is `{ id, phase: waiting\|done\|failed\|cancelled, url, error, name }` or null |
| `workbuddy/usage` | `{site}` | the same, every account's credits read afresh |
| `workbuddy/sign-in/start` | `{site}` | the attempt (`phase: "waiting"`, `url` to open in a browser) |
| `workbuddy/sign-in/cancel` | `{site}` | the state |
| `workbuddy/sign-out` | `{site, account?}` | the state; deletes one account's tokens, or every account's of the build |
| `workbuddy/models` | `{site, key?}` | `{ models: [{ id, name, context?, output?, images, efforts?, effort? }] }` |
| `workbuddy/probe` | `{site, key?, model, forceTool?}` | `{ status, body }`: the connection test's streamed chat with one tool, `body` its SSE text (read by `readProbeAnswer`, ModelVerify.kt) |

Notification: `workbuddy.changed {site, state}` when a sign-in attempt settles or an account's rest / credits change
(the app also polls `workbuddy/state` while a sign-in waits). Tests: `node --test js/test/workbuddy.test.mjs` (a fake
gateway; no stage tree needed).

### 2.9 Plugin "/" commands — `session/query` (patch 31) and `android/ext/commands` (#100)

A third-party plugin registers human commands in dsh's command registry (`ctx.commands.register({ name, description,
input?: { hint }, handler })`, e.g. dsh-rewind's `/rewind`). dsh's own composers run a typed `/name …` line through
the registry instead of sending it to the model; the phone does the same.

- **Listing.** `android/ext/commands` → `{ commands: [{ name, description, hint?, plugin }] }` (plugin-extensions): the
  global registrations whose Loader row belongs to a third-party bundle (js patch 19 `commands.ownerOf`), so dsh's own
  commands (`compact`, `plan`, `goal`, `permission`, `feedback`, `export`) are never listed. The same list is pushed as
  `android.ext.commands { commands }` after every boot and whenever the registry changes (debounced 200 ms). The app
  keeps the last one (`ExtensionsStore.commands`) and asks again when the composer's "/" list opens on a running engine.
  The list shows them after the app's own commands as `/name` with description, input hint and plugin; picking one
  writes `/name ` (with a space when it takes input) into the draft.
- **Running.** A sent draft whose first word is `/name` of a listed command (dsh's `parseCommand`: lowercase
  `[a-z][a-z0-9_-]*`, then the end or whitespace; a name the last list lacks is checked with the engine first, starting
  it if needed) goes to `session/query { sessionId, contentBlocks, commandOnly: true }` at once — not queued behind a running turn, never
  steered — after the conversation's preset, mode, model and pending working directory, as for a prompt. Stock dsh's
  `session/query` routes only `compact` / `permission` / `plan` / `goal`; **patch 31** routes any definition that is not
  first-party as typed (`/name` + its raw input). The answer is `{ kind: 'command', execution: { commandId, result:
  { kind: 'success' | 'error', text? } } }`; a handler that throws is a JSON-RPC error (dsh still logs its
  `command/done` error). With `commandOnly: true` the receiving Agent must still resolve a command. Otherwise the SDK
  rejects the query before sending text or images to the model or recording a user message. Omitting this optional
  boolean or sending `false` preserves normal prompt routing for unknown words and other text. SSH routing is unchanged.
- **Log.** dsh appends log-only `command/run { commandId, name, args?, source }` and `command/done { commandId, kind,
  text?, sourceEventSeq? }` (no turn; the model never sees them) and notifies `session.query.completed { sessionId,
  commandId, finishReason, finalResponse }` (ignored by the app). The conversation shows each command as its own entry
  after the turn it was sent during, with 正在执行 / 已执行 / 执行失败 and the plugin's text. Only `command/run.args`
  supplies the displayed arguments. Titles and pre-execution failure records (`app/command { line }`) use
  only `/name`, including when a plugin sets `recordInput: false`.
- **What a command changes** arrives as ordinary events. A rewind (dsh-rewind-plugin, dsh-purge-community, …)
  appends an **empty** `user/message` or `assistant/message` whose `surfaceOp` is `{ op: 'replace', startSeq, endSeq }`:
  the model no longer sees that range, and the conversation hides it (`Surface.removed`): the events from `startSeq`
  (plus the `turn/start` / inbox entry that opened its turn) up to the marker, except later commands (the rewind's own
  `command/run`). A replacement with content (a compaction summary, a pruned tool result) hides nothing. The app keeps
  `startSeq` / `endSeq` in log seqs (shifted by the generation's `LogSeqs` offset). Usage of hidden replies still
  counts. dsh-rewind 0.11.x (`{ op, start, end }`, `session.events`) predates dsh 0.2.2 and fails there with its own error.

## 3. Capability channel (`DSH_BRIDGE_FD`)

A `socketpair(AF_UNIX, SOCK_STREAM)`; Node opens it with `new net.Socket({ fd })`. Newline-delimited JSON-RPC 2.0, both directions.

### Node → App requests
- `capability/list {}` → `{ tools: ToolDescriptor[] }`
- `run/check { sessionId: string }` → `{ allowed: boolean }`. On the local engine, `plugin-guard` checks the root session
  at `tools/execute` after approval and scheduling, including subagent calls and approval-free HOME/TMPDIR writes.
  Each dispatch requires a fresh `allowed: true`. A paused, cancelled or expired run, a malformed reply or a failed
  check (3 s limit, cancellable) stops the call without replay. Approval rules and automation allowlists still apply.
  Standalone engines without an app bridge and SSH sessions do not use this channel.
- `capability/invoke { sessionId, callId, tool, args, timeoutMs? }` → `ToolResult` (`timeoutMs` is the execution budget, see §3.1)
- `command-policy/get {}` → `{ disabledBuiltIns: string[], customRules: CustomCommandRule[] }`. `plugin-guard` reads the app's saved policy before checking a shell invocation and reads it again after an approval. If the app channel fails, that invocation fails. A standalone engine without the app uses the built-in defaults.
- `experience/turn { sessionId, ok }` → `{ reflect: boolean, package?, label? }` — sent once at root turn end after
  any `app_*`, `screen_*` or `hand_to_user` result, including simple and interrupted turns. `ok` is true only when
  the `turn/end` reason is `completed`. The app closes the local trace and records eligible tap routes.
  It permits reflection for successful turns in a known app with
  任务结束后自动总结经验 on and no loop-guard stop.
  The plugin makes at most one tool-free model call, only for `completed` turns with `reflect: true`, a package,
  a model route and remaining budget. It requires at least three screen actions or an obstacle (tool error,
  no change, loop warning or the app's rate-limit notice). Reads, screenshots and waits do not count.
  For batch receipts, including `screen_repeat`, `screen_find_and_tap` and `screen_set_quantity`, count only
  steps with `action_sent: true` and `status: "verified"`. Observations, previously verified or already satisfied
  steps and verification by rereading add nothing.

```ts
interface ToolDescriptor {
  name: string            // e.g. "file_search"
  group: string           // files | apps | screen | system | notifications | comms | media | clipboard | browser | rules
  description: string     // model-facing, English
  inputSchema: object     // JSON Schema
  risk: "read" | "write" | "sensitive" | "dangerous"
  needsUnlock: boolean
  timeoutMs: number       // the tool's time budget (§3.1); default 300000, 900000 for needsUnlock tools
}
interface ToolResult {
  ok: boolean
  content: Array<{ type: "text", text: string } | { type: "image", mimeType: string, data: string /* base64 */ }>
  error?: { code: "not_authorized" | "permission_missing" | "device_locked_timeout" | "waiting_for_user" | "timeout" | "cancelled"
                 | "invalid_args" | "shizuku_unavailable" | "needs_user" | "failed" | string, message: string }
}
```

Descriptions are static: they never carry live state (Shizuku up/down, permissions), because every description
change re-lists the tools and re-bills the cached prompt. Availability is reported in the call's result (`path=…`,
"via Shizuku") or error (`shizuku_unavailable`, `permission_missing`). `capability/changed` is only sent when the
user changes which tool groups are enabled.

The app is authoritative for: which groups are enabled, runtime permissions, lock-state waiting (a `needsUnlock` call while locked is held by the app, which posts a "continue after unlock" notification; the request resolves after unlock, or with `waiting_for_user` when the budget runs out), and unattended whitelists.

For `screen_*` tools, omitting `screen` uses an existing background screen for this conversation, otherwise the user's
main screen. Use `screen: "agent"` to require a background screen or `screen: "main"` to target the user's screen.
Launch tools such as `app_launch` and `app_open_link` can create a background screen. Check the actual screen in the receipt.
Prefer `screen_batch` for short same-screen sequences when available. Check `completed`, `stopReason` and step
receipts before continuing. Verify `expect` against `expected_result` and never replay a completed or unconfirmed write.

On a device error the plugin puts `[code]` on the first line (the executor may prefix `Error: `) and any JSON
receipt on the second for RunWatch. Identical message and content blocks appear once. Distinct details follow.

### 3.1 Timeouts and cancellation

A call that the engine has given up on must never act later (e.g. tap stale coordinates after an unlock two hours
later, or send an SMS twice after a retry). The rules:

1. **Execution and decision time.** The plugin sends `ToolDescriptor.timeoutMs` unchanged in `capability/invoke`.
   The bridge deadline is `timeoutMs + 900 s + 10 s`, and the dsh tool deadline is `timeoutMs + 900 s + 15 s`.
   The extra 900 s covers user decisions within the call and does not extend the tool's execution budget.
2. **Waiting for the user.** The app owns cancellable unlock, permission, Shizuku and takeover waits. A decision
   timeout pauses the run. It grants no approval. An expired request requires verification before any new write.
3. **Acting re-checks.** After waits and before dispatch, the app checks both call liveness and the root run state.
   On a batch failure the app records the block before returning the result, so the next `run/check` sees it.
4. **Cancel from the engine.** When the plugin's bridge request times out, or the turn is aborted (`exec.signal`,
   which dsh also aborts at the tool deadline), the plugin sends the notification
   `capability/cancel { sessionId, callId, reason: "timeout" | "aborted" }`. The app cancels that call's job (each
   bridge call runs in its own job, keyed by `sessionId` + `callId`); every wait inside unwinds, cards and the
   "unlock to continue" notification are removed in `finally`. The app may still answer the original request with
   `cancelled`; the plugin has already moved on and ignores it. Cancelling an unknown or finished call is a no-op.
   (`capability/cancel` is also accepted as a request, answered with `{ ok: true }`.)
5. **Engine loss.** On stop, crash, restart or bridge EOF, EngineManager tears the generation down: every in-flight
   engine request is cancelled (`EngineCallCancelled`, see `core/engine/EngineCalls.kt`) and
   `CapabilityHub.detach()` cancels all bridge calls. `CapabilityHub.cancelSession(id)` cancels one session's calls.
6. **Rule steps** (fixed tool calls run by an automation, no engine) use the descriptor budget too, except that a
   `needsUnlock` step may wait up to 2 h for the user to unlock; they are cancellable the same way.

### Node → App notifications
- `capability/cancel { sessionId, callId, reason? }` — the plugin gave up on this call (§3.1); the app cancels it.
- `budget/exceeded { sessionId, kind, used, limit }` — a budget refused a step; the app shows it in the conversation.
- `experience/notes { sessionId, package, notes: [{ kind: "entry"|"trap"|"fact", text }] }` — the post-turn
  reflection's findings (≤3); the app stores them like `app_note` add (dedupe, personal-data filter).

### App → Node notifications
- `capability/changed {}` — tool set changed (tool groups toggled); the plugin re-lists.
- `budget/update { sessionTokenLimit?: number, dailyTokenLimit?: number, dailyCostLimitCny?: number }`, sent after each
  engine start (the app currently sets only the two token limits; a limit of 0 is omitted). Token limits
  are metered **input-equivalent**: uncached input + cache writes + output, plus cache reads weighted by their price
  ratio (cacheRead / input = 0.1 by default). The cached prompt prefix (~13k tokens with all device groups) is re-read on
  every step; counting it at full weight made a 10-step task look like ~130k tokens (before deferred tools, §2.5.1; ~5k now plus what a conversation loads). The cost limit uses real prices.

## 4. dsh-side responsibilities (js/)
- `@dsh-android/plugin-device` registers every `ToolDescriptor` as a dsh tool. It leaves `read` calls alone and
  raises an `allow` to `ask` for other risks. Plugin-guard and the app resolve that decision (§2). Tool deadlines
  use `ToolDescriptor.timeoutMs`, with `capability/cancel` on timeout or abort (§3.1).
- `@dsh-android/plugin-account`: loopback OAuth callback server + account SDK methods/notifications (§2.4).
- `@dsh-android/plugin-mode`: session modes (§2.5): per-conversation tool restriction + guard, skills switch, mode prompt
  section, selection record; deferred tools and `load_tools` (§2.5.1).
- `@dsh-android/plugin-guard`: enabled command rules for shell tools (relative paths resolve against the session
  cwd and any `cd` earlier in the command); `android/command-policy/check { command, draft? }` checks a sample with the same matcher and engine default directory. This SDK method does not dispatch the command. Approval policy (§2); token/cost budget enforcement from `budget/update`;
  system-prompt section describing the phone context and the tool-priority rule (system API > intent/deeplink >
  Shizuku > accessibility clicks), whose "works while locked" examples are derived from `needsUnlock:false`
  descriptors; unattended-run context; optional post-turn reflection for the App 经验库 (§3, `experience.js`: at most one tool-free call
  with the session's model over a ≤3k-char step trace, metered into the budget ledger); dsh `ctx.logger` warnings/errors mirrored to stderr (`[dsh:<name>] warn: …` in
  engine.log); third-party models' reasoning levels for the composer (`android/models/reasoning`, §2).
- Profile also mounts `dsh-time-context` and `dsh-tool-ask-user`, and disables `otel` and `llm-pi-ai` (cold start:
  ~1000 → ~500 modules at boot; build-engine prunes the provider SDKs only pi-ai reaches). Third-party models go
  through `llm-service-lite` instead (`@snnh/dsh-llm-service-lite` 0.2.1, MIT, vendored as built in
  `js/packages/llm-service-lite/`: one ~220 KB module + `eventsource-parser`, no vendor SDK), mounted dormant: no
  route until the user patch layer (§1.1) supplies providers.
- Local Android shell and file mutations inherit the current session sandbox policy when `sandbox_permissions`
  and `justification` are omitted. Patch 32 treats `workspace-write` as redundant only when the resolved mode is
  already `danger-full-access`. It preserves the whole policy, command rules, tool approvals and Android permissions.
  A real widening still requires the original validation and approval. Remote engines are unchanged.
- Profile `android`: dsh-base minus web-app/HMR/office/voice/inspector/browser-use/ssh/experimental bundles; shell → `/system/bin/sh`; DeepSeek web search on.
- `patches/`: platform `android` support (flock loader → `DSH_NATIVE_DIR`, require-builtin → `--expose-internals`), `bash -c` → `/system/bin/sh -c`, attachment hard-link → copy fallback, ripgrep path → `PATH`, android profile template, SDK approval/user-question backport, sharp wasm, SDK extension methods, SDK prompt time zone, SDK plugin command routing (31); sandbox chain: none on android (approval-only). node-pty is not patched (no terminal row is mounted; `libdsh_pty.so` is unused).
