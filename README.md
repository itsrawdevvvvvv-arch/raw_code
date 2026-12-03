# Agy Mobile — `raw_code`

A Claude-Code-style coding agent for Android, driven by the **Google Antigravity CLI (`agy`)**.

The app is a thin, fast client: the agent runs on the phone itself, inside a Debian
userland managed by Termux, and the app talks to it over `127.0.0.1`. Nothing is
sent to a third-party server.

- Release APK: **~85 KB** (no AndroidX, no Compose, no image libraries)
- `minSdk 21` — Android 5.0 and up, so 8–10 year old phones are supported
- Zero runtime dependencies: framework classes only

---

## Why Termux

`agy` ships as a desktop binary (macOS, Linux, Windows) — there is **no Android
build**. It also needs a glibc userland, which Android does not provide.
So "on-device" means:

```
┌─────────────────────────────── Android phone ───────────────────────────────┐
│                                                                             │
│  ┌──────────────┐    HTTP + long-poll     ┌──────────────────────────────┐  │
│  │  Agy Mobile  │ ──────────────────────► │  bridge.py  (Termux, Python) │  │
│  │  (this app)  │ ◄────────────────────── │  127.0.0.1:8787              │  │
│  └──────────────┘        JSON events      └───────────────┬──────────────┘  │
│                                                           │ proot-distro    │
│                                                 ┌─────────▼────────────┐    │
│                                                 │ Debian userland      │    │
│                                                 │  └─ agy  (arm64)     │    │
│                                                 │  └─ /root/workspace  │    │
│                                                 └──────────────────────┘    │
└─────────────────────────────────────────────────────────────────────────────┘
```

`bridge.py` is the only moving part: it runs `agy` headlessly
(`agy -p "<prompt>" --output-format stream-json`), turns each output line into an
event, and serves the workspace files to the app.

---

## Install

### 1. Termux

Install **Termux from F-Droid** (the Play Store build is outdated and cannot
install `proot-distro` reliably).

### 2. Set up the runtime

```bash
mkdir -p ~/agy-mobile
# copy termux/setup-termux.sh and termux/bridge.py into ~/agy-mobile
bash ~/agy-mobile/setup-termux.sh
```

That script installs `proot-distro`, a Debian userland, the Antigravity CLI
inside it, and the bridge.

### 3. Start the bridge

```bash
bash ~/agy-mobile/start-bridge.sh
```

### 4. Sign in to Antigravity once

```bash
proot-distro login debian -- agy
```

The CLI prints a Google sign-in URL. Complete it in the browser, then quit.

### 5. Install the app

Download `app-release.apk` from the [Actions artifacts](../../actions) (or from
a tagged release) and install it. Open the app — it connects to
`127.0.0.1:8787` automatically. The Setup tab shows these same steps with a copy
button and an "Open Termux" shortcut.

---

## What the app does

| Tab | |
|---|---|
| **Chat** | Prompt the agent; output streams in as message / tool / stderr bubbles. Mode chips: `auto`, `default`, `plan`. Follow-up toggle continues the previous conversation (`agy -c`). |
| **Files** | Browse the agent's workspace, open any text file. |
| **Tools** | On-demand resources: package toolchains and MCP servers the agent needs, installed into the Debian userland by the bridge. |
| **Setup** | Bridge host/port, one-time setup steps, update check, build stamp. |

### On-demand resources

`bridge.py` ships a catalog (`GET /resources`) of things an agent typically
needs — `python3`, `node`/`npm`, `git`, and MCP servers (filesystem, GitHub,
fetch). Tapping **Install** runs the real install command inside the Debian
userland and streams the log back to the Tools tab. Set `AGY_MANIFEST` to a URL
to merge in your own catalog at runtime.

The agent can also install whatever it needs itself: `auto` mode lets it run
shell commands inside the sandbox, so `apt-get install` and `npm i` work the way
they do in Claude Code.

### App self-update

`GET /update` returns a manifest from `AGY_UPDATE_URL` (env var, optional) and
the Setup tab surfaces it. This is deliberately simple: a JSON URL you control.

---

## Bridge API

All endpoints are local, JSON, no auth (bind is `127.0.0.1` only).

| Method | Path | |
|---|---|---|
| GET | `/health` | bridge version, whether `agy` resolves, workspace, proot flag |
| POST | `/run` | `{prompt, mode, continue}` → `{run}`; streams events |
| GET | `/events?since=N&timeout=20` | long-poll event feed: `state`, `message`, `tool`, `stdout`, `stderr`, `error`, `auth`, `exit` |
| POST | `/stop` | `{run}` — kill a running agent |
| GET | `/files?path=.` | directory listing (path-traversal guarded) |
| GET | `/file?path=x` | text of a file, capped at 400 KB |
| POST | `/write` | `{path, content}` |
| GET | `/resources` | install catalog |
| POST | `/install` | `{id}` — run the catalog command, stream the log |
| GET | `/update` | app-update manifest |

Environment: `AGY_PORT`, `AGY_DISTRO`, `AGY_WORKSPACE`, `AGY_BIN_DIR`,
`AGY_NO_PROOT=1` (desktop testing), `AGY_MANIFEST`, `AGY_UPDATE_URL`.

---

## Build from source

```bash
gradle assembleRelease      # or: ./gradlew assembleRelease
```

APK lands in `app/build/outputs/apk/release/app-release.apk`. CI builds it on
every push (`.github/workflows/android.yml`) and runs the bridge test suite.

The keystore `app/agy-release.jks` is committed on purpose so CI and anyone
cloning the repo can produce an installable APK. **It is a public test key — do
not use it for a Play Store release.** Generate your own and swap the
`signingConfigs` block.

---

## Performance notes

The app is deliberately built to stay smooth on weak hardware:

- Classic `View`/`ListView` UI — no Compose runtime, no AndroidX at all
- List rows are recycled with `convertView`; no per-frame allocations
- Streaming output is coalesced and flushed to the list at most every 60 ms, so
  fast token streams cannot flood the main thread
- Chat history is capped at 400 messages to bound memory
- All networking runs on one background thread; only the flush touches the UI
- R8 full mode + resource shrinking: ~85 KB APK

---

## Limitations

- `agy` has **no Android build**; this depends on Termux + proot. If Google ships
  an Android or arm64-native build, the bridge gets simpler but the app does not
  need to change.
- Google sign-in is required for `agy`. The bridge detects the authorization URL
  in the CLI output and surfaces it as an `auth` event so you can open it.
- `auto` mode needs the CLI's terminal sandbox, which may be unavailable inside
  proot; the bridge falls back to `default` mode if it is.
- The stream-json shape of `agy` output may change between CLI versions. Unknown
  JSON lines are shown raw in the UI rather than dropped.
- Check Antigravity's terms before redistributing anything built on the CLI.

## License

MIT — see [LICENSE](LICENSE).
