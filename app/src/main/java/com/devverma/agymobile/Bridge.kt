package com.devverma.agymobile

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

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

/** Talks to bridge.py running in Termux on the same phone. */
class BridgeClient(@Volatile var host: String, @Volatile var port: Int) {

    private fun conn(path: String, method: String, body: String?, timeoutMs: Int): HttpURLConnection {
        val c = URL("http://$host:$port$path").openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 5000
        c.readTimeout = timeoutMs
        c.setRequestProperty("Accept", "application/json")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        return c
    }

    private fun read(c: HttpURLConnection): String {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        if (code !in 200..299) throw IllegalStateException("HTTP $code: ${text.take(300)}")
        return text
    }

    fun health(): Health {
        val o = JSONObject(read(conn("/health", "GET", null, 20000)))
        return Health(
            ok = o.optBoolean("ok"),
            agy = o.optBoolean("agy"),
            agyVersion = o.optString("agyVersion"),
            workspace = o.optString("workspace"),
            proot = o.optBoolean("proot"),
        )
    }

    /** Long-poll: returns immediately when the agent emits something. */
    fun events(since: Long, timeoutSec: Int = 20): Pair<List<AgentEvent>, Long> {
        val text = read(conn("/events?since=$since&timeout=$timeoutSec", "GET", null, (timeoutSec + 15) * 1000))
        val o = JSONObject(text)
        val arr: JSONArray = o.optJSONArray("events") ?: JSONArray()
        val out = ArrayList<AgentEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            out.add(
                AgentEvent(
                    seq = e.optLong("seq"),
                    run = e.optString("run"),
                    type = e.optString("type"),
                    text = e.optString("text"),
                )
            )
        }
        return out to o.optLong("last", since)
    }

    fun startRun(prompt: String, mode: String, followUp: Boolean, agent: String): String {
        val body = JSONObject()
            .put("prompt", prompt)
            .put("mode", mode)
            .put("continue", followUp)
            .put("agent", agent)
        return JSONObject(read(conn("/run", "POST", body.toString(), 25000))).optString("run")
    }

    /** Starts the agent's sign-in flow; the URL comes back as an `auth` event. */
    fun login(agent: String): String {
        val body = JSONObject().put("agent", agent)
        return JSONObject(read(conn("/login", "POST", body.toString(), 25000))).optString("run")
    }

    fun agents(): List<Agent> {
        val o = JSONObject(read(conn("/agents", "GET", null, 40000)))
        val arr = o.optJSONArray("agents") ?: JSONArray()
        val out = ArrayList<Agent>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            out.add(
                Agent(
                    id = e.optString("id"),
                    name = e.optString("name"),
                    auth = e.optString("auth"),
                    installed = e.optBoolean("installed"),
                )
            )
        }
        return out
    }

    fun stopRun(runId: String) {
        val body = JSONObject().put("run", runId)
        read(conn("/stop", "POST", body.toString(), 10000))
    }

    fun files(path: String): List<FileEntry> {
        val o = JSONObject(read(conn("/files?path=" + Uri.encode(path), "GET", null, 25000)))
        val arr = o.optJSONArray("entries") ?: JSONArray()
        val out = ArrayList<FileEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            out.add(FileEntry(e.optString("name"), e.optBoolean("dir"), e.optLong("size")))
        }
        return out
    }

    fun fileText(path: String): String {
        val o = JSONObject(read(conn("/file?path=" + Uri.encode(path), "GET", null, 25000)))
        return o.optString("text")
    }

    fun saveFile(path: String, content: String) {
        val body = JSONObject().put("path", path).put("content", content)
        read(conn("/write", "POST", body.toString(), 25000))
    }

    fun catalog(): List<CatalogItem> {
        val o = JSONObject(read(conn("/resources", "GET", null, 30000)))
        val arr = o.optJSONArray("resources") ?: JSONArray()
        val out = ArrayList<CatalogItem>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            out.add(
                CatalogItem(
                    id = e.optString("id"),
                    name = e.optString("name"),
                    kind = e.optString("kind"),
                    desc = e.optString("desc"),
                )
            )
        }
        return out
    }

    fun install(id: String): String {
        val body = JSONObject().put("id", id)
        return JSONObject(read(conn("/install", "POST", body.toString(), 25000))).optString("run")
    }

    /** Returns the manifest JSON when an update is published, or "" when there is none. */
    fun update(): String {
        val o = JSONObject(read(conn("/update", "GET", null, 20000)))
        val upd = o.optJSONObject("update")
        return if (upd == null) o.optString("note") else upd.toString()
    }
}
