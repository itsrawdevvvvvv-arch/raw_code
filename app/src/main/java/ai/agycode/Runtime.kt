package ai.agycode

import android.content.Context
import android.os.Build
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

data class Health(
    val ok: Boolean,
    val agy: Boolean,
    val agyVersion: String,
    val workspace: String,
    val proot: Boolean,
)

data class AgentEvent(val seq: Long, val run: String, val type: String, val text: String)
data class FileEntry(val name: String, val dir: Boolean, val size: Long)
data class CatalogItem(val id: String, val name: String, val kind: String, val desc: String)
data class Agent(val id: String, val name: String, val auth: String, val installed: Boolean)

/**
 * The Linux userland that lives inside this app.
 *
 * Termux's bootstrap is a Bionic userland: its binaries link against
 * /system/bin/linker64, so they run natively with no proot. But the prefix
 * /data/data/com.termux/files/usr is compiled into every one of them, so the
 * app ships under a 10-character id and the prefix string is rewritten in
 * place (same length, so ELF offsets stay valid).
 */
class Runtime(private val ctx: Context) {

    companion object {
        const val OLD = "com.termux"
        const val NEW = "ai.agycode"
        private const val MARKER = ".runtime-ok"
    }

    val prefix = File(ctx.filesDir, "usr")
    val home = File(ctx.filesDir, "home")
    val workspace = File(home, "workspace")

    private val bash: String get() = File(prefix, "bin/bash").absolutePath
    private val events = ArrayList<AgentEvent>()
    private val lock = Object()
    private var seq = 0L
    private val runs = HashMap<String, Process>()
    private val io = Executors.newCachedThreadPool()

    val installed: Boolean
        get() = File(prefix, "bin/bash").exists() && File(ctx.filesDir, MARKER).exists()

    // ---------------- install ----------------

    fun bootstrapUrl(): String {
        val abi = if (Build.SUPPORTED_ABIS.isNotEmpty()) Build.SUPPORTED_ABIS[0] else "arm64-v8a"
        val arch = when {
            abi.contains("arm64") -> "aarch64"
            abi.contains("armeabi") -> "arm"
            abi.contains("x86_64") -> "x86_64"
            else -> "aarch64"
        }
        return "https://github.com/termux/termux-packages/releases/latest/download/bootstrap-$arch.zip"
    }

    /** Downloads, unpacks, patches and verifies the userland. Blocking; call off the UI thread. */
    fun install(report: (String, Int) -> Unit) {
        val zip = File(ctx.filesDir, "bootstrap.zip")
        report("Downloading runtime", 0)
        download(bootstrapUrl(), zip) { pct -> report("Downloading runtime", pct) }

        report("Unpacking", -1)
        if (prefix.exists()) prefix.deleteRecursively()
        prefix.mkdirs()
        unzip(zip, prefix)

        report("Patching paths", -1)
        val patched = patchPrefix(prefix)
        report("Linked $patched files", -1)

        report("Creating links", -1)
        linkSymlinks(File(prefix, "SYMLINKS.txt"), prefix)

        report("Setting permissions", -1)
        chmodTree(File(prefix, "bin"))
        chmodTree(File(prefix, "libexec"))
        chmodLibs(File(prefix, "lib"))

        zip.delete()
        File(prefix, "tmp").mkdirs()
        workspace.mkdirs()

        report("Verifying", -1)
        val (code, out) = execBlocking("echo ok", 60)
        if (code == 0 && out.contains("ok")) {
            File(ctx.filesDir, MARKER).writeText(System.currentTimeMillis().toString())
            report("Runtime ready", 100)
        } else {
            report("Runtime check failed (exit $code)", -1)
        }
    }

    private fun download(url: String, dest: File, progress: (Int) -> Unit) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 20000
        c.readTimeout = 60000
        c.setRequestProperty("User-Agent", "agycode")
        val total = c.contentLength.toLong()
        var read = 0L
        var lastPct = -1
        c.inputStream.use { input ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    read += n
                    if (total > 0) {
                        val pct = (read * 100 / total).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            progress(pct)
                        }
                    }
                }
            }
        }
        c.disconnect()
    }

    private fun unzip(zip: File, target: File) {
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val e = zin.nextEntry ?: break
                val out = File(target, e.name)
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos ->
                        while (true) {
                            val n = zin.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                    }
                }
                zin.closeEntry()
            }
        }
    }

    /** Rewrites the hard-coded prefix in every regular file. Returns the number changed. */
    private fun patchPrefix(root: File): Int {
        val old = OLD.toByteArray(Charsets.US_ASCII)
        val new = NEW.toByteArray(Charsets.US_ASCII)
        var changed = 0
        root.walkTopDown().forEach { f ->
            if (!f.isFile || f.length() > 64L * 1024 * 1024) return@forEach
            val bytes = try {
                f.readBytes()
            } catch (e: Exception) {
                return@forEach
            }
            if (!contains(bytes, old)) return@forEach
            val out = ByteArray(bytes.size)
            var i = 0
            var o = 0
            while (i < bytes.size) {
                if (i + old.size <= bytes.size && regionMatches(bytes, i, old)) {
                    System.arraycopy(new, 0, out, o, new.size)
                    i += old.size
                    o += new.size
                } else {
                    out[o] = bytes[i]
                    i++
                    o++
                }
            }
            try {
                f.writeBytes(out)
                changed++
            } catch (e: Exception) {
                // read-only or in use: leave it
            }
        }
        return changed
    }

    private fun contains(hay: ByteArray, needle: ByteArray): Boolean {
        var i = 0
        while (i + needle.size <= hay.size) {
            if (regionMatches(hay, i, needle)) return true
            i++
        }
        return false
    }

    private fun regionMatches(hay: ByteArray, at: Int, needle: ByteArray): Boolean {
        for (k in needle.indices) if (hay[at + k] != needle[k]) return false
        return true
    }

    /** SYMLINKS.txt lines look like "coreutils←./bin/install". */
    private fun linkSymlinks(list: File, root: File) {
        if (!list.exists()) return
        list.forEachLine { line ->
            val idx = line.indexOf('\u2190')
            if (idx <= 0) return@forEachLine
            val target = line.substring(0, idx)
            var linkPath = line.substring(idx + 1)
            if (linkPath.startsWith("./")) linkPath = linkPath.substring(2)
            val link = File(root, linkPath)
            link.parentFile?.mkdirs()
            if (link.exists()) link.delete()
            try {
                Os.symlink(target, link.absolutePath)
            } catch (e: Exception) {
                // a duplicate or unsupported link: skip it
            }
        }
        list.delete()
    }

    private fun chmodTree(dir: File) {
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { f ->
            try {
                Os.chmod(f.absolutePath, if (f.isDirectory) 493 else 493)
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    private fun chmodLibs(dir: File) {
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { f ->
            try {
                Os.chmod(f.absolutePath, if (f.isDirectory) 493 else 420)
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    // ---------------- process plumbing ----------------

    private fun newProcess(cmd: String): Process {
        val pb = ProcessBuilder(bash, "-lc", cmd)
        pb.directory(workspace)
        pb.redirectErrorStream(true)
        val e = pb.environment()
        e["HOME"] = home.absolutePath
        e["PREFIX"] = prefix.absolutePath
        e["PATH"] = "${prefix.absolutePath}/bin:/system/bin:/system/xbin"
        e["TMPDIR"] = File(prefix, "tmp").absolutePath
        e["LD_LIBRARY_PATH"] = File(prefix, "lib").absolutePath
        e["TERM"] = "xterm-256color"
        e["LANG"] = "en_US.UTF-8"
        e["SHELL"] = bash
        return pb.start()
    }

    private fun execBlocking(cmd: String, timeoutSec: Long): Pair<Int, String> {
        return try {
            val p = newProcess(cmd)
            val out = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { out.appendLine(it) }
                } catch (e: Exception) {
                    // stream closed
                }
            }
            reader.start()
            val done = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) p.destroy()
            reader.join(2000)
            (if (done) p.exitValue() else 124) to out.toString()
        } catch (t: Throwable) {
            127 to (t.message ?: "failed to start")
        }
    }

    // ---------------- agents ----------------

    private fun agentBin(agent: String): String = when (agent) {
        "claude" -> "claude"
        "codex" -> "codex"
        "opencode" -> "opencode"
        else -> "agy"
    }

    /** Installed *and* runnable — an existing but glibc-linked binary fails here. */
    private fun whereIs(bin: String): Boolean {
        val (code, _) = execBlocking("command -v $bin >/dev/null 2>&1 && $bin --version >/dev/null 2>&1", 40)
        return code == 0
    }

    fun agents(): List<Agent> = listOf(
        Triple("agy", "Antigravity", "Google account"),
        Triple("claude", "Claude Code", "Anthropic account"),
        Triple("codex", "Codex", "ChatGPT account"),
        Triple("opencode", "OpenCode", "any provider key"),
    ).map { (id, name, auth) -> Agent(id, name, auth, whereIs(agentBin(id))) }

    fun health(): Health {
        val agy = whereIs("agy")
        val (_, ver) = execBlocking("agy --version 2>/dev/null | head -1", 30)
        return Health(
            ok = installed,
            agy = agy,
            agyVersion = ver.trim(),
            workspace = workspace.absolutePath,
            proot = false,
        )
    }

    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun command(agent: String, prompt: String, mode: String, followUp: Boolean): String {
        val p = quote(prompt)
        return when (agent) {
            "claude" -> "claude -p $p --output-format stream-json --verbose"
            "codex" -> "codex exec $p --json"
            "opencode" -> "opencode run $p"
            else -> {
                var c = "agy -p $p --output-format stream-json"
                if (followUp) c += " -c"
                if (mode == "auto" || mode == "plan" || mode == "accept-edits") c += " --mode $mode"
                c
            }
        }
    }

    fun startRun(prompt: String, mode: String, followUp: Boolean, agent: String): String {
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        emit("state", "$agent running", id)
        io.execute {
            try {
                val p = newProcess(command(agent, prompt, mode, followUp))
                synchronized(runs) { runs[id] = p }
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) handleLine(id, line)
                }
                val rc = p.waitFor()
                emit("exit", rc.toString(), id)
            } catch (t: Throwable) {
                emit("error", t.message ?: "could not start $agent", id)
                emit("exit", "1", id)
            } finally {
                synchronized(runs) { runs.remove(id) }
            }
        }
        return id
    }

    fun stopRun(id: String) {
        val p = synchronized(runs) { runs[id] }
        try {
            p?.destroy()
        } catch (e: Exception) {
            // already gone
        }
    }

    fun login(agent: String): String {
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val cmd = when (agent) {
            "codex" -> "codex login"
            "opencode" -> "opencode auth login"
            "claude" -> "claude"
            else -> "agy"
        }
        emit("state", "signing in to $agent", id)
        io.execute {
            try {
                val p = newProcess(cmd)
                synchronized(runs) { runs[id] = p }
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) handleLine(id, line)
                }
                emit("exit", p.waitFor().toString(), id)
            } catch (t: Throwable) {
                emit("error", t.message ?: "login failed", id)
                emit("exit", "1", id)
            } finally {
                synchronized(runs) { runs.remove(id) }
            }
        }
        return id
    }

    private val urlRe = Regex("""https?://[^\s"'<>]*(?:oauth|authorize|auth|login)[^\s"'<>]*""", RegexOption.IGNORE_CASE)

    private fun handleLine(run: String, line: String) {
        val trimmed = line.trim()
        if (trimmed.startsWith("{")) {
            try {
                val o = JSONObject(trimmed)
                for (key in listOf("text", "delta", "content", "message", "result", "summary")) {
                    if (o.has(key) && o.get(key) is String) {
                        val v = o.getString(key)
                        if (v.isNotBlank()) {
                            emit("message", v, run)
                            return
                        }
                    }
                }
                if (o.has("type")) {
                    emit("tool", trimmed, run)
                    return
                }
            } catch (e: Exception) {
                // not JSON after all
            }
        }
        val m = urlRe.find(trimmed)
        if (m != null) {
            emit("auth", m.value, run)
            return
        }
        emit("stdout", line, run)
    }

    private fun emit(type: String, text: String, run: String) {
        synchronized(lock) {
            seq++
            events.add(AgentEvent(seq, run, type, text))
            if (events.size > 4000) events.subList(0, events.size - 4000).clear()
            lock.notifyAll()
        }
    }

    /** Same contract as the HTTP bridge: returns everything newer than [since]. */
    fun events(since: Long, timeoutSec: Int): Pair<List<AgentEvent>, Long> {
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        synchronized(lock) {
            while (true) {
                val batch = events.filter { it.seq > since }
                if (batch.isNotEmpty()) return batch to seq
                val wait = deadline - System.currentTimeMillis()
                if (wait <= 0) return emptyList<AgentEvent>() to seq
                try {
                    lock.wait(minOf(wait, 1000))
                } catch (e: InterruptedException) {
                    return emptyList<AgentEvent>() to seq
                }
            }
        }
    }

    // ---------------- files ----------------

    private fun safe(rel: String): File {
        val clean = rel.trimStart('/').ifEmpty { "." }
        val f = File(workspace, clean)
        val root = workspace.canonicalFile
        val target = f.canonicalFile
        if (target != root && !target.path.startsWith(root.path + File.separator)) {
            throw IllegalArgumentException("path escapes the workspace")
        }
        return target
    }

    fun files(path: String): List<FileEntry> {
        workspace.mkdirs()
        val dir = safe(path)
        val list = dir.listFiles() ?: return emptyList()
        return list
            .filter { it.name != ".git" && it.name != "node_modules" }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            .map { FileEntry(it.name, it.isDirectory, if (it.isDirectory) 0 else it.length()) }
    }

    fun fileText(path: String): String {
        val f = safe(path)
        if (!f.isFile) throw IllegalArgumentException("no such file")
        if (f.length() > 400_000) throw IllegalArgumentException("file too large")
        return f.readText()
    }

    // ---------------- tools ----------------

    fun catalog(): List<CatalogItem> = listOf(
        CatalogItem("python", "Python 3", "package", "pkg install python — needed by many tools"),
        CatalogItem("nodejs", "Node.js", "package", "pkg install nodejs — needed by Codex and OpenCode"),
        CatalogItem("git", "Git", "package", "pkg install git"),
        CatalogItem("agy", "Antigravity CLI", "agent", "Google's installer for agy"),
        CatalogItem("claude", "Claude Code", "agent", "Anthropic's installer for claude"),
        CatalogItem("codex", "Codex CLI", "agent", "npm install -g @openai/codex"),
        CatalogItem("opencode", "OpenCode", "agent", "opencode.ai installer"),
    )

    private fun installCommand(id: String): String = when (id) {
        "python" -> "pkg install -y python"
        "nodejs" -> "pkg install -y nodejs"
        "git" -> "pkg install -y git"
        "agy" -> "curl -fsSL https://antigravity.google/cli/install.sh | bash"
        "claude" -> "curl -fsSL https://claude.ai/install.sh | bash"
        "codex" -> "npm install -g @openai/codex"
        "opencode" -> "curl -fsSL https://opencode.ai/v2/install | bash"
        else -> ""
    }

    fun install(id: String): String {
        val cmd = installCommand(id)
        val run = UUID.randomUUID().toString().replace("-", "").take(12)
        if (cmd.isEmpty()) {
            emit("error", "unknown package: $id", run)
            emit("exit", "2", run)
            return run
        }
        emit("state", "installing $id", run)
        io.execute {
            try {
                val p = newProcess("export DEBIAN_FRONTEND=noninteractive; $cmd")
                synchronized(runs) { runs[run] = p }
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) emit("stdout", line, run)
                }
                emit("exit", p.waitFor().toString(), run)
            } catch (t: Throwable) {
                emit("error", t.message ?: "install failed", run)
                emit("exit", "1", run)
            } finally {
                synchronized(runs) { runs.remove(run) }
            }
        }
        return run
    }

    fun update(): String = "Embedded runtime — install a newer APK to update."
}
