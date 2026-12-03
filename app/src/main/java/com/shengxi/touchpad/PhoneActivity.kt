package com.shengxi.touchpad

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Build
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
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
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

    // ---- 蓝牙（HID）模式 ----
    // 和局域网是两条互斥的路：开着蓝牙时局域网停掉，避免两套同时发指令。
    // 状态用 Int 而不是 HidLink.State：Android 8 及以下连 HidLink 这个类都不该被加载。
    private var hid: HidLink? = null
    private var hidTr: HidTranslator? = null
    private var btMode = false
    private var btState = 0          // 0 关 1 连接中 2 已连接 3 出错
    private var btName = ""
    /** 上次把手机切成"可被发现"的时刻（elapsedRealtime），切回前台时判断要不要续期 */
    private var armedAt = 0L
    /** 正在配对的那台设备的 MAC。蓝牙配对是异步的，只能靠地址认领结果 */
    private var pendingBond = ""
    /** 搜索对话框相关的活控件，关窗时要一起清掉 */
    private var scanDlg: AlertDialog? = null
    private lateinit var tvBt: TextView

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

        tvBt = findViewById(R.id.tv_bt)
        buildKeys()

        // 蓝牙模块只在 Android 9+ 存在。低版本连这个类都不实例化，
        // 否则 HidLink 里的 BluetoothHidDevice 引用会让老系统在类加载时就崩。
        //
        // 注意这里**不再自己 new**：会话是进程级的（HidSession），界面只是它的显示器。
        // 这样退出界面不会注销注册，回来还是连着的状态。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val h = HidSession.ensure(applicationContext)
            val tr = HidSession.tr
            tr?.onUnsupported = { msg ->
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
            // Activity 每次进来重新挂回调，走的时候摘掉，避免留着已死的界面
            HidSession.onChanged = { st, text ->
                runOnUiThread { onBtState(st, text) }
            }
            // 注册完成那一刻才把手机切成"可被发现"，顺序不能反
            h.onRegisteredIdle = {
                runOnUiThread { armDiscoverable(true) }
            }
            // 配对结果异步回来，认领到自己发起的那台才接着连
            h.onBonded = { dev ->
                runOnUiThread {
                    if (dev.address == pendingBond) {
                        pendingBond = ""
                        // 刚配完就发连接请求，对面还没把 keys 落盘，等一小下更稳
                        handler.postDelayed({ beginBt(dev) }, 800)
                    }
                }
            }
            hid = h
            hidTr = tr
            // 会话可能已经是连着的（刚从后台回来），先把 UI 对齐
            btState = HidSession.state
            btMode = btState != 0
            btName = HidSession.name
            updateBtBadge()
        }

        findViewById<View>(R.id.btn_bt).setOnClickListener {
            when {
                !btMode -> pickBtDevice()
                btState == 2 -> disconnectBt()
                // 还在等对面来连：点它给的是"怎么找"和"再开一次可被发现"，
                // 而不是直接断开 —— 用户卡住的时候最可能就是搜索超时了
                else -> btWaitMenu()
            }
        }

        pad = TouchPadView(this).apply {
            // 不做"两边都发"：iPad 上收到双份位移，光标会直接飞出去
            onEvent = { line -> sendCmd(line) }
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
            if (btMode) disconnectBt()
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
            if (btMode) disconnectBt()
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
            sendCmd("VOL|0")
            updateStatus()
        }
        bindRepeat(findViewById(R.id.btn_bri_down), "BRI|-1")
        bindRepeat(findViewById(R.id.btn_bri_up), "BRI|1")

        findViewById<Button>(R.id.btn_click).setOnClickListener {
            sendCmd("BC")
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
            sendCmd("BL")
            updateStatus()
        }
        // 系统级动作：不依赖手势注入，任何界面都有效，上滑返回桌面失败时用这个兜底
        findViewById<Button>(R.id.btn_home).setOnClickListener {
            sendCmd("HOME")
            updateStatus()
        }
        findViewById<Button>(R.id.btn_back).setOnClickListener {
            sendCmd("BACK")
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
            if (btMode) {
                disconnectBt()
                return@setOnClickListener
            }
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

    // ---------------- 蓝牙（HID）模式 ----------------

    private fun btConnected() = btMode && btState == 2

    /**
     * 在手机上主动搜索平板，点一下就配对 + 连上。
     *
     * 这条路比"让平板来找手机"顺得多，也是用户实测走通的那条：手机上点平板，
     * 配对完直接用，不用去 iPad 的辅助功能里绕一圈。
     *
     * 前提只有一个：平板那边要把「设置 → 蓝牙」这一页打开 —— iOS/iPadOS 只有在
     * 这个页面显示着的时候才对外可被发现，退了页面就搜不到了。
     */
    private fun scanBtDevices() {
        val h = hid ?: return
        if (h.adapter?.isEnabled != true) {
            Toast.makeText(this, "请先打开手机蓝牙", Toast.LENGTH_LONG).show()
            return
        }
        scanDlg?.dismiss()
        val found = ArrayList<BluetoothDevice>()
        val labels = ArrayList<String>()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)

        val tip = TextView(this).apply {
            setPadding(dp(18).toInt(), dp(14).toInt(), dp(18).toInt(), dp(4).toInt())
            setTextColor(GREY)
            textSize = 13f
            text = "① 先在平板上打开「设置 → 蓝牙」这一页，别退\n② 回来点「开始搜索」，搜到后点平板那一行"
        }
        val list = ListView(this).apply { this.adapter = adapter }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                tip,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                list,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(260).toInt()
                )
            )
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle("搜索附近的平板")
            .setView(box)
            .setPositiveButton("开始搜索", null)
            .setNeutralButton("让平板来找我", null)
            .setNegativeButton("关闭", null)
            .create()

        fun startScan() {
            labels.clear()
            found.clear()
            adapter.notifyDataSetChanged()
            tip.text = "正在搜索…（约 12 秒）"
            h.onFound = { dev ->
                // 自己会被搜到，跳过；同地址重复回调也跳过
                if (dev.address != h.adapter?.address &&
                    found.none { it.address == dev.address }
                ) {
                    found.add(dev)
                    labels.add(nameOf(dev))
                    adapter.notifyDataSetChanged()
                }
            }
            h.onDiscoveryDone = {
                tip.text = if (found.isEmpty()) {
                    "没搜到设备。确认平板「设置 → 蓝牙」页面是开着的，再点一次「开始搜索」"
                } else {
                    "搜到 ${found.size} 台，点你的平板那一行就行"
                }
            }
            if (!h.startDiscovery()) {
                tip.text = "搜索启动失败：确认手机蓝牙已打开、权限里允许了「附近的设备」"
            }
        }

        list.setOnItemClickListener { _, _, i, _ ->
            val dev = found.getOrNull(i) ?: return@setOnItemClickListener
            h.stopDiscovery()
            h.onFound = null
            h.onDiscoveryDone = null
            dlg.dismiss()
            pairAndConnect(dev)
        }

        dlg.setOnShowListener {
            // 三个按钮都自己接管：默认点击会关窗，这里要能反复搜
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { startScan() }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dlg.dismiss()
                beginBtAdvertise()
                btStepsDialog()
            }
            // 不自动搜：一次 inquiry 只有约 12 秒，而用户此刻还没去平板那边
            // 打开蓝牙页面，提前搜完只会搜到一屏无关设备
        }
        dlg.setOnDismissListener {
            h.stopDiscovery()
            h.onFound = null
            h.onDiscoveryDone = null
            scanDlg = null
        }
        scanDlg = dlg
        dlg.show()
    }

    /** 点中一台设备：没配过就发起配对，配好了直接连。 */
    private fun pairAndConnect(dev: BluetoothDevice) {
        val h = hid ?: return
        if (h.bondState(dev) == BluetoothDevice.BOND_BONDED) {
            beginBt(dev)
            return
        }
        pendingBond = dev.address
        Toast.makeText(
            this,
            "正在和「${nameOf(dev)}」配对。两边弹请求时都点「配对」",
            Toast.LENGTH_LONG
        ).show()
        if (!h.bond(dev)) {
            pendingBond = ""
            Toast.makeText(
                this,
                "发起配对失败。换成平板那一侧去搜这台手机试试",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun nameOf(dev: BluetoothDevice): String {
        val n = try {
            dev.name
        } catch (e: Exception) {
            null
        }
        return n?.takeIf { it.isNotBlank() } ?: dev.address
    }

    /**
     * 选一台**已配对**的设备来连。
     *
     * 为什么必须已经配对过：我们扮演的是蓝牙外设，不能凭空让对面冒出一个设备，
     * 得先在系统蓝牙里完成配对。iPad 这一步在「设置 → 辅助功能 → 触控 →
     * 辅助触控 → 设备 → 蓝牙设备」，不在普通的蓝牙列表里。
     *
     * 一台都没配过时不能就这么算了：用户最常见的情况就是"对面搜不到我"。
     * 所以要进"等对面来找我"模式，并且**必须**把手机切成可被发现，否则对方
     * 搜索列表里永远空着。
     */
    private fun pickBtDevice() {
        val h = hid
        if (h == null || !h.supported) {
            Toast.makeText(
                this,
                "这台手机的安卓版本不支持蓝牙键鼠（需要 Android 9 以上）",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (!btPermsOk()) {
            requestBtPermissions()
            return
        }
        val list = h.bondedDevices()
        if (list.isEmpty()) {
            // 一台都没配过：直接在手机这边搜平板，别让用户先去系统设置里折腾
            scanBtDevices()
            return
        }
        val names = list.map { nameOf(it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择要控制的设备")
            .setItems(names) { _, i -> beginBt(list[i]) }
            .setNeutralButton("搜索新设备") { _, _ -> scanBtDevices() }
            // 换过键鼠 App 之后这条是必须的：iPad 缓存的是旧 App 的服务记录，
            // 直接连会"显示已连接但光标不动"，得让它重新发现我们这一份
            .setPositiveButton("让平板来找我") { _, _ ->
                beginBtAdvertise()
                btStepsDialog()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 把手机切成"可被发现"，对面搜索时才能看到我们。
     *
     * 这是"对面搜不到"的头号原因：注册成键鼠只说明"我具备这个能力"，蓝牙默认
     * 是"可连接但不可被发现"，别人主动搜索时列表里是空的。必须额外开一次。
     *
     * 优先静默（setScanMode），不行才弹系统的"允许被搜索"对话框。
     */
    private fun armDiscoverable(loud: Boolean, allowDialog: Boolean = true) {
        val h = hid ?: return
        val name = h.selfName()
        if (h.makeDiscoverable(DISCOVER_SECONDS)) {
            armedAt = SystemClock.elapsedRealtime()
            showHint("可被发现中（5 分钟）：在设备蓝牙列表里找「$name」")
            if (loud) {
                Toast.makeText(this, "现在可以在设备上搜「$name」了", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (!allowDialog) return
        try {
            startActivity(
                Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVER_SECONDS)
            )
            armedAt = SystemClock.elapsedRealtime()
            showHint("手机上弹出了「允许被搜索」的询问，点允许之后在设备上找「$name」")
        } catch (e: Exception) {
            if (loud) {
                Toast.makeText(
                    this,
                    "请在系统蓝牙设置里手动打开「可被发现」",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** 连接步骤。只有"让平板来找手机"这条路才需要看，手机搜平板是点一下的事。 */
    private fun btStepsDialog() {
        val name = hid?.selfName() ?: "这台手机"
        AlertDialog.Builder(this)
            .setTitle("让平板连上这台手机")
            .setMessage(
                "手机这边已经就绪（可被发现 5 分钟）。\n\n" +
                    "平板要做的事只有一件：打开「设置 → 蓝牙」这一页，别退出去。\n" +
                    "iPadOS 只有在这一页显示的时候才对外可被发现，退出去就搜不到了。\n\n" +
                    "然后看列表里有没有「$name」，点它，两边弹请求都点「配对 / 允许」。\n\n" +
                    "更省事的办法：关掉这个窗口，点左上角 BT → 搜索附近的平板，\n" +
                    "在手机上直接点你的平板，配对完就能用，不用来回切。\n\n" +
                    "列表一直空的：点下面按钮重新开一次可被发现，平板离手机一米内再试。"
            )
            .setPositiveButton("再开一次可被发现") { _, _ -> armDiscoverable(true) }
            .setNegativeButton("知道了", null)
            .show()
    }

    /** 等待连接时点 BT：给"怎么找"和"再开一次"，而不是直接断掉。 */
    private fun btWaitMenu() {
        AlertDialog.Builder(this)
            .setTitle("蓝牙 · 等设备来找这台手机")
            .setItems(
                arrayOf(
                    "让手机重新可被发现（5 分钟）",
                    "看连接步骤",
                    "退出蓝牙模式"
                )
            ) { _, i ->
                when (i) {
                    0 -> {
                        if (hid?.isRegistered == true) {
                            armDiscoverable(true)
                        } else {
                            // 注册已经掉了（换过 App、系统收回），整条重来
                            beginBtAdvertise()
                        }
                    }

                    1 -> btStepsDialog()
                    else -> disconnectBt()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** Android 12 起，连接/扫描/可被发现是三件独立的事，缺一个就有功能哑掉。 */
    private fun btPermsOk(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE
        ).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun requestBtPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        requestPermissions(
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ),
            REQ_BT
        )
    }

    /** 只注册、不主动连，等 iPad 在蓝牙设置里点这台手机。 */
    private fun beginBtAdvertise() {
        val h = hid ?: return
        btMode = true
        btState = 1
        btName = ""
        autoReconnect = false
        link.disconnect()
        hidTr?.reset()
        closePanel()
        updateBtBadge()
        updateStatus()
        // 先起前台服务再注册：这样注册的那一刻就已经有保活，
        // 不会出现"刚连上就被系统回收进程"
        BtMouseService.start(this)
        h.start(null)
    }

    private fun beginBt(dev: BluetoothDevice) {
        val h = hid ?: return
        btMode = true
        btState = 1
        btName = try {
            dev.name ?: "设备"
        } catch (e: Exception) {
            "设备"
        }
        // 蓝牙接管时把局域网停掉：两套链路同时发指令，对面会收到双份位移
        autoReconnect = false
        link.disconnect()
        hidTr?.reset()
        closePanel()
        updateBtBadge()
        updateStatus()
        BtMouseService.start(this)
        h.start(dev)
    }

    /** 用户明确要退出蓝牙模式。这是唯一会真正注销 HID 注册的地方。 */
    private fun disconnectBt() {
        btMode = false
        btState = 0
        btName = ""
        hidTr?.reset()
        scanDlg?.dismiss()
        hid?.stop()
        BtMouseService.stop(this)
        updateBtBadge()
        updateStatus()
    }

    private fun onBtState(state: Int, text: String) {
        btState = state
        // 会话是进程级的，状态可能不是本界面发起的（例如通知栏/系统把服务停了），
        // 所以模式也跟着状态对齐，别出现"模式开着但会话已经没了"这种半死状态
        btMode = state != 0
        if (state == 2 && text.isNotEmpty()) btName = text
        if (state == 3 && text.isNotEmpty()) {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        }
        updateBtBadge()
        updateStatus()
    }

    /** 顶栏那个 BT 字：连上是绿的，连接中橙，出错红。 */
    private fun updateBtBadge() {
        if (!::tvBt.isInitialized) return
        tvBt.setTextColor(
            when {
                btState == 2 -> GREEN
                btState == 1 -> ORANGE
                btState == 3 -> RED
                else -> GREY
            }
        )
    }

    /**
     * 蓝牙模式下的键盘同步。
     *
     * 局域网模式能"整段覆盖"（KT 指令），蓝牙不行——对面只认按键。所以这里只
     * 处理末尾增删；中间插字会直接还原，因为按键表达不了"光标在哪"。
     * 中文也发不了：HID 键盘传的是"按了哪个物理键"，只能发英文数字符号。
     */
    private fun btSyncKb(now: String) {
        val tr = hidTr ?: return
        val old = kbMirror
        if (old == now) return
        when {
            now.length > old.length && now.startsWith(old) -> {
                val ins = now.substring(old.length)
                kbMirror = now
                if (ins.any { it.code > 127 }) {
                    Toast.makeText(
                        this,
                        "蓝牙模式只能打英文、数字和符号；中文请在 iPad 上切输入法打",
                        Toast.LENGTH_LONG
                    ).show()
                }
                tr.typeText(ins.filter { it.code <= 127 })
            }

            now.length < old.length && old.startsWith(now) -> {
                val del = old.length - now.length
                kbMirror = now
                repeat(del) { tr.tapBackspace() }
            }

            else -> {
                kbSyncing = true
                etKb.setText(old)
                etKb.setSelection(old.length)
                kbSyncing = false
                Toast.makeText(
                    this,
                    "蓝牙模式下只能在末尾增删，中间改字请先清空重打",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        showKbStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT) {
            if (btPermsOk()) {
                pickBtDevice()
            } else {
                Toast.makeText(
                    this,
                    "没有蓝牙权限，连不上设备。请到系统设置 → 应用 → 触控板 → 权限里允许「附近的设备」",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun updateStatus() {
        // 蓝牙链路没有"抬手滑一次"那种玩法，双指必须一帧一帧发
        if (::pad.isInitialized) pad.forceLive = btConnected()
        // 蓝牙模式下顶栏讲蓝牙的事，局域网的延迟数字在这里没有意义
        if (btMode) {
            when (btState) {
                1 -> {
                    setHead("蓝牙", null, GREY)
                    setStatus("蓝牙 · 等待设备连接…", GREY)
                    val me = hid?.selfName() ?: "这台手机"
                    showHint(
                        if (btName.isEmpty()) {
                            "可被发现中：在设备蓝牙列表里找「$me」并配对。找不到就点左上角 BT"
                        } else {
                            "正在连接 $btName，设备那边确认一下有没有弹出配对请求"
                        }
                    )
                }

                2 -> {
                    setHead("蓝牙", null, GREEN)
                    setStatus("蓝牙 · 已连接 $btName", GREEN)
                    showHint("已连 $btName（蓝牙）。局域网已暂停；点 BT 或右上角电源可断开")
                }

                3 -> {
                    setHead("蓝牙", null, RED)
                    setStatus("蓝牙 · 连接失败", RED)
                }

                else -> {
                    setHead("蓝牙", null, GREY)
                    setStatus("蓝牙 · 未连接", GREY)
                    showHint("")
                }
            }
            updateTouchHint()
            if (kbOpen) showKbStatus()
            return
        }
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
                showHint("平板可能换了 IP（连热点时最常见）。点「扫描」重新找一次；也可以直接填平板上显示的那个地址")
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
        if (btConnected() || link.isHealthy()) {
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
            sendCmd(cmd)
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
                    sendCmd(cmd)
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
        if (btMode) {
            hidTr?.tapBackspace()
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
        // 先记下要删多少个字：蓝牙只能发退格，得知道按几下
        val n = maxOf(etKb.length(), kbMirror.length)
        kbSyncing = true
        etKb.setText("")
        kbSyncing = false
        kbMirror = ""
        kbChars = 0
        if (btMode) {
            repeat(n) { hidTr?.tapBackspace() }
            showKbStatus()
            return
        }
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
        if (btMode) {
            btSyncKb(now)
            return
        }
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

    /**
     * 快捷按键：蓝牙连 iPad 时等同外接键盘 + 媒体键。
     *
     * 这里发的是 HID 用法码，不是"文字"——键位表完全照搬系统键盘，不经过输入法，
     * 也就不会像输入框那样要等组词。局域网模式没有键盘通道（平板收到的是手势重放），
     * 所以点了只给一句提示，不乱发。
     */
    private fun buildKeys() {
        val box = findViewById<LinearLayout>(R.id.keys_box)
        if (box.childCount > 0) return
        val rows = listOf(
            listOf("Esc" to "K|0|29", "Tab" to "K|0|2B", "⌫" to "K|0|2A", "↵" to "K|0|28"),
            listOf("↑" to "K|0|52", "↓" to "K|0|51", "←" to "K|0|50", "→" to "K|0|4F"),
            listOf("Home" to "K|0|4A", "End" to "K|0|4D", "PgUp" to "K|0|4B", "PgDn" to "K|0|4E"),
            listOf("⌘C" to "K|8|06", "⌘V" to "K|8|19", "⌘X" to "K|8|1B", "⌘Z" to "K|8|1D"),
            listOf("⌘A" to "K|8|04", "⌘F" to "K|8|09", "⌘W" to "K|8|1A", "⌘Tab" to "K|8|2B"),
            listOf("上一首" to "M|B6", "播放" to "M|CD", "下一首" to "M|B5", "静音" to "M|E2")
        )
        val m = dp(3).toInt()
        for (row in rows) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((label, cmd) in row) {
                val b = Button(this).apply {
                    text = label
                    textSize = if (label.length >= 3) 11f else 13f
                    isAllCaps = false
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    stateListAnimator = null
                    setBackgroundResource(R.drawable.bg_key)
                    setTextColor(getColor(R.color.text1))
                    setOnClickListener { fireKey(cmd) }
                }
                line.addView(
                    b,
                    LinearLayout.LayoutParams(0, dp(40).toInt(), 1f).apply {
                        setMargins(m, m, m, m)
                    }
                )
            }
            box.addView(line)
        }
    }

    private fun fireKey(cmd: String) {
        if (!btConnected()) {
            Toast.makeText(
                this,
                "这些键只在蓝牙连 iPad 时有效；局域网模式请在平板上直接操作",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        sendCmd(cmd)
    }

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

    /**
     * 所有指令的统一出口。
     *
     * 触控板、音量、亮度、主页、返回、点击，这些入口一个都不能漏走蓝牙——
     * 漏一个的表现是"触控板能用，但音量键按了没反应"，很难查。
     */
    private fun sendCmd(line: String) {
        lastSentLine = line
        if (btConnected()) hidTr?.handle(line) else link.send(line)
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
            appendLine("绑定同网段网卡：${link.boundToWifi}　VPN：${link.vpnActive}")
            appendLine("状态栏：${statusText.text}")
            appendLine("蓝牙模式：$btMode 状态=$btState 设备=$btName")
            appendLine("最后发出：${if (lastSentLine.isEmpty()) "无" else lastSentLine}")
            appendLine("----- 日志 -----")
            append(LinkLog.dump())
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("touchpad-diag", diag))
        Toast.makeText(this, "诊断信息已复制，直接发给我", Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        // 用户多半是刚从平板设置里切回来（说明没搜到）。这时候如果"可被发现"
        // 的窗口快过期了，就悄悄续一次 —— 不弹框，除非真的开不了。
        if (btMode && btState == 1 && hid?.isRegistered == true &&
            SystemClock.elapsedRealtime() - armedAt > DISCOVER_REFRESH_MS
        ) {
            armDiscoverable(false, allowDialog = false)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(stopScan)
        handler.removeCallbacks(refreshStatus)
        Discovery.stopListener()
        link.disconnect()
        // 这里**故意不注销蓝牙**：退出界面 ≠ 断开。手机放一边、界面退到后台，
        // 鼠标还得能用；回来时状态还在，不用重连。
        // 只把回调和搜索清掉，别让这个已经销毁的界面被会话引用着。
        HidSession.onChanged = null
        HidSession.tr?.onUnsupported = null
        hid?.onRegisteredIdle = null
        hid?.onBonded = null
        hid?.onFound = null
        hid?.onDiscoveryDone = null
        hid?.stopDiscovery()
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

        /** 申请蓝牙权限的请求码 */
        private const val REQ_BT = 101

        /**
         * 可被发现的时长。蓝牙规范里这个窗口有上限（系统一般封顶 300 秒），
         * 过期后必须重新开一次，否则对面又搜不到了。
         */
        private const val DISCOVER_SECONDS = 300

        /** 切回前台时，距离上次开可被发现超过这么久就静默续一次 */
        private const val DISCOVER_REFRESH_MS = 150_000L
    }
}
