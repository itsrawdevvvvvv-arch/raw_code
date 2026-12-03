package com.devverma.agymobile

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var bridge: BridgeClient
    private lateinit var prefs: SharedPreferences

    private val messages = ArrayList<Msg>()
    @Volatile private var since = 0L
    @Volatile private var running = false
    @Volatile private var activeRun = ""
    @Volatile private var connected = false
    private var mode = "auto"
    private var followUp = true
    private var filePath = "."
    private var pollThread: Thread? = null
    private var flushPending = false
    private var tab = 0

    private lateinit var views: Array<View>
    private lateinit var tabs: Array<TextView>
    private lateinit var chatView: View
    private lateinit var chatAdapter: ChatAdapter
    private lateinit var chatList: ListView
    private lateinit var input: EditText
    private lateinit var sendBtn: TextView
    private lateinit var stopBtn: TextView
    private lateinit var banner: View
    private lateinit var bannerTitle: TextView
    private lateinit var bannerMsg: TextView
    private lateinit var followSwitch: Switch
    private lateinit var followSwitch2: Switch
    private lateinit var chipAuto: TextView
    private lateinit var chipDefault: TextView
    private lateinit var chipPlan: TextView
    private lateinit var statusDot: TextView
    private lateinit var subtitle: TextView
    private lateinit var pathText: TextView
    private lateinit var fileAdapter: FileAdapter
    private lateinit var toolAdapter: ToolAdapter
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView
    private lateinit var healthText: TextView
    private lateinit var hostField: EditText
    private lateinit var portField: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("agy", Context.MODE_PRIVATE)
        bridge = BridgeClient(
            prefs.getString("host", "127.0.0.1") ?: "127.0.0.1",
            prefs.getInt("port", 8787),
        )
        mode = prefs.getString("mode", "auto") ?: "auto"
        followUp = prefs.getBoolean("follow", true)

        statusDot = findViewById(R.id.statusDot)
        subtitle = findViewById(R.id.subtitle)
        findViewById<TextView>(R.id.reconnect).setOnClickListener { reconnect() }

        val content = findViewById<FrameLayout>(R.id.content)
        chatView = layoutInflater.inflate(R.layout.view_chat, content, false)
        val filesView = layoutInflater.inflate(R.layout.view_files, content, false)
        val toolsView = layoutInflater.inflate(R.layout.view_tools, content, false)
        val setupView = layoutInflater.inflate(R.layout.view_setup, content, false)
        views = arrayOf(chatView, filesView, toolsView, setupView)
        for (v in views) {
            v.visibility = View.GONE
            content.addView(v)
        }

        tabs = arrayOf(
            findViewById(R.id.tab0), findViewById(R.id.tab1),
            findViewById(R.id.tab2), findViewById(R.id.tab3),
        )
        for (i in tabs.indices) tabs[i].setOnClickListener { setTab(i) }

        bindChat()
        bindFiles(filesView)
        bindTools(toolsView)
        bindSetup(setupView)
        setTab(0)
        reconnect()
    }

    override fun onDestroy() {
        pollThread?.interrupt()
        io.shutdownNow()
        super.onDestroy()
    }

    // ---------- wiring ----------

    private fun bindChat() {
        chatList = chatView.findViewById(R.id.chatList)
        chatAdapter = ChatAdapter(this, messages)
        chatList.adapter = chatAdapter
        input = chatView.findViewById(R.id.input)
        sendBtn = chatView.findViewById(R.id.sendBtn)
        stopBtn = chatView.findViewById(R.id.stopBtn)
        banner = chatView.findViewById(R.id.banner)
        bannerTitle = chatView.findViewById(R.id.bannerTitle)
        bannerMsg = chatView.findViewById(R.id.bannerMsg)
        followSwitch = chatView.findViewById(R.id.followSwitch)
        chipAuto = chatView.findViewById(R.id.chipAuto)
        chipDefault = chatView.findViewById(R.id.chipDefault)
        chipPlan = chatView.findViewById(R.id.chipPlan)

        sendBtn.setOnClickListener { doSend() }
        stopBtn.setOnClickListener { doStop() }
        chipAuto.setOnClickListener { setMode("auto") }
        chipDefault.setOnClickListener { setMode("default") }
        chipPlan.setOnClickListener { setMode("plan") }
        followSwitch.isChecked = followUp
        followSwitch.setOnCheckedChangeListener { _, b ->
            followUp = b
            prefs.edit().putBoolean("follow", b).apply()
            if (::followSwitch2.isInitialized) followSwitch2.isChecked = b
        }
        chatView.findViewById<TextView>(R.id.bannerCopy).setOnClickListener { copyText(BOOTSTRAP) }
        updateChips()
        updateRunButtons()
    }

    private fun bindFiles(v: View) {
        fileAdapter = FileAdapter(this) { f -> onFileTap(f) }
        v.findViewById<ListView>(R.id.fileList).adapter = fileAdapter
        pathText = v.findViewById(R.id.pathText)
        v.findViewById<TextView>(R.id.upBtn).setOnClickListener { goUp() }
        v.findViewById<TextView>(R.id.reloadFiles).setOnClickListener { loadFiles(filePath) }
    }

    private fun bindTools(v: View) {
        toolAdapter = ToolAdapter(this) { c -> install(c) }
        v.findViewById<ListView>(R.id.toolList).adapter = toolAdapter
        logScroll = v.findViewById(R.id.logScroll)
        logText = v.findViewById(R.id.logText)
        v.findViewById<TextView>(R.id.reloadTools).setOnClickListener { loadCatalog() }
    }

    private fun bindSetup(v: View) {
        hostField = v.findViewById(R.id.hostField)
        portField = v.findViewById(R.id.portField)
        healthText = v.findViewById(R.id.healthText)
        followSwitch2 = v.findViewById(R.id.followSwitch2)

        hostField.setText(prefs.getString("host", "127.0.0.1"))
        portField.setText(prefs.getInt("port", 8787).toString())
        v.findViewById<TextView>(R.id.setupSteps).text = SETUP_STEPS
        v.findViewById<TextView>(R.id.versionText).text = "Agy Mobile · $BUILD_STAMP"
        followSwitch2.isChecked = followUp
        followSwitch2.setOnCheckedChangeListener { _, b ->
            followUp = b
            prefs.edit().putBoolean("follow", b).apply()
            followSwitch.isChecked = b
        }
        v.findViewById<TextView>(R.id.saveBtn).setOnClickListener { saveEndpoint() }
        v.findViewById<TextView>(R.id.updateBtn).setOnClickListener { checkUpdate() }
        v.findViewById<TextView>(R.id.copySetup).setOnClickListener {
            copyText("bash ~/agy-mobile/setup-termux.sh && bash ~/agy-mobile/start-bridge.sh")
        }
        v.findViewById<TextView>(R.id.openTermux).setOnClickListener { openTermux() }
        v.findViewById<TextView>(R.id.clearChat).setOnClickListener {
            messages.clear()
            flushUi()
            toast("Chat cleared")
        }
        v.findViewById<TextView>(R.id.reconnectBtn).setOnClickListener { reconnect() }
    }

    // ---------- tabs ----------

    private fun setTab(i: Int) {
        tab = i
        for (k in views.indices) views[k].visibility = if (k == i) View.VISIBLE else View.GONE
        for (k in tabs.indices) {
            tabs[k].setTextColor(c(if (k == i) R.color.accent else R.color.fg_dim))
        }
        if (i == 1 && fileAdapter.items.isEmpty()) loadFiles(".")
        if (i == 2 && toolAdapter.items.isEmpty()) loadCatalog()
    }

    // ---------- bridge ----------

    private fun reconnect() {
        pollThread?.interrupt()
        since = 0
        val t = Thread {
            while (!Thread.currentThread().isInterrupted) {
                try {
                    val h = bridge.health()
                    main.post { onHealth(h) }
                    while (!Thread.currentThread().isInterrupted) {
                        val (events, last) = bridge.events(since, 20)
                        if (last > since) since = last
                        if (events.isNotEmpty()) main.post { applyEvents(events) }
                    }
                } catch (e: Exception) {
                    val reason = e.message ?: "offline"
                    main.post { onOffline(reason) }
                    try {
                        Thread.sleep(3000)
                    } catch (ie: InterruptedException) {
                        break
                    }
                }
            }
        }
        t.isDaemon = true
        t.start()
        pollThread = t
    }

    private fun onHealth(h: Health) {
        connected = true
        statusDot.setTextColor(c(R.color.ok))
        subtitle.text = if (h.agy) "bridge up · agy ${h.agyVersion}" else "bridge up · agy not found"
        banner.visibility = View.GONE
        healthText.text = "workspace ${h.workspace} · proot ${h.proot} · agy ${h.agyVersion}"
        if (toolAdapter.items.isEmpty()) loadCatalog()
    }

    private fun onOffline(reason: String) {
        connected = false
        statusDot.setTextColor(c(R.color.bad))
        subtitle.text = "bridge offline"
        banner.visibility = View.VISIBLE
        bannerTitle.text = "Bridge not reachable at ${bridge.host}:${bridge.port}"
        bannerMsg.text = reason
    }

    private fun applyEvents(events: List<AgentEvent>) {
        var changed = false
        for (e in events) {
            when (e.type) {
                "message" -> {
                    val last = messages.lastOrNull()
                    if (last != null && last.role == "agent" && last.run == e.run) {
                        messages[messages.size - 1] = last.copy(text = last.text + e.text)
                    } else {
                        messages.add(Msg("agent", e.text, e.run))
                    }
                    changed = true
                }
                "tool" -> { messages.add(Msg("tool", e.text, e.run)); changed = true }
                "stdout" -> {
                    messages.add(Msg("system", e.text, e.run))
                    appendLog(e.text)
                    changed = true
                }
                "stderr", "error" -> { messages.add(Msg("error", e.text, e.run)); changed = true }
                "auth" -> {
                    messages.add(Msg("auth", e.text, e.run))
                    banner.visibility = View.VISIBLE
                    bannerTitle.text = "Sign-in needed"
                    bannerMsg.text = e.text
                    copyText(e.text)
                    changed = true
                }
                "state" -> if (!running) {
                    running = true
                    updateRunButtons()
                }
                "exit" -> {
                    running = false
                    activeRun = ""
                    updateRunButtons()
                }
            }
        }
        if (messages.size > 400) messages.subList(0, messages.size - 400).clear()
        if (changed) flushUi()
    }

    private fun flushUi() {
        if (flushPending) return
        flushPending = true
        main.postDelayed({
            flushPending = false
            chatAdapter.notifyDataSetChanged()
            if (tab == 0 && chatList.count > 0) {
                val last = chatList.lastVisiblePosition
                if (last >= chatList.count - 3) chatList.setSelection(chatList.count - 1)
            }
        }, 60)
    }

    private fun doSend() {
        val text = input.text.toString().trim()
        if (text.isEmpty() || running) return
        input.setText("")
        messages.add(Msg("you", text, ""))
        flushUi()
        running = true
        updateRunButtons()
        val m = mode
        val f = followUp
        io.execute {
            try {
                activeRun = bridge.startRun(text, m, f)
            } catch (e: Exception) {
                main.post {
                    messages.add(Msg("error", "could not start: ${e.message}", ""))
                    running = false
                    updateRunButtons()
                    flushUi()
                }
            }
        }
    }

    private fun doStop() {
        val id = activeRun
        if (id.isEmpty()) return
        io.execute {
            try {
                bridge.stopRun(id)
            } catch (e: Exception) {
                main.post { toast("stop failed: ${e.message}") }
            }
        }
    }

    private fun updateRunButtons() {
        sendBtn.visibility = if (running) View.GONE else View.VISIBLE
        stopBtn.visibility = if (running) View.VISIBLE else View.GONE
    }

    private fun setMode(m: String) {
        mode = m
        prefs.edit().putString("mode", m).apply()
        updateChips()
    }

    private fun updateChips() {
        val chips = mapOf("auto" to chipAuto, "default" to chipDefault, "plan" to chipPlan)
        for ((k, chip) in chips) {
            val on = k == mode
            chip.setBackgroundResource(if (on) R.drawable.bg_chip_on else R.drawable.bg_chip)
            chip.setTextColor(c(if (on) R.color.bg else R.color.fg_dim))
        }
    }

    // ---------- files ----------

    private fun loadFiles(path: String) {
        io.execute {
            try {
                val list = bridge.files(path)
                main.post {
                    filePath = path
                    pathText.text = "/" + path
                    fileAdapter.items.clear()
                    fileAdapter.items.addAll(list)
                    fileAdapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                main.post { toast("files: ${e.message}") }
            }
        }
    }

    private fun goUp() {
        if (filePath == "." || filePath.isEmpty()) return
        val parent = filePath.substringBeforeLast('/', ".")
        loadFiles(if (parent.isEmpty()) "." else parent)
    }

    private fun onFileTap(f: FileEntry) {
        if (f.dir) {
            loadFiles(if (filePath == ".") f.name else "$filePath/${f.name}")
            return
        }
        val path = if (filePath == ".") f.name else "$filePath/${f.name}"
        io.execute {
            try {
                val text = bridge.fileText(path)
                main.post { showFile(path, text) }
            } catch (e: Exception) {
                main.post { toast("open: ${e.message}") }
            }
        }
    }

    private fun showFile(path: String, text: String) {
        val tv = TextView(this)
        tv.text = text.ifBlank { "(empty)" }
        tv.setTextColor(c(R.color.fg))
        tv.textSize = 11f
        tv.setPadding(24, 16, 24, 16)
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this)
            .setTitle(path)
            .setView(sv)
            .setPositiveButton("Close", null)
            .show()
    }

    // ---------- tools ----------

    private fun loadCatalog() {
        io.execute {
            try {
                val list = bridge.catalog()
                main.post {
                    toolAdapter.items.clear()
                    toolAdapter.items.addAll(list)
                    toolAdapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                main.post { toast("catalog: ${e.message}") }
            }
        }
    }

    private fun install(c: CatalogItem) {
        logScroll.visibility = View.VISIBLE
        logText.text = "installing ${c.name}…\n"
        io.execute {
            try {
                bridge.install(c.id)
                main.post { toast("started: ${c.name}") }
            } catch (e: Exception) {
                main.post { toast("install: ${e.message}") }
            }
        }
    }

    private fun appendLog(line: String) {
        val cur = logText.text.toString()
        val next = (cur + line + "\n").takeLast(6000)
        logText.text = next
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- setup ----------

    private fun saveEndpoint() {
        val host = hostField.text.toString().trim().ifEmpty { "127.0.0.1" }
        val port = portField.text.toString().toIntOrNull() ?: 8787
        prefs.edit().putString("host", host).putInt("port", port).apply()
        bridge.host = host
        bridge.port = port
        messages.clear()
        flushUi()
        reconnect()
        toast("Connecting to $host:$port")
    }

    private fun checkUpdate() {
        io.execute {
            try {
                val r = bridge.update()
                main.post { toast(if (r.isBlank()) "no update published" else r.take(160)) }
            } catch (e: Exception) {
                main.post { toast("update: ${e.message}") }
            }
        }
    }

    // ---------- helpers ----------

    private fun copyText(s: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("agy", s))
        toast("Copied")
    }

    private fun openTermux() {
        val i = Intent(Intent.ACTION_MAIN).apply {
            setClassName("com.termux", "com.termux.app.TermuxActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(i)
        } catch (e: Exception) {
            toast("Termux is not installed")
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        private const val SETUP_STEPS =
            "1. Install Termux (F-Droid)\n" +
            "2. mkdir -p ~/agy-mobile\n" +
            "   copy setup-termux.sh + bridge.py there\n" +
            "3. bash ~/agy-mobile/setup-termux.sh\n" +
            "4. bash ~/agy-mobile/start-bridge.sh\n" +
            "5. proot-distro login debian -- agy\n" +
            "   (sign in to Google once)"
    }
}
