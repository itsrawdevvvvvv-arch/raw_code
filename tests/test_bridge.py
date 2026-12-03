#!/usr/bin/env python3
"""End-to-end test for termux/bridge.py using a stub `agy`.

Runs the real HTTP handler in a thread, drives it with real requests, and
checks the events, file access and path-traversal guard.

    python3 tests/test_bridge.py
"""

import importlib.util
import json
import os
import shutil
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
STUB = """#!/usr/bin/env python3
import json, os, sys, time
name = os.path.basename(sys.argv[0])
args = sys.argv[1:]
if args and args[0] == "--version":
    print(name + " 9.9.9-stub"); sys.exit(0)
if not args:
    # login mode: print a URL the way the real CLIs do
    print("Open this URL to sign in: https://accounts.google.com/o/oauth2/auth?client_id=stub")
    sys.exit(0)
prompt = args[args.index("-p") + 1] if "-p" in args else (args[1] if len(args) > 1 else "")
def out(o):
    print(json.dumps(o), flush=True)
out({"type": "assistant", "text": name + " reading the workspace..."})
time.sleep(0.1)
out({"type": "tool_use", "name": "shell", "input": {"command": "ls"}})
out({"type": "assistant", "text": "Created main.py for: " + prompt})
print("plain stdout line", flush=True)
out({"type": "result", "result": "done"})
"""


def main():
    tmp = tempfile.mkdtemp(prefix="agy-test-")
    ws = os.path.join(tmp, "ws")
    bin_dir = os.path.join(tmp, "bin")
    os.makedirs(ws)
    os.makedirs(bin_dir)
    for name in ("agy", "claude", "codex", "opencode"):
        stub = os.path.join(bin_dir, name)
        with open(stub, "w") as f:
            f.write(STUB)
        os.chmod(stub, 0o755)
    with open(os.path.join(ws, "main.py"), "w") as f:
        f.write("print('hi')\n")

    os.environ["AGY_NO_PROOT"] = "1"
    os.environ["AGY_WORKSPACE"] = ws
    os.environ["AGY_BIN_DIR"] = bin_dir
    os.environ["AGY_PORT"] = "8791"

    spec = importlib.util.spec_from_file_location("bridge", os.path.join(ROOT, "termux", "bridge.py"))
    bridge = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(bridge)

    from http.server import ThreadingHTTPServer
    srv = ThreadingHTTPServer(("127.0.0.1", 8791), bridge.Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    time.sleep(0.2)
    base = "http://127.0.0.1:8791"

    def get(path):
        with urllib.request.urlopen(base + path, timeout=40) as r:
            return json.loads(r.read().decode())

    def post(path, body):
        req = urllib.request.Request(base + path, data=json.dumps(body).encode(),
                                     headers={"Content-Type": "application/json"}, method="POST")
        with urllib.request.urlopen(req, timeout=40) as r:
            return json.loads(r.read().decode())

    def drain(cur):
        """Consume events already queued so the next run's events are isolated."""
        while True:
            batch = get("/events?since=%d&timeout=1" % cur)["events"]
            if not batch:
                return cur
            cur = batch[-1]["seq"]

    failures = []

    def check(name, cond, extra=""):
        print(("PASS " if cond else "FAIL ") + name + (" :: " + str(extra) if extra else ""))
        if not cond:
            failures.append(name)

    try:
        h = get("/health")
        check("health ok", h["ok"] is True)
        check("health finds agy", h["agy"] is True, h["agyVersion"])

        run_id = post("/run", {"prompt": "hello world", "mode": "auto", "continue": True})["run"]
        check("run accepted", bool(run_id))

        seen, since = [], 0
        deadline = time.time() + 30
        while time.time() < deadline:
            batch = get("/events?since=%d&timeout=5" % since)["events"]
            for e in batch:
                seen.append(e)
                since = e["seq"]
            if any(e["type"] == "exit" for e in seen):
                break
        types = [e["type"] for e in seen]
        check("message events", "message" in types, types)
        check("tool event", "tool" in types)
        check("raw stdout event", "stdout" in types)
        check("exit code 0", any(e["type"] == "exit" and e["text"] == "0" for e in seen), types)
        check("prompt reached the agent",
              any("hello world" in e["text"] for e in seen if e["type"] == "message"))

        names = [e["name"] for e in get("/files?path=.")["entries"]]
        check("files lists workspace", "main.py" in names, names)
        check("file read", "print('hi')" in get("/file?path=main.py")["text"])

        try:
            get("/files?path=../../etc")
            check("path traversal blocked", False, "no error")
        except urllib.error.HTTPError as e:
            check("path traversal blocked", e.code == 400, e.code)

        kinds = [i["kind"] for i in get("/resources")["resources"]]
        check("catalog has mcp and package entries", "mcp" in kinds and "package" in kinds, kinds)

        post("/install", {"id": "skill-review"})
        deadline = time.time() + 20
        while time.time() < deadline and not os.path.isfile(os.path.join(ws, ".agy-skills", "skill-review.md")):
            time.sleep(0.2)
        check("skill install writes a file", os.path.isfile(os.path.join(ws, ".agy-skills", "skill-review.md")))

        agents = get("/agents")["agents"]
        ids = [a["id"] for a in agents]
        check("four agents listed", sorted(ids) == ["agy", "claude", "codex", "opencode"], ids)
        check("stub agents report installed", all(a["installed"] for a in agents), agents)

        since = drain(since)
        r2 = post("/run", {"prompt": "hello claude", "agent": "claude"})
        check("claude run accepted", r2.get("agent") == "claude", r2)
        seen2, since2 = [], since
        deadline = time.time() + 25
        while time.time() < deadline:
            batch = get("/events?since=%d&timeout=5" % since2)["events"]
            for e in batch:
                seen2.append(e)
                since2 = e["seq"]
            if any(e["type"] == "exit" for e in seen2):
                break
        since = since2
        check("claude produced messages",
              any(e["type"] == "message" and "claude" in e["text"] for e in seen2),
              [e["text"] for e in seen2 if e["type"] == "message"])

        since = drain(since)
        post("/login", {"agent": "agy"})
        seen3, since3 = [], since
        deadline = time.time() + 25
        while time.time() < deadline:
            batch = get("/events?since=%d&timeout=5" % since3)["events"]
            for e in batch:
                seen3.append(e)
                since3 = e["seq"]
            if any(e["type"] == "exit" for e in seen3):
                break
        since = since3
        auth = [e["text"] for e in seen3 if e["type"] == "auth"]
        check("login surfaces an auth URL", bool(auth) and auth[0].startswith("https://"), auth)

        try:
            post("/login", {"agent": "nope"})
            check("unknown agent rejected", False)
        except urllib.error.HTTPError as e:
            check("unknown agent rejected", e.code == 400, e.code)

        try:
            post("/run", {"prompt": "   "})
            check("empty prompt rejected", False)
        except urllib.error.HTTPError as e:
            check("empty prompt rejected", e.code == 400, e.code)
    finally:
        srv.shutdown()
        shutil.rmtree(tmp, ignore_errors=True)

    print()
    print("%d failure(s)" % len(failures))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
