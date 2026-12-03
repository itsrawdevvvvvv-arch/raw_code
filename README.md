# Agy Mobile — `raw_code`

A coding-agent workspace for Android that installs its own Linux userland **inside the
app**. No Termux app, no `pkg` commands, no terminal: tap once, it downloads and
unpacks a userland, and you talk to Antigravity (`agy`), Claude Code (`claude`), Codex
(`codex`) or OpenCode (`opencode`) from a chat UI.

- Release APK: **~97 KB** — the userland is downloaded on first run, not shipped in the APK
- `minSdk 21` (Android 5.0+), `targetSdk 28` (see below)
- No AndroidX, no Compose, no image libraries

---

## First run: three taps

1. **Install runtime** (Setup tab) — downloads the Termux bootstrap for your CPU
   (~33 MB), unpacks it into the app's private storage, patches it, and verifies it
   by running `bash`.
2. **Tools → Antigravity** — runs Google's own installer for `agy`.
3. **Sign in** (chat tab) — the app starts the agent's login, catches the
   authorization URL and opens it in Chrome, so you finish with your Google account.

Nothing is typed. Nothing needs another app installed.

---

## How the runtime works

Termux's bootstrap is a **Bionic** userland: its binaries link against
`/system/bin/linker64`, so they execute natively on Android with no `proot` and no
emulation. That is what makes this fast on weak hardware.

The catch is that the prefix `/data/data/com.termux/files/usr` is compiled into every
binary (rpath, shebangs, config). You cannot simply unzip it somewhere else — which is
why the app installs as a **10-character package id, `ai.agycode`**, and rewrites
`com.termux` → `ai.agycode` inside every file after unpacking. Both strings are exactly
10 bytes, so file sizes never change and ELF offsets stay valid.

```
┌──────────────────────────── ai.agycode ─────────────────────────────┐
│  filesDir/usr/          patched Termux userland (bash, apt, pkg)     │
│  filesDir/home/         $HOME — agent configs, sign-in tokens        │
│  filesDir/home/workspace/  your projects (Files tab)                 │
│                                                                      │
│  Runtime.kt  ── ProcessBuilder(bash -lc …) ──► agy / claude / codex  │
└──────────────────────────────────────────────────────────────────────┘
```

Install steps, in order: download → unzip → rewrite prefix → recreate
`SYMLINKS.txt` links → `chmod` → verify by running `echo ok`.

### Why `targetSdk 28`

Android 10+ refuses to `exec` binaries from an app's data directory when the app
targets API 29 or higher. A userland inside the app's own storage therefore requires
`targetSdk <= 28`. This app is sideloaded, so the Play Store target-API rule does not
apply; the lint check is disabled for that one id with a comment explaining why.

---

## What the app does

| Tab | |
|---|---|
| **Chat** | Pick an agent, then prompt it. Output streams in as message / tool / stdout bubbles. Mode chips (`auto`, `default`, `plan`) apply to Antigravity. **Sign in** opens Chrome. |
| **Files** | Browse the workspace, open any text file. |
| **Tools** | Install what the agents need on demand: Python, Node.js, Git, and the four agent CLIs. Live install log. |
| **Setup** | Runtime status, **Install runtime**, agent check, clear chat, build stamp. |

Everything runs in-process: the app starts the CLI with `ProcessBuilder`, reads its
stream-json output and renders it. There is no server, no port, no background daemon.

---

## Agents

| Agent | Sign-in | Installed with |
|---|---|---|
| Antigravity (`agy`) | Google account | `curl -fsSL https://antigravity.google/cli/install.sh \| bash` |
| Claude Code (`claude`) | Anthropic account | `curl -fsSL https://claude.ai/install.sh \| bash` |
| Codex (`codex`) | ChatGPT account | `npm install -g @openai/codex` |
| OpenCode (`opencode`) | any provider key | `curl -fsSL https://opencode.ai/v2/install \| bash` |

The **Check agents** button reports an agent as installed only if `<bin> --version`
actually runs — an existing-but-unrunnable binary is reported as not installed.

---

## Build from source

```bash
gradle assembleRelease      # or ./gradlew assembleRelease
```

APK lands in `app/build/outputs/apk/release/app-release.apk`. CI builds it on every
push and attaches it to tagged releases.

The keystore `app/agy-release.jks` is committed so CI and anyone cloning can produce an
installable APK. **It is a public test key — generate your own before publishing.**

---

## Performance notes

- Classic `View`/`ListView` UI; rows recycled, no per-frame allocations
- Streaming output is coalesced and flushed to the list at most every 60 ms
- Chat history capped at 400 messages; event queue capped at 4000
- No networking in the UI thread; agents run as child processes of the app
- R8 full mode + resource shrinking: ~97 KB APK

---

## Server mode (optional)

`termux/bridge.py` is still in the repo: the same agent table behind a small HTTP API
(`/run`, `/events`, `/login`, `/files`, `/agents`, `/resources`) for running the agents
on a server or in a normal Termux install instead of inside the app. It is not used by
the app any more; `tests/test_bridge.py` covers it.

---

## Limitations

- **The userland is Bionic, not glibc.** `agy` is installed by Google's own script; if
  that script downloads a glibc-linked binary, it will not run here. The app reports
  that honestly (agent shows as not installed) instead of pretending. The fallback is a
  proot Debian rootfs, which is not built yet.
- The runtime is downloaded from Termux's GitHub releases. If that URL is blocked on
  your network, the download step fails with the HTTP status on screen.
- Sideloaded only: `targetSdk 28` is required for `exec` from app storage.
- The stream-json shape of each CLI can change between versions; unknown JSON lines are
  shown raw rather than dropped.
- Check each vendor's terms before redistributing anything built on their CLI.

## Licence

MIT — see [LICENSE](LICENSE). The downloaded userland is Termux's (GPLv3) and is not
part of this repository.
