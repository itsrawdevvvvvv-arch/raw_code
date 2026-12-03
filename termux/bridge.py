#!/usr/bin/env python3
"""
Agy Mobile bridge.

Runs inside Termux on the phone and exposes the Antigravity CLI (`agy`,
which lives in a Debian proot-distro) to the Agy Mobile Android app over
http://127.0.0.1:8787. Standard library only - nothing to pip install.

Environment:
  AGY_PORT        port to listen on                     (default 8787)
  AGY_DISTRO      proot-distro name                     (default debian)
  AGY_WORKSPACE   workspace path inside the distro      (default /root/workspace)
  AGY_NO_PROOT=1  run commands on the host, not in proot (desktop testing)
  AGY_MANIFEST    URL of an extra resource catalog      (optional)
"""

import json
import os
import re
import shlex
import subprocess
import threading
import time
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

PORT = int(os.environ.get("AGY_PORT", "8787"))
DISTRO = os.environ.get("AGY_DISTRO", "debian")
WORKSPACE = os.environ.get("AGY_WORKSPACE", "/root/workspace")
NO_PROOT = os.environ.get("AGY_NO_PROOT") == "1"
MANIFEST_URL = os.environ.get("AGY_MANIFEST", "").strip()
VERSION = "1.0"

PREFIX = os.environ.get("PREFIX", "/data/data/com.termux/files/usr")
ROOTFS = os.environ.get("AGY_ROOTFS") or os.path.join(
    PREFIX, "var", "lib", "proot-distro", "installed-rootfs", DISTRO
)

if NO_PROOT:
    FILES_ROOT = WORKSPACE
else:
    FILES_ROOT = os.path.join(ROOTFS, WORKSPACE.lstrip("/"))

LOCK = threading.Lock()
COND = threading.Condition(LOCK)
EVENTS = []
SEQ = 0
RUNS = {}
MAX_EVENTS = 4000

# Coding agents the bridge can drive. `run` is the headless command; {p} is the
# quoted prompt. `login` is what to launch when the user wants to sign in.
AGENTS = {
    "agy": {
        "name": "Antigravity",
        "bin": "agy",
        "run": "agy -p {p} --output-format stream-json",
        "login": "agy",
        "auth": "Google account",
    },
    "claude": {
        "name": "Claude Code",
        "bin": "claude",
        "run": "claude -p {p} --output-format stream-json --verbose",
        "login": "claude",
        "auth": "Anthropic account",
    },
    "codex": {
        "name": "Codex",
        "bin": "codex",
        "run": "codex exec {p} --json",
        "login": "codex login",
        "auth": "ChatGPT account",
    },
    "opencode": {
        "name": "OpenCode",
        "bin": "opencode",
        "run": "opencode run {p}",
        "login": "opencode auth login",
        "auth": "any provider key",
    },
}
DEFAULT_AGENT = "agy"

CATALOG = [
    {"id": "python", "name": "Python toolchain", "kind": "package",
     "desc": "python3, pip and venv inside the Debian userland",
     "cmd": "apt-get update -qq && apt-get install -y python3 python3-pip python3-venv"},
    {"id": "node", "name": "Node.js + npm", "kind": "package",
     "desc": "Needed by most MCP servers",
     "cmd": "apt-get update -qq && apt-get install -y nodejs npm"},
    {"id": "git", "name": "Git", "kind": "package",
     "desc": "Version control inside the workspace",
     "cmd": "apt-get update -qq && apt-get install -y git"},
    {"id": "mcp-filesystem", "name": "Filesystem MCP server", "kind": "mcp",
     "desc": "Lets the agent list, read and write files in the workspace",
     "cmd": "agy mcp add filesystem -- npx -y @modelcontextprotocol/server-filesystem " + WORKSPACE},
    {"id": "mcp-github", "name": "GitHub MCP server", "kind": "mcp",
     "desc": "Issues, pull requests and repo search (needs GITHUB_TOKEN)",
     "cmd": "agy mcp add github -- npx -y @modelcontextprotocol/server-github"},
    {"id": "mcp-fetch", "name": "Fetch MCP server", "kind": "mcp",
     "desc": "Fetches and converts web pages to text",
     "cmd": "agy mcp add fetch -- npx -y @modelcontextprotocol/server-fetch"},
    {"id": "skill-review", "name": "Code review skill", "kind": "skill",
     "desc": "A skill file the agent can load for review work",
     "skill": "code-review"},
]


def emit(run_id, etype, text):
    global SEQ
    with COND:
        SEQ += 1
        ev = {"seq": SEQ, "run": run_id, "type": etype, "text": text, "ts": time.time()}
        EVENTS.append(ev)
        if len(EVENTS) > MAX_EVENTS:
            del EVENTS[: len(EVENTS) - MAX_EVENTS]
        COND.notify_all()
        return ev


# `bash -lc` reads .profile but not .bashrc, so the agy installer's PATH entry
# in .bashrc is not applied. Set it explicitly for every command we run.
BIN_DIR = os.environ.get("AGY_BIN_DIR", "").strip()
PATH_PREFIX = 'export PATH="%s$HOME/.local/bin:/usr/local/bin:$PATH"; ' % (
    (BIN_DIR + ":") if BIN_DIR else "")


def debian(cmd):
    if NO_PROOT:
        return ["bash", "-lc", PATH_PREFIX + cmd]
    return ["proot-distro", "login", DISTRO, "--", "bash", "-lc", PATH_PREFIX + cmd]


def run_blocking(cmd, timeout=300):
    try:
        p = subprocess.run(debian(cmd), capture_output=True, text=True, timeout=timeout)
        return p.returncode, (p.stdout or "") + (p.stderr or "")
    except FileNotFoundError as e:
        return 127, "command not found: %s" % e
    except subprocess.TimeoutExpired:
        return 124, "timed out after %ds" % timeout


AUTH_RE = re.compile(r"https?://[^\s\"'<>]*(?:oauth|authorize|auth|login)[^\s\"'<>]*", re.I)


def handle_line(run_id, kind, line):
    """Turn one line of agy output into a UI event."""
    stripped = line.strip()
    if stripped.startswith("{"):
        try:
            obj = json.loads(stripped)
        except ValueError:
            obj = None
        if isinstance(obj, dict):
            otype = str(obj.get("type", ""))
            for key in ("text", "delta", "content", "message", "result", "summary"):
                val = obj.get(key)
                if isinstance(val, str) and val.strip():
                    emit(run_id, "message" if kind == "stdout" else kind, val)
                    return
                if isinstance(val, list):
                    parts = []
                    for item in val:
                        if isinstance(item, dict) and isinstance(item.get("text"), str):
                            parts.append(item["text"])
                    if parts:
                        emit(run_id, "message", "\n".join(parts))
                        return
            emit(run_id, "tool" if otype else kind, stripped)
            return
    m = AUTH_RE.search(stripped)
    if m:
        emit(run_id, "auth", m.group(0))
        return
    emit(run_id, kind, line)


def agent_cmd(agent, prompt):
    spec = AGENTS.get(agent) or AGENTS[DEFAULT_AGENT]
    return spec["run"].format(p=shlex.quote(prompt))


def run_agent(run_id, prompt, mode, cont, agent=DEFAULT_AGENT):
    spec = AGENTS.get(agent) or AGENTS[DEFAULT_AGENT]
    inner = "cd %s && %s" % (shlex.quote(WORKSPACE), agent_cmd(agent, prompt))
    # Only the Antigravity CLI takes these extra flags.
    if agent == "agy":
        if cont:
            inner += " -c"
        if mode in ("auto", "plan", "accept-edits"):
            inner += " --mode " + mode
    emit(run_id, "state", "%s running (%s)" % (spec["name"], mode))
    try:
        proc = subprocess.Popen(debian(inner), stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, text=True, bufsize=1)
    except FileNotFoundError as e:
        emit(run_id, "error", "could not start: %s" % e)
        emit(run_id, "exit", "127")
        return
    with LOCK:
        RUNS[run_id] = proc

    def pump(stream, kind):
        try:
            for line in stream:
                if line.strip():
                    handle_line(run_id, kind, line.rstrip("\n"))
        except Exception as e:  # noqa: BLE001 - surface it, never swallow
            emit(run_id, "error", "%s reader failed: %s" % (kind, e))

    t = threading.Thread(target=pump, args=(proc.stderr, "stderr"), daemon=True)
    t.start()
    pump(proc.stdout, "stdout")
    rc = proc.wait()
    t.join(5)
    with LOCK:
        RUNS.pop(run_id, None)
    emit(run_id, "exit", str(rc))


def run_login(run_id, agent):
    spec = AGENTS.get(agent)
    if spec is None:
        emit(run_id, "error", "unknown agent: %s" % agent)
        emit(run_id, "exit", "2")
        return
    emit(run_id, "state", "signing in to %s (%s)" % (spec["name"], spec["auth"]))
    inner = spec["login"]
    try:
        proc = subprocess.Popen(debian(inner), stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, bufsize=1,
                                stdin=subprocess.DEVNULL)
    except FileNotFoundError as e:
        emit(run_id, "error", "could not start: %s" % e)
        emit(run_id, "exit", "127")
        return
    with LOCK:
        RUNS[run_id] = proc
    try:
        for line in proc.stdout:
            if line.strip():
                handle_line(run_id, "stdout", line.rstrip("\n"))
    except Exception as e:  # noqa: BLE001
        emit(run_id, "error", "reader failed: %s" % e)
    rc = proc.wait()
    with LOCK:
        RUNS.pop(run_id, None)
    emit(run_id, "exit", str(rc))


def agent_list():
    out = []
    for key, spec in AGENTS.items():
        rc, _ = run_blocking("command -v %s" % shlex.quote(spec["bin"]), timeout=20)
        out.append({
            "id": key,
            "name": spec["name"],
            "auth": spec["auth"],
            "installed": rc == 0,
        })
    return out


def run_install(run_id, item):
    emit(run_id, "state", "installing %s" % item["name"])
    if item["kind"] == "skill":
        path = os.path.join(FILES_ROOT, ".agy-skills")
        os.makedirs(path, exist_ok=True)
        target = os.path.join(path, item["id"] + ".md")
        with open(target, "w") as f:
            f.write(SKILLS.get(item.get("skill", ""), "# %s\n" % item["name"]))
        emit(run_id, "stdout", "wrote %s" % target)
        emit(run_id, "stdout", "Reference it from the agent with the /agy-customizations command.")
        emit(run_id, "exit", "0")
        return
    cmd = "export DEBIAN_FRONTEND=noninteractive; " + item["cmd"]
    emit(run_id, "stdout", "$ " + item["cmd"])
    rc, out = run_blocking(cmd, timeout=600)
    for line in out.splitlines():
        if line.strip():
            emit(run_id, "stdout", line.rstrip())
    emit(run_id, "exit", str(rc))


SKILLS = {
    "code-review": """# Code review

When reviewing code:
1. Read the whole diff before commenting.
2. Report findings as: file:line - severity - what breaks - the fix.
3. Severity is one of blocker, bug, nit. Never mix them in one line.
4. Check the edges: empty input, zero, the largest value, and the error path.
5. Do not restyle code that the change did not touch.
""",
}


def catalog():
    items = list(CATALOG)
    if MANIFEST_URL:
        try:
            with urllib.request.urlopen(MANIFEST_URL, timeout=20) as r:
                data = json.loads(r.read().decode())
            for it in data.get("resources", []):
                if isinstance(it, dict) and it.get("id") and it.get("cmd"):
                    it.setdefault("kind", "package")
                    it.setdefault("name", it["id"])
                    it.setdefault("desc", "")
                    items.append(it)
        except Exception as e:  # noqa: BLE001
            items.append({"id": "_manifest_error", "name": "Catalog fetch failed",
                          "kind": "error", "desc": str(e), "cmd": ""})
    return items


def health():
    rc, out = run_blocking("command -v agy && agy --version", timeout=60)
    agy_ok = rc == 0
    return {
        "ok": True,
        "bridge": VERSION,
        "agy": agy_ok,
        "agyVersion": out.strip().splitlines()[0] if out.strip() else "",
        "distro": DISTRO,
        "workspace": WORKSPACE,
        "filesRoot": FILES_ROOT,
        "proot": not NO_PROOT,
        "runs": len(RUNS),
        "time": time.time(),
    }


def safe_path(rel):
    rel = (rel or ".").lstrip("/")
    full = os.path.realpath(os.path.join(FILES_ROOT, rel))
    root = os.path.realpath(FILES_ROOT)
    if full != root and not full.startswith(root + os.sep):
        raise ValueError("path escapes the workspace")
    return full


def listing(rel):
    full = safe_path(rel)
    if not os.path.isdir(full):
        raise ValueError("not a directory: %s" % rel)
    out = []
    for name in sorted(os.listdir(full), key=lambda n: (not os.path.isdir(os.path.join(full, n)), n.lower())):
        if name in (".git", "node_modules"):
            continue
        p = os.path.join(full, name)
        out.append({"name": name, "dir": os.path.isdir(p),
                    "size": 0 if os.path.isdir(p) else os.path.getsize(p)})
    return {"path": rel or ".", "entries": out}


class Handler(BaseHTTPRequestHandler):
    server_version = "AgyBridge/" + VERSION

    def log_message(self, fmt, *args):
        pass

    def _send(self, code, payload, ctype="application/json"):
        body = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        if not n:
            return {}
        try:
            return json.loads(self.rfile.read(n).decode())
        except ValueError:
            return {}

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        try:
            if u.path == "/health":
                return self._send(200, health())
            if u.path == "/events":
                since = int((q.get("since") or ["0"])[0])
                timeout = min(float((q.get("timeout") or ["20"])[0]), 55.0)
                deadline = time.time() + timeout
                with COND:
                    while True:
                        batch = [e for e in EVENTS if e["seq"] > since]
                        if batch or time.time() >= deadline:
                            break
                        COND.wait(min(1.0, max(0.05, deadline - time.time())))
                return self._send(200, {"events": batch, "last": SEQ})
            if u.path == "/files":
                return self._send(200, listing((q.get("path") or ["."])[0]))
            if u.path == "/file":
                full = safe_path((q.get("path") or [""])[0])
                if not os.path.isfile(full):
                    return self._send(404, {"error": "no such file"})
                size = os.path.getsize(full)
                if size > 400_000:
                    return self._send(413, {"error": "file too large (%d bytes)" % size})
                with open(full, "r", errors="replace") as f:
                    return self._send(200, {"path": q["path"][0], "size": size, "text": f.read()})
            if u.path == "/agents":
                return self._send(200, {"agents": agent_list(), "default": DEFAULT_AGENT})
            if u.path == "/resources":
                return self._send(200, {"resources": catalog()})
            if u.path == "/update":
                url = os.environ.get("AGY_UPDATE_URL", "").strip()
                if not url:
                    return self._send(200, {"update": None, "note": "AGY_UPDATE_URL not set"})
                with urllib.request.urlopen(url, timeout=20) as r:
                    return self._send(200, {"update": json.loads(r.read().decode())})
            return self._send(404, {"error": "unknown path"})
        except ValueError as e:
            return self._send(400, {"error": str(e)})
        except Exception as e:  # noqa: BLE001
            return self._send(500, {"error": "%s: %s" % (type(e).__name__, e)})

    def do_POST(self):
        u = urlparse(self.path)
        body = self._body()
        try:
            if u.path == "/run":
                prompt = str(body.get("prompt", "")).strip()
                if not prompt:
                    return self._send(400, {"error": "prompt is empty"})
                run_id = uuid.uuid4().hex[:12]
                mode = str(body.get("mode", "default"))
                cont = bool(body.get("continue", True))
                agent = str(body.get("agent", DEFAULT_AGENT))
                threading.Thread(target=run_agent, args=(run_id, prompt, mode, cont, agent),
                                 daemon=True).start()
                return self._send(200, {"run": run_id, "agent": agent})
            if u.path == "/login":
                agent = str(body.get("agent", DEFAULT_AGENT))
                if agent not in AGENTS:
                    return self._send(400, {"error": "unknown agent: " + agent})
                run_id = uuid.uuid4().hex[:12]
                threading.Thread(target=run_login, args=(run_id, agent), daemon=True).start()
                return self._send(200, {"run": run_id, "agent": agent})
            if u.path == "/install":
                rid = str(body.get("id", ""))
                item = next((c for c in CATALOG if c["id"] == rid), None)
                if item is None:
                    item = next((c for c in catalog() if c["id"] == rid), None)
                if item is None:
                    return self._send(404, {"error": "unknown resource: " + rid})
                run_id = uuid.uuid4().hex[:12]
                threading.Thread(target=run_install, args=(run_id, item), daemon=True).start()
                return self._send(200, {"run": run_id})
            if u.path == "/write":
                full = safe_path(str(body.get("path", "")))
                with open(full, "w") as f:
                    f.write(str(body.get("content", "")))
                return self._send(200, {"ok": True, "path": body.get("path")})
            if u.path == "/stop":
                rid = str(body.get("run", ""))
                with LOCK:
                    proc = RUNS.get(rid)
                if not proc:
                    return self._send(404, {"error": "no such run"})
                proc.kill()
                return self._send(200, {"ok": True})
            return self._send(404, {"error": "unknown path"})
        except ValueError as e:
            return self._send(400, {"error": str(e)})
        except Exception as e:  # noqa: BLE001
            return self._send(500, {"error": "%s: %s" % (type(e).__name__, e)})


def main():
    os.makedirs(FILES_ROOT, exist_ok=True)
    srv = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print("agy-bridge %s listening on http://127.0.0.1:%d" % (VERSION, PORT), flush=True)
    print("workspace: %s" % FILES_ROOT, flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
