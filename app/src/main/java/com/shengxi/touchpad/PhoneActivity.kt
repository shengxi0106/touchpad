package com.shengxi.touchpad

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** 手机端界面：触摸板 + 连接控制。只用局域网直连（UDP 优先，失败退 TCP）。 */
class PhoneActivity : Activity() {
    private lateinit var link: PhoneLink
    private lateinit var pad: TouchPadView
    /** 顶栏那个大数字：正常时是延迟毫秒，异常时换成短词（未连接 / 连接中 / 失联） */
    private lateinit var latencyText: TextView
    private lateinit var latencyUnit: TextView
    /** 完整状态句。界面不显示，只给长按诊断和读屏用 */
    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var hintText: TextView
    private lateinit var ipInput: EditText
    private lateinit var touchHint: TextView
    private lateinit var panel: View
    private lateinit var scrim: View

    // 横屏适配要用到的节点：转屏后按方向重新分配高度
    private lateinit var mainCol: View
    private lateinit var statusBar: View
    private lateinit var keyRow: LinearLayout
    private lateinit var touchArea: View
    private lateinit var touchIcon: View
    private lateinit var touchCenter: View
    /** 顶栏已应用的字号/颜色，用来避免每 400ms 重复触发重排 */
    private var headNumeric: Boolean? = null
    private var headColor: Int? = null
    /** 当前是不是横屏。updateTouchHint 每 400ms 调一次，要跟着方向换文案。 */
    private var landscape = false

    // ---- 小键盘面板 ----
    private lateinit var kbPanel: View
    private lateinit var etKb: EditText
    private lateinit var kbStatus: TextView
    private var kbOpen = false
    /**
     * 手机输入框内容的"影子"。
     *
     * 每次输入都和它比一次，算出"删了几个字、又打了什么"，只把这点差异发过去 ——
     * 不用每个按键都重发全文，几百字的长文本也不会撑爆 UDP 包。
     */
    private var kbMirror = ""
    /** 正在由代码改 EditText（不是用户打字），别把这次改动当成输入发出去。 */
    private var kbSyncing = false
    private var kbChars = 0

    private var panelOpen = false
    private var lastShownHint = ""
    private val handler = Handler(Looper.getMainLooper())

    private var connecting = false
    private var autoReconnect = true
    private var lastAttemptAt = 0L
    private var targetIp = ""
    private var lastError = ""
    private var lastSentLine = ""

    private val stopScan = Runnable {
        Discovery.stopListener()
        if (!link.isConnected()) setStatus("扫描结束，未发现请手动输入平板 IP", GREY)
    }

    private val refreshStatus = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (autoReconnect && targetIp.isNotEmpty() && !connecting &&
                !link.isConnected() && now - lastAttemptAt > 2500
            ) {
                attemptConnect(targetIp)
            }
            updateStatus()
            handler.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_phone)
        link = PhoneLink(this)
        latencyText = findViewById(R.id.tv_latency)
        latencyUnit = findViewById(R.id.tv_latency_unit)
        statusText = findViewById(R.id.tv_status)
        statusDot = findViewById(R.id.status_dot)
        hintText = findViewById(R.id.tv_hint)
        ipInput = findViewById(R.id.et_ip)
        touchHint = findViewById(R.id.tv_touch_hint)
        mainCol = findViewById(R.id.main_col)
        statusBar = findViewById(R.id.status_bar)
        keyRow = findViewById(R.id.key_row)
        touchArea = findViewById(R.id.touch_area)
        touchIcon = findViewById(R.id.iv_touch_icon)
        touchCenter = findViewById(R.id.touch_center)
        kbPanel = findViewById(R.id.kb_panel)
        etKb = findViewById(R.id.et_kb)
        kbStatus = findViewById(R.id.tv_kb_status)

        pad = TouchPadView(this).apply {
            onEvent = { line ->
                lastSentLine = line
                link.send(line)
            }
        }
        findViewById<FrameLayout>(R.id.touch_area).addView(
            pad,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // 长按顶栏复制诊断信息（含完整日志）。
        // 顶栏本身已经只剩延迟数字，完整状态句藏在 statusText 里，靠这里带出去。
        statusBar.setOnLongClickListener {
            copyDiag()
            true
        }

        // ---- 局域网：连接 ----
        findViewById<Button>(R.id.btn_connect).setOnClickListener {
            val ip = ipInput.text.toString().trim()
            if (ip.isEmpty()) {
                setStatus("请先扫描或输入平板 IP", RED)
                return@setOnClickListener
            }
            lastError = ""
            autoReconnect = true
            connecting = false
            attemptConnect(ip)
            closePanel()
        }

        findViewById<Button>(R.id.btn_scan).setOnClickListener {
            setStatus("扫描中（最多 8 秒）…", GREY)
            Discovery.startListener { name, ip ->
                runOnUiThread {
                    handler.removeCallbacks(stopScan)
                    Discovery.stopListener()
                    ipInput.setText(ip)
                    setStatus("发现设备：$name ($ip)，正在连接…", GREY)
                    autoReconnect = true
                    attemptConnect(ip)
                    closePanel()
                }
            }
            handler.postDelayed(stopScan, 8000)
        }

        // ---- 平板端系统控制：音量 / 静音 / 亮度 ----
        // 点一下走一步，按住不放连续调（音量要按十来下才到头，只给单击太难用）
        bindRepeat(findViewById(R.id.btn_vol_down), "VOL|-1")
        bindRepeat(findViewById(R.id.btn_vol_up), "VOL|1")
        findViewById<Button>(R.id.btn_mute).setOnClickListener {
            link.send("VOL|0")
            updateStatus()
        }
        bindRepeat(findViewById(R.id.btn_bri_down), "BRI|-1")
        bindRepeat(findViewById(R.id.btn_bri_up), "BRI|1")

        findViewById<Button>(R.id.btn_click).setOnClickListener {
            link.send("BC")
            updateStatus()
        }

        // ---- 小键盘 ----
        findViewById<Button>(R.id.btn_keyboard).setOnClickListener { openKb() }
        findViewById<Button>(R.id.btn_kb_close).setOnClickListener { closeKb() }
        findViewById<Button>(R.id.btn_kb_back).setOnClickListener { kbBackspace() }
        findViewById<Button>(R.id.btn_kb_enter).setOnClickListener { kbEnter() }
        findViewById<Button>(R.id.btn_kb_clear).setOnClickListener { kbClear() }
        etKb.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (kbSyncing || s == null) return
                // 中文输入法正在组词时，框里是"nihao"这种拼音，还没上屏。
                // 这时候发过去，平板上会先闪一串拼音再变成汉字，很难看。
                // 等候选词落定（组合区间消失）再同步，平板上直接出现汉字。
                if (BaseInputConnection.getComposingSpanStart(s) >= 0) return
                syncKb(s.toString())
            }
        })

        findViewById<Button>(R.id.btn_long).setOnClickListener {
            link.send("BL")
            updateStatus()
        }
        // 系统级动作：不依赖手势注入，任何界面都有效，上滑返回桌面失败时用这个兜底
        findViewById<Button>(R.id.btn_home).setOnClickListener {
            link.send("HOME")
            updateStatus()
        }
        findViewById<Button>(R.id.btn_back).setOnClickListener {
            link.send("BACK")
            updateStatus()
        }

        // 顶部「面板」按钮：把音量/亮度、模式、连接参数收到一个底部弹出面板里，
        // 主界面只留触摸区和四个操作键，触摸区高度能多出约 130dp
        panel = findViewById(R.id.controls_panel)
        scrim = findViewById(R.id.panel_scrim)
        findViewById<View>(R.id.btn_settings).setOnClickListener { openPanel() }
        findViewById<Button>(R.id.btn_panel_close).setOnClickListener { closePanel() }
        // 遮罩同时服务于快捷面板和小键盘，点哪儿都收
        scrim.setOnClickListener {
            if (panelOpen) closePanel()
            if (kbOpen) closeKb()
        }
        // 光标手感设置原来挂在顶部按钮上，现在挪进面板底部
        findViewById<View>(R.id.btn_more_settings).setOnClickListener {
            closePanel()
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<View>(R.id.btn_disconnect).setOnClickListener {
            autoReconnect = false
            connecting = false
            link.disconnect()
            setStatus("已断开", GREY)
            hintText.visibility = View.GONE
        }

        // ---- 恢复上次的配置 ----
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedIp = prefs.getString(KEY_IP, "").orEmpty()

        if (savedIp.isNotEmpty()) ipInput.setText(savedIp)

        // 第一次用（还没记录过平板 IP）直接把面板推出来：
        // 主界面只剩状态和触摸区，不弹面板的话用户不知道该从哪连接
        if (savedIp.isEmpty()) panel.post { if (!isFinishing) openPanel() }

        // 进来时可能已经是横屏（上一轮就是横着退出的），先按当前方向排一次
        applyOrientation()

        handler.post(refreshStatus)
    }

    /**
     * 转屏只重排版面，绝不重建 Activity。
     *
     * Manifest 里给这个 Activity 声明了 configChanges，所以旋转不会走 onCreate/onDestroy，
     * PhoneLink、socket、发送线程全都原样活着 —— 横竖屏来回转不会掉线。
     * 代价是资源不会重新加载，横屏要收窄的地方只能在这里手动改（dp 换算用当前 density）。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 转屏会掐断正在进行的触摸序列（没有 MOVE 也没有 UP），先替它收尾，
        // 否则"长按拖拽中"转屏会让平板一直挂着按住不放
        pad.abortGesture()
        applyOrientation()
        // 转屏时面板宽度变了，重新量一次高度，免得横屏把整个面板顶出屏幕上沿
        if (panelOpen) fitPanelHeight()
    }

    /**
     * 按屏幕方向重新分配高度。
     *
     * 横屏的手机只有 320~380dp 高，原来的固定开销（顶栏 52 + 键行 60 + 上下留白 22）
     * 会吃掉三分之一，触摸区被压成一条。这里把能省的全省：留白减半、键行 52→44、
     * 中央的大图标和 TOUCHPAD 角标直接藏起来，触摸区能回到 65%~70%。
     */
    private fun applyOrientation() {
        if (!::mainCol.isInitialized) return
        landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        mainCol.setPadding(
            px(if (landscape) 12 else 14), px(if (landscape) 6 else 10),
            px(if (landscape) 12 else 14), px(if (landscape) 8 else 12)
        )
        // 顶栏固定 44dp 高，垂直 padding 必须是 0：给了上下留白会把 19sp 的数字压扁
        statusBar.setPadding(px(if (landscape) 12 else 14), 0, px(8), 0)

        // 主操作键：横屏压到 44dp，仍远高于 48dp 的一半以上，单手按得到
        val keyH = px(if (landscape) 44 else 52)
        for (i in 0 until keyRow.childCount) {
            val child = keyRow.getChildAt(i)
            (child.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.height = keyH
                child.layoutParams = it
            }
        }
        (keyRow.layoutParams as? LinearLayout.LayoutParams)?.let {
            it.topMargin = px(if (landscape) 5 else 8)
            keyRow.layoutParams = it
        }
        (touchArea.layoutParams as? LinearLayout.LayoutParams)?.let {
            it.topMargin = px(if (landscape) 4 else 8)
            touchArea.layoutParams = it
        }

        // 高度紧张时先牺牲装饰物
        touchCenter.setPadding(px(26), 0, px(26), 0)

        touchHint.textSize = if (landscape) 12f else 13f
        touchHint.setLineSpacing(px(if (landscape) 3 else 7).toFloat(), 1f)
        touchHint.maxLines = if (landscape) 2 else Int.MAX_VALUE
        touchHint.ellipsize = if (landscape) TextUtils.TruncateAt.END else null

        // 黄提示条在横屏最多两行，否则一条长提示会把触摸区挤没
        hintText.maxLines = if (landscape) 2 else Int.MAX_VALUE
        hintText.ellipsize = if (landscape) TextUtils.TruncateAt.END else null
        hintText.setPadding(px(13), px(if (landscape) 6 else 9), px(13), px(if (landscape) 6 else 9))

        // 横屏本身只有 300 多 dp，再叠一个输入法就快没地方了：
        // 输入框压到 2 行以内，把高度让给系统输入法
        if (::etKb.isInitialized) {
            etKb.minLines = if (landscape) 1 else 2
            etKb.maxLines = if (landscape) 2 else 4
        }

        mainCol.requestLayout()
        updateTouchHint()
    }

    /**
     * 面板高度上限。
     *
     * 竖屏内容本来就比屏幕矮，用 wrap_content；横屏屏幕只有 300 多 dp，
     * 面板光内容就有 500dp，wrap_content 会把它顶出屏幕上沿（下对齐时向上溢出）。
     * 这里先按上限量一次，取「内容高」和「屏幕 88%」的较小值，剩下的靠 ScrollView 滚动。
     */
    private fun fitPanelHeight() {
        val lp = panel.layoutParams
        if (!landscape) {
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            panel.layoutParams = lp
            return
        }
        val max = (resources.displayMetrics.heightPixels * 0.88f).toInt()
        val wSpec = View.MeasureSpec.makeMeasureSpec(
            resources.displayMetrics.widthPixels - (24 * resources.displayMetrics.density).toInt(), View.MeasureSpec.AT_MOST
        )
        panel.measure(wSpec, View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST))
        lp.height = minOf(panel.measuredHeight, max)
        panel.layoutParams = lp
    }

    private fun attemptConnect(ip: String) {
        if (connecting) return
        connecting = true
        lastAttemptAt = SystemClock.uptimeMillis()
        targetIp = ip
        link.start(ip) { ok, msg ->
            runOnUiThread {
                connecting = false
                lastAttemptAt = SystemClock.uptimeMillis()
                if (ok) {
                    lastError = ""
                    getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY_IP, ip).apply()
                } else {
                    lastError = msg
                    if (!autoReconnect) setStatus(msg, RED)
                }
                updateStatus()
            }
        }
    }

    private fun updateStatus() {
        val latency = link.pingMs
        val failText = if (link.failedCount > 0) " · 失败 ${link.failedCount}" else ""
        val accDown = link.tabletAccReady == false
        val channel = "局域网·${link.modeText()}"

        when {
            connecting -> {
                setHead("连接中", null, GREY)
                setStatus("局域网 · 连接中…", GREY)
                showHint("")
            }

            // 握手成功过、但心跳停了：UDP 无连接状态，只能靠 PONG 判断真实存活
            link.isHealthy() && link.pongAgeMs() > 6000 -> {
                val sec = link.pongAgeMs() / 1000
                setHead("失联", null, RED)
                setStatus("已连接，但 $sec 秒没有心跳回应", ORANGE)
                showHint("平板没有心跳回应了。点右上角断开再连一次，或看平板是否还在接收")
            }

            link.isHealthy() -> {
                val color = latencyColor(latency)
                if (latency >= 0) setHead("$latency", "ms", color) else setHead("…", null, GREY)
                setStatus(
                    "$channel · " + (if (latency >= 0) "延迟 ${latency}ms" else "延迟测量中") +
                            " · 已发送 ${link.sentCount} 条$failText",
                    color
                )
                // 只有真的会让操作失效的问题才占用那条提示，其余一律不打扰
                showHint(
                    when {
                        accDown -> "平板无障碍没开，点击和滑动都不会生效"
                        link.sentCount == 0 && link.lastTxError.isNotEmpty() ->
                            "发送失败：${link.lastTxError}"
                        else -> ""
                    }
                )
            }

            link.isConnected() -> {
                setHead("无回应", null, ORANGE)
                setStatus("已连上但平板零回应$failText", ORANGE)
                showHint("平板一个字节都没回：可能是旧版 APK，或接收服务没启动")
            }

            autoReconnect && targetIp.isNotEmpty() && link.udpHandshakeFailed -> {
                setHead("无响应", null, ORANGE)
                setStatus("UDP 与 TCP 都没回应，重试中…$failText", ORANGE)
                showHint("检查平板 IP 是否正确、两台是否在同一 WiFi")
            }

            autoReconnect && targetIp.isNotEmpty() -> {
                setHead("重连中", null, ORANGE)
                setStatus("重连中…$failText", ORANGE)
                showHint("")
            }

            else -> {
                setHead("未连接", null, RED)
                setStatus(if (lastError.isEmpty()) "局域网 · 未连接" else "局域网 · $lastError", RED)
                showHint("")
            }
        }
        updateTouchHint()
        if (kbOpen) showKbStatus()
    }

    /**
     * 触摸区中央只在"还没连上"时给引导。
     *
     * 连上之后整块留白：手指要在这块区域上滑，任何压在上面的字都是干扰。
     * 想知道发送了多少条，长按顶栏看诊断即可。
     */
    private fun updateTouchHint() {
        if (!::touchCenter.isInitialized) return
        if (link.isHealthy()) {
            if (touchCenter.visibility != View.GONE) touchCenter.visibility = View.GONE
            return
        }
        if (touchCenter.visibility != View.VISIBLE) touchCenter.visibility = View.VISIBLE
        // 横屏只剩 300 多 dp，48dp 的图标会把引导文字顶出可视区
        touchIcon.visibility = if (landscape) View.GONE else View.VISIBLE

        val attempts = link.sentCount + link.failedCount
        val text = when {
            link.sentCount == 0 && attempts > 0 && link.lastTxError.isNotEmpty() ->
                "发不出去：${link.lastTxError}\n长按顶栏可复制日志"
            link.isConnected() -> "已连上，等平板回应…"
            landscape -> "未连接 · 点右上角连接平板"
            else -> "单指滑动 = 移动光标\n\n轻点 = 点击　长按 = 长按\n按住不放再移动 = 拖拽\n双指平移 = 滚动　双指开合 = 缩放\n\n点右上角图标连接平板"
        }
        if (touchHint.text != text) touchHint.text = text
    }

    private fun showHint(text: String) {
        if (text.isEmpty()) {
            hintText.visibility = View.GONE
            lastShownHint = ""
            return
        }
        hintText.text = text
        hintText.visibility = View.VISIBLE
        // 面板打开时遮住了主界面的提示条，用 Toast 补一份，否则按了没反应会以为坏了。
        // 只在文案变化时弹：updateStatus 每 400ms 调一次 showHint，不去重会连弹。
        if (panelOpen && text != lastShownHint) {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        }
        lastShownHint = text
    }

    // ---------------- 长按连发 ----------------

    private var repeatCmd: String? = null

    private val repeatTick = object : Runnable {
        override fun run() {
            val cmd = repeatCmd ?: return
            link.send(cmd)
            updateStatus()
            handler.postDelayed(this, 120)
        }
    }

    /**
     * 按下即执行一次，按住 400ms 后每 120ms 再执行一次。
     *
     * 用 OnTouchListener 而不是 ClickListener + LongClickListener：
     * 后者要等手指抬起才触发点击，长按又拿不到"松手"的时刻，没法停了连发。
     * 这里自己维护 pressed 状态，按钮的按下反馈照常。
     */
    private fun bindRepeat(view: View, cmd: String) {
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    link.send(cmd)
                    if (cmd.startsWith("BRI")) noteBrightnessPermission()
                    updateStatus()
                    repeatCmd = cmd
                    handler.removeCallbacks(repeatTick)
                    handler.postDelayed(repeatTick, 400)
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    repeatCmd = null
                    handler.removeCallbacks(repeatTick)
                    true
                }

                else -> false
            }
        }
    }

    /** 亮度是特殊权限，第一次点的时候提醒一句，免得用户以为按钮坏了。 */
    private var brightTipShown = false

    private fun noteBrightnessPermission() {
        if (brightTipShown) return
        brightTipShown = true
        showHint("调亮度需要平板先授权「修改系统设置」：在平板上点第 3 步")
    }

    // ---------------- 小键盘 ----------------

    private fun openKb() {
        if (kbOpen) return
        if (panelOpen) hidePanelInstant()
        kbOpen = true
        scrim.visibility = View.VISIBLE
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(160).start()
        kbPanel.visibility = View.VISIBLE
        kbPanel.alpha = 0f
        kbPanel.translationY = dp(26)
        kbPanel.animate().alpha(1f).translationY(0f).setDuration(200).start()
        showKbStatus()
        // 自动聚焦 + 弹输入法：打开就能打字，少点一次
        etKb.requestFocus()
        etKb.post {
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(etKb, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {
            }
        }
    }

    private fun closeKb() {
        if (!kbOpen) return
        kbOpen = false
        hideIme()
        scrim.animate().alpha(0f).setDuration(140)
            .withEndAction { scrim.visibility = View.GONE }.start()
        kbPanel.animate().alpha(0f).translationY(dp(26)).setDuration(160)
            .withEndAction { kbPanel.visibility = View.GONE }.start()
    }

    /** 两个底部面板互斥。被顶掉的那个不能走淡出动画，否则和另一个的淡入抢同一个遮罩。 */
    private fun hidePanelInstant() {
        panelOpen = false
        panel.animate().cancel()
        panel.visibility = View.GONE
        panel.alpha = 1f
    }

    private fun hideKbInstant() {
        kbOpen = false
        kbPanel.animate().cancel()
        kbPanel.visibility = View.GONE
        kbPanel.alpha = 1f
        hideIme()
    }

    private fun hideIme() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(etKb.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    /**
     * 退格：优先删手机输入框里的字，删完 TextWatcher 会把差异发出去，两边一起退；
     * 手机框已经空了，就直接让平板退一格——用来清掉平板输入框里原本就有的文字。
     */
    private fun kbBackspace() {
        val s = etKb.text
        if (s.isNotEmpty()) {
            var end = etKb.selectionEnd
            if (end <= 0) end = s.length
            val start = end - 1
            if (start in 0 until end) s.delete(start, end)
            return
        }
        link.send("KD|1")
        showKbStatus()
    }

    private fun kbEnter() {
        val s = etKb.text
        val at = etKb.selectionEnd.coerceIn(0, s.length)
        s.insert(at, "\n")
        etKb.setSelection(at + 1)
    }

    private fun kbClear() {
        kbSyncing = true
        etKb.setText("")
        kbSyncing = false
        kbMirror = ""
        kbChars = 0
        link.send("KC")
        showKbStatus()
    }

    /**
     * 把手机输入框的变化同步到平板。
     *
     * 先和"影子"比出公共前缀 + 公共后缀，中间那段就是这次改的地方：
     * del = 删了几个字，ins = 新打进去什么。
     *
     * 纯在末尾增删（绝大多数输入）只发这点差异，一个按键一个几十字节的包。
     * 在中间改字就没法用"删几个字"表达位置了——平板只知道"从光标往前删"，
     * 所以那种情况直接整段覆盖（KT），保证手机框里是什么、平板上就是什么。
     */
    private fun syncKb(now: String) {
        val old = kbMirror
        if (old == now) return
        var head = 0
        val maxHead = minOf(old.length, now.length)
        while (head < maxHead && old[head] == now[head]) head++
        var tail = 0
        val maxTail = minOf(old.length - head, now.length - head)
        while (tail < maxTail && old[old.length - 1 - tail] == now[now.length - 1 - tail]) tail++

        val del = old.length - head - tail
        val ins = now.substring(head, now.length - tail)
        kbMirror = now
        kbChars += ins.length

        val caret = etKb.selectionEnd
        val atEnd = caret < 0 || caret >= now.length
        val pureAppend = del == 0 && tail == 0
        val pureBackspace = ins.isEmpty() && head + del == old.length

        if (atEnd && (pureAppend || pureBackspace)) {
            if (del > 0) link.send("KD|$del")
            if (ins.isNotEmpty()) link.send("KI|" + b64(ins))
        } else {
            val c = if (caret < 0) now.length else caret.coerceIn(0, now.length)
            sendFull(now, c)
        }
        showKbStatus()
    }

    /**
     * 整段覆盖。
     *
     * 一次 KT 只带 180 字以内（中文 UTF-8 3 字节 → base64 后约 720 字节），
     * 这个尺寸塞进一个 UDP 包绰绰有余。再长就清空后分块插入 ——
     * 超过 1472 字节的 UDP 会被 IP 分片，任何一片丢了整条就没了，
     * 键盘输入不能赌这个。
     */
    private fun sendFull(text: String, caret: Int) {
        if (text.length <= KT_CHUNK) {
            link.send("KT|" + b64(text) + "|" + caret)
            return
        }
        link.send("KC")
        var i = 0
        while (i < text.length) {
            val end = minOf(text.length, i + KT_CHUNK)
            link.send("KI|" + b64(text.substring(i, end)))
            i = end
        }
    }

    private fun b64(s: String): String =
        Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private fun showKbStatus() {
        val text = when {
            !link.isConnected() -> "未连接 · 先连平板"
            // 写文字也是无障碍干的活，服务没开时打字不会有任何效果，必须说清楚
            link.tabletAccReady == false -> "平板无障碍未开，打字不会生效"
            kbChars <= 0 -> "已连接 · 实时同步"
            else -> "已输入 $kbChars 字"
        }
        if (kbStatus.text != text) kbStatus.text = text
        kbStatus.setTextColor(
            when {
                !link.isConnected() -> RED
                link.tabletAccReady == false -> ORANGE
                kbChars > 0 -> GREEN
                else -> 0xFF65758B.toInt()
            }
        )
    }

    // ---------------- 快捷面板 ----------------

    private fun dp(v: Int): Float = v * resources.displayMetrics.density

    private fun openPanel() {
        if (panelOpen) return
        if (kbOpen) hideKbInstant()
        panelOpen = true
        fitPanelHeight()
        scrim.visibility = View.VISIBLE
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(160).start()
        panel.visibility = View.VISIBLE
        panel.alpha = 0f
        panel.translationY = dp(26)
        panel.animate().alpha(1f).translationY(0f).setDuration(200).start()
    }

    private fun closePanel() {
        if (!panelOpen) return
        panelOpen = false
        // 先收键盘，否则输入框跟着消失时窗口会跳一下
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(panel.windowToken, 0)
        } catch (_: Exception) {
        }
        scrim.animate().alpha(0f).setDuration(140)
            .withEndAction { scrim.visibility = View.GONE }.start()
        panel.animate().alpha(0f).translationY(dp(26)).setDuration(160)
            .withEndAction { panel.visibility = View.GONE }.start()
    }

    override fun onBackPressed() {
        if (kbOpen) {
            closeKb()
            return
        }
        if (panelOpen) {
            closePanel()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /**
     * 顶栏只回答一个问题：现在通畅吗。
     *
     * 有延迟就显示数字（唯一的大字），没有就换成短词。通道名、发送条数、
     * 平板版本这些一个都不上界面 —— 它们只在出问题时才有意义，
     * 而这时候长按顶栏复制的诊断里有完整版。
     */
    private fun setHead(main: String, unit: String?, color: Int) {
        val numeric = unit != null
        if (latencyText.text != main) latencyText.text = main
        // 纯数字用大字，"未连接"这类短词用小一号，免得把 44dp 的顶栏撑满。
        // setTextSize 会触发重排，而这个方法每 400ms 调一次，必须去重。
        if (headNumeric != numeric) {
            headNumeric = numeric
            latencyText.setTextSize(if (numeric) 19f else 13f)
        }
        if (headColor != color) {
            headColor = color
            latencyText.setTextColor(color)
            // 小圆点跟着状态变色，余光就能看出好坏
            statusDot.backgroundTintList = ColorStateList.valueOf(color)
        }
        val unitText = unit ?: ""
        if (latencyUnit.text != unitText) latencyUnit.text = unitText
        val unitVis = if (unit == null) View.GONE else View.VISIBLE
        if (latencyUnit.visibility != unitVis) latencyUnit.visibility = unitVis
    }

    /** 局域网里 80ms 以内基本感觉不到，超过 200ms 才开始跟手变差。 */
    private fun latencyColor(ms: Long): Int = when {
        ms < 0 -> GREY
        ms <= 80 -> GREEN
        ms <= 200 -> ORANGE
        else -> RED
    }

    /** 完整状态句写进隐藏的 statusText，长按顶栏复制诊断时带出去。 */
    private fun setStatus(text: String, color: Int) {
        statusText.text = text
        statusText.setTextColor(color)
    }

    private fun localWifiIp(): String {
        return try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return "未知"
            val network = cm.activeNetwork ?: return "未连网"
            val props = cm.getLinkProperties(network) ?: return "未知"
            val ipv4 = props.linkAddresses
                .map { it.address }
                .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
            ipv4?.hostAddress ?: "未获取到 IPv4"
        } catch (e: Exception) {
            "获取失败"
        }
    }

    private fun copyDiag() {
        val diag = buildString {
            appendLine("===== 手机端诊断 =====")
            appendLine("本机 WiFi IP：${localWifiIp()}")
            appendLine("局域网目标 IP：${ipInput.text}")
            appendLine("传输方式：${link.modeText()}")
            appendLine("已发送：${link.sentCount} 条，失败 ${link.failedCount} 条")
            appendLine("握手：${link.handshakeOk}　延迟：${link.pingMs}ms")
            appendLine("平板版本：${link.tabletVersion}（${link.tabletName}）")
            appendLine("绑定 WiFi 网卡：${link.boundToWifi}　VPN：${link.vpnActive}")
            appendLine("状态栏：${statusText.text}")
            appendLine("最后发出：${if (lastSentLine.isEmpty()) "无" else lastSentLine}")
            appendLine("----- 日志 -----")
            append(LinkLog.dump())
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("touchpad-diag", diag))
        Toast.makeText(this, "诊断信息已复制，直接发给我", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        handler.removeCallbacks(stopScan)
        handler.removeCallbacks(refreshStatus)
        Discovery.stopListener()
        link.disconnect()
        super.onDestroy()
    }

    companion object {
        private const val PREFS = "touchpad"
        private const val KEY_IP = "last_ip"
        private const val GREEN = 0xFF3DDC97.toInt()
        private const val RED = 0xFFFF6B6B.toInt()
        private const val ORANGE = 0xFFF5A524.toInt()
        private const val GREY = 0xFFB6C2D3.toInt()

        /** 单条键盘命令最多带多少字。中文 1 字 3 字节，base64 后约 4 字节，180 字 ≈ 720 字节。 */
        private const val KT_CHUNK = 180
    }
}
