package com.shengxi.touchpad

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 把手机注册成一只标准蓝牙键鼠（HID Device 角色）。
 *
 * 和现有局域网链路是两件完全不同的事，务必分清：
 *
 * - 局域网链路（PhoneLink）是"我们自己的协议 + 对面装 App"，被控端要有程序接。
 * - 这里走的是蓝牙 HID：手机冒充成一只**标准蓝牙鼠标/键盘**，被控端（iPad、
 *   电脑、电视盒子）用的是系统自带驱动，那边什么都不用装，也不需要任何权限。
 *
 * 所以本类只做三件事：注册/注销、连/断、发报文。具体手势怎么变成报文在
 * HidTranslator 里，别混进来。
 *
 * 硬性前提：Android 9（API 28）起才有 BluetoothHidDevice，且厂商不能把这个
 * Profile 裁掉。裁掉的表现是 getProfileProxy 拿不到代理，或 registerApp 直接 false。
 */
class HidLink(private val context: Context) {

    enum class State { OFF, WAITING, CONNECTED, ERROR }

    /** (状态, 人类可读的说明) */
    var onState: ((State, String) -> Unit)? = null

    /**
     * 只在"注册完成、但还没连任何设备"时回调一次。
     *
     * 专供 PhoneActivity 把手机切成"可被发现"。为什么必须等这一刻：注册成功之前
     * SDP 记录还没挂上去，这时候就算被搜到，对面看到的也只是一台普通手机，
     * 不是键鼠。注册完成 → 记录就绪 → 再开可被发现，对面一问就能问出键鼠服务。
     */
    var onRegisteredIdle: (() -> Unit)? = null

    /** 已经注册成键鼠了吗。用来判断"要不要重新注册"还是"只要再开一次可被发现"。 */
    val isRegistered: Boolean get() = registered

    private val manager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private var hid: BluetoothHidDevice? = null
    private var target: BluetoothDevice? = null
    private var registered = false
    private var closing = false

    /** 待发的按键（modifier, usage）。见 [tapKey]。 */
    private val keyQueue = ArrayDeque<IntArray>()
    private var keyBusy = false

    /**
     * 主动注销后的"安静期"。
     *
     * 系统回给我们的 onAppStatusChanged(false) 是异步的，而且**自注销和被人抢走
     * 长得一模一样**。用户退出界面时我们主动注销，几毫秒后这个回调才到，
     * 如果不加时间窗就会弹一句"注册被系统收回"，纯属吓人。3 秒内一律不报。
     */
    private var quietUntil = 0L

    private val handler = Handler(Looper.getMainLooper())

    val supported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && manager?.adapter != null

    val adapter get() = manager?.adapter

    /** Android 12 起蓝牙相关操作要运行时授权，没有它连设备名都读不到。 */
    fun hasPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** 已配对的设备。用来让用户挑"要控制哪一台"。 */
    @SuppressLint("MissingPermission")
    fun bondedDevices(): List<BluetoothDevice> {
        if (!hasPermission()) return emptyList()
        val a = adapter ?: return emptyList()
        return try {
            a.bondedDevices?.toList().orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 本机蓝牙名。界面上要写出来，否则用户在设备列表里不知道该点哪个。 */
    @SuppressLint("MissingPermission")
    fun selfName(): String {
        val a = adapter ?: return "这台手机"
        return try {
            a.name?.takeIf { it.isNotBlank() } ?: "这台手机"
        } catch (e: Exception) {
            "这台手机"
        }
    }

    /**
     * 把手机切成"可被发现"，对面搜索时才能看到我们。
     *
     * 这里优先走 setScanMode（SCAN_MODE_CONNECTABLE_DISCOVERABLE = 23）：静默、
     * 不弹框、不打断用户。它在公开 SDK 里没有，但运行时框架里是有的，用反射调；
     * 老系统靠 BLUETOOTH_ADMIN、Android 12 起靠 BLUETOOTH_ADVERTISE 授权。
     *
     * @return true = 已经悄悄开好了；false = 走不通，调用方需要退回弹系统对话框
     */
    @SuppressLint("MissingPermission")
    fun makeDiscoverable(seconds: Int = 300): Boolean {
        val a = adapter ?: return false
        if (!a.isEnabled) return false
        return try {
            val m = a.javaClass.getMethod(
                "setScanMode",
                Integer.TYPE,
                Integer.TYPE
            )
            m.invoke(a, SCAN_MODE_CONNECTABLE_DISCOVERABLE, seconds) == true
        } catch (e: Throwable) {
            false
        }
    }

    /** 当前是否处于可被发现状态。没权限就按"不知道"处理，返回 true 不打断流程。 */
    @SuppressLint("MissingPermission")
    fun isDiscoverable(): Boolean {
        val a = adapter ?: return false
        return try {
            a.scanMode == SCAN_MODE_CONNECTABLE_DISCOVERABLE
        } catch (e: Exception) {
            true
        }
    }

    // ---------------- 主动搜索 / 配对（手机找平板这条路） ----------------
    //
    // 为什么必须有这条路：用户实测最顺的是"在手机上蓝牙列表里点平板"，
    // 不用去 iPad 的辅助功能里绕。这条路要在 App 里做三件事：
    // 搜（inquiry）→ 配对（createBond）→ 连（connect）。

    /** 搜到一台，可能重复回调，调用方按 address 去重。 */
    var onFound: ((BluetoothDevice) -> Unit)? = null

    /** 一轮搜索结束（没搜到东西时靠它解围，否则界面一直转）。 */
    var onDiscoveryDone: (() -> Unit)? = null

    /** 配对成功。只给一次，配对完调用方自己去连。 */
    var onBonded: ((BluetoothDevice) -> Unit)? = null

    private var discovering = false
    private var receiverOn = false

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val d = deviceOf(intent) ?: return
                    handler.post { onFound?.invoke(d) }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val d = deviceOf(intent) ?: return
                    val st = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    if (st == BluetoothDevice.BOND_BONDED) {
                        handler.post { onBonded?.invoke(d) }
                    }
                }

                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    discovering = false
                    handler.post { onDiscoveryDone?.invoke() }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceOf(intent: Intent): BluetoothDevice? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 开始搜索附近的经典蓝牙设备。
     *
     * 注意 Android 12 起搜索要 BLUETOOTH_SCAN，缺了就是静默失败（列表永远空）。
     * 系统一侧还有限制：一次 inquiry 大约 12 秒，结束后要重开一次。
     */
    @SuppressLint("MissingPermission")
    fun startDiscovery(): Boolean {
        val a = adapter ?: return false
        if (!a.isEnabled) {
            emit(State.ERROR, "蓝牙是关着的，请先打开蓝牙")
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            emit(State.ERROR, "缺少蓝牙搜索权限")
            return false
        }
        registerReceiver()
        return try {
            if (a.isDiscovering) a.cancelDiscovery()
            val ok = a.startDiscovery()
            discovering = ok
            ok
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 只停搜索、不注销广播接收器。
     *
     * 这点很关键：点中一台设备后要立刻发起配对，而配对结果是异步回来的
     * （ACTION_BOND_STATE_CHANGED）。接收器如果跟着搜索一起注销，配对成功的
     * 那一刻就没人接，界面会永远停在"正在配对"。
     */
    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        discovering = false
        try {
            adapter?.cancelDiscovery()
        } catch (_: Exception) {
        }
    }

    val isDiscovering: Boolean get() = discovering

    /** 发起配对。已经有配对的直接返回 true。 */
    @SuppressLint("MissingPermission")
    fun bond(dev: BluetoothDevice): Boolean {
        return try {
            if (dev.bondState == BluetoothDevice.BOND_BONDED) return true
            // 搜索还在跑的话先停：inquiry 期间配对成功率很低
            if (adapter?.isDiscovering == true) adapter?.cancelDiscovery()
            dev.createBond()
        } catch (e: Exception) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun bondState(dev: BluetoothDevice): Int = try {
        dev.bondState
    } catch (e: Exception) {
        BluetoothDevice.BOND_NONE
    }

    private fun registerReceiver() {
        if (receiverOn) return
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(btReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(btReceiver, f)
            }
            receiverOn = true
        } catch (e: Exception) {
        }
    }

    private fun unregisterReceiver() {
        if (!receiverOn) return
        try {
            context.unregisterReceiver(btReceiver)
        } catch (_: Exception) {
        }
        receiverOn = false
    }

    /**
     * @param device 要主动连接的设备。传 null 表示"只注册、不主动连"，
     *               等对面（iPad）在蓝牙设置里连过来 —— 换过键鼠 App 之后
     *               必须走这条路：对面缓存的是旧 App 的服务记录，得让它重新发现我们。
     */
    @SuppressLint("MissingPermission")
    fun start(device: BluetoothDevice?) {
        if (!supported) {
            emit(State.ERROR, "这台手机不支持蓝牙键鼠外设（需要 Android 9 以上）")
            return
        }
        if (!hasPermission()) {
            emit(State.ERROR, "缺少蓝牙权限，请允许后重试")
            return
        }
        val a = adapter
        if (a == null) {
            emit(State.ERROR, "没有找到蓝牙模块")
            return
        }
        if (!a.isEnabled) {
            emit(State.ERROR, "蓝牙是关着的，请先打开蓝牙")
            return
        }

        stopQuietly()
        closing = false
        registerReceiver()
        target = device
        emit(
            State.WAITING,
            if (device == null) "已就绪，请在 iPad 上连接这台手机" else "正在注册键鼠…"
        )

        val ok = try {
            a.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            emit(State.ERROR, "这台手机的系统没有开放蓝牙键鼠外设（厂商可能裁掉了）")
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        closing = true
        quietUntil = SystemClock.elapsedRealtime() + 3000L
        val dev = target
        try {
            if (registered) hid?.disconnect(dev)
        } catch (_: Exception) {
        }
        stopQuietly()
        unregisterReceiver()
        emit(State.OFF, "")
    }

    private fun stopQuietly() {
        try {
            if (registered) hid?.unregisterApp()
        } catch (_: Exception) {
        }
        registered = false
        try {
            adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
        } catch (_: Exception) {
        }
        hid = null
        if (closing) target = null
    }

    // ---------------- 发报文 ----------------

    /**
     * @param buttons 位掩码：1 左键、2 右键、4 中键
     * @param dx dy   相对位移，必须在 -127..127。超出要由调用方拆包。
     * @param wheel   垂直滚轮，正数 = 内容向上（往后滚）
     * @param pan     水平滚轮，正数 = 内容向右
     */
    @SuppressLint("MissingPermission")
    fun mouse(buttons: Int, dx: Int, dy: Int, wheel: Int, pan: Int): Boolean {
        val dev = target ?: return false
        val h = hid ?: return false
        if (!registered) return false
        val px = dx.coerceIn(-127, 127)
        val py = dy.coerceIn(-127, 127)
        val report = byteArrayOf(
            (buttons and 0x07).toByte(),
            px.toByte(),
            py.toByte(),
            wheel.coerceIn(-127, 127).toByte(),
            pan.coerceIn(-127, 127).toByte()
        )
        return try {
            h.sendReport(dev, REPORT_MOUSE, report)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 按一次键。按下保持 [KEY_HOLD_MS] 再抬起，抬起后隔 [KEY_GAP_MS] 才允许下一个键。
     *
     * 为什么要"保持"这么久、还要排队：HID 的中断通道传的是**状态快照**，不是消息队列。
     * 对面每 11~15ms 来读一次，如果按下和抬起两次写入落在同一个读取周期里，它只看到
     * 最后那份（全 0 = 没按），键就凭空消失了。原来这里只保持 12ms，正好踩在这条线上——
     * 鼠标位移照常（连续量，丢一帧看不出来），但主页、捏合这类"按一下"全都按不动。
     *
     * 排队是为了连点：两个键挨得太近会互相覆盖，前一个的按下会被后一个冲掉。
     */
    fun tapKey(modifier: Int, usage: Int) {
        if (keyQueue.size > 8) return          // 手抖连点不排队，别让它越积越长
        keyQueue.addLast(intArrayOf(modifier, usage))
        if (!keyBusy) pumpKey()
    }

    private fun pumpKey() {
        val k = keyQueue.removeFirstOrNull()
        if (k == null) {
            keyBusy = false
            return
        }
        if (!sendKey(k[0], k[1])) {
            // 没连上/注册失效：清空队列，别让后面的一直空转
            keyBusy = false
            keyQueue.clear()
            return
        }
        keyBusy = true
        handler.postDelayed({
            sendKey(0, 0)
            handler.postDelayed({ pumpKey() }, KEY_GAP_MS)
        }, KEY_HOLD_MS)
    }

    /** 断开/复位时把没发完的键丢掉，免得重连后冒出一串鬼按键。 */
    fun clearKeys() {
        keyQueue.clear()
        keyBusy = false
        handler.post { sendKey(0, 0) }
    }

    @SuppressLint("MissingPermission")
    fun sendKey(modifier: Int, usage: Int): Boolean {
        val dev = target ?: return false
        val h = hid ?: return false
        if (!registered) return false
        val report = byteArrayOf(
            (modifier and 0xFF).toByte(),
            0,
            (usage and 0xFF).toByte(),
            0, 0, 0, 0, 0
        )
        return try {
            h.sendReport(dev, REPORT_KEY, report)
        } catch (e: Exception) {
            false
        }
    }

    /** 消费者控制（音量）。usage 0xE9 增大、0xEA 减小。 */
    @SuppressLint("MissingPermission")
    fun tapConsumer(usage: Int) {
        if (!sendConsumer(usage)) return
        // 和键盘同理：24ms 太短，会被对面的读取周期整个跳过。保持 60ms。
        handler.postDelayed({ sendConsumer(0) }, KEY_HOLD_MS)
    }

    @SuppressLint("MissingPermission")
    private fun sendConsumer(usage: Int): Boolean {
        val dev = target ?: return false
        val h = hid ?: return false
        if (!registered) return false
        val report = byteArrayOf((usage and 0xFF).toByte(), ((usage shr 8) and 0xFF).toByte())
        return try {
            h.sendReport(dev, REPORT_CONSUMER, report)
        } catch (e: Exception) {
            false
        }
    }

    // ---------------- 注册流程 ----------------

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            if (proxy !is BluetoothHidDevice) {
                emit(State.ERROR, "系统没有提供蓝牙键鼠外设接口")
                return
            }
            hid = proxy
            val sdp = BluetoothHidDeviceAppSdpSettings(
                "Touchpad",
                "Android touchpad for iPad",
                "Shengxi",
                0xC0.toByte(),
                DESCRIPTOR
            )
            val ok = try {
                proxy.registerApp(sdp, null, null, context.mainExecutor, appCallback)
            } catch (e: Exception) {
                false
            }
            if (!ok) {
                emit(State.ERROR, "注册键鼠被系统拒绝：可能有别的键鼠 App 正占着（一次只能一个）")
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hid = null
            registered = false
        }
    }

    private val appCallback = object : BluetoothHidDevice.Callback() {
        @SuppressLint("MissingPermission")
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            this@HidLink.registered = registered
            if (!registered) {
                if (!closing && SystemClock.elapsedRealtime() > quietUntil) {
                    emit(
                        State.ERROR,
                        "蓝牙键鼠被系统收回了（可能被别的键鼠 App 抢走）。点 BT 重连一次"
                    )
                }
                return
            }
            val dev = target
            if (dev == null) {
                // 注册好了，但用户没指定连谁 —— 这就是"等对面来找我"模式，
                // 现在才该开可被发现（SDP 记录已就绪）
                handler.post { onRegisteredIdle?.invoke() }
                return
            }
            emit(State.WAITING, "正在连接 ${safeName(dev)}…")
            val ok = try {
                hid?.connect(dev) ?: false
            } catch (e: Exception) {
                false
            }
            if (!ok) emit(State.ERROR, "发起连接失败，试试点一下「断开」再重来")
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    target = device
                    emit(State.CONNECTED, safeName(device))
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (closing) return
                    if (registered) {
                        emit(State.WAITING, "已断开，在设备上重新连接即可")
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeName(dev: BluetoothDevice?): String {
        if (dev == null) return "设备"
        return try {
            dev.name ?: "设备"
        } catch (e: Exception) {
            "设备"
        }
    }

    private fun emit(state: State, text: String) {
        handler.post { onState?.invoke(state, text) }
    }

    companion object {
        /**
         * 按键按下保持多久。取 60ms：比对面 11~15ms 的读取周期长好几倍，
         * 保证"按下"一定被读到一次；又短到连点不粘键。
         */
        const val KEY_HOLD_MS = 60L

        /** 抬起后到下一个键之间的空隙，防止两次报文被对面合成一次。 */
        const val KEY_GAP_MS = 35L

        const val REPORT_MOUSE = 1
        const val REPORT_KEY = 2
        const val REPORT_CONSUMER = 3

        /** BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE，反射调用时直接用数值 */
        private const val SCAN_MODE_CONNECTABLE_DISCOVERABLE = 23

        // 鼠标位掩码
        const val BTN_LEFT = 1
        const val BTN_RIGHT = 2

        /**
         * 报告描述符：鼠标（ID 1）+ 键盘（ID 2）+ 音量（ID 3）三合一。
         *
         * 为什么是 8 位位移而不是 16 位：8 位是绝大多数系统实现得最扎实的一档，
         * iPadOS 上也验证过。代价是一包最多只能走 127，快速滑动要靠拆包（在
         * HidTranslator 里做），换来的是一致的手感。
         *
         * Subclass 用 0xC0（键盘 + 指针复合），iPad 就是靠这个认成"鼠标"的。
         */
        private val DESCRIPTOR: ByteArray = byteArrayOf(
            // ---- 鼠标 ----
            0x05, 0x01,             // Usage Page (Generic Desktop)
            0x09, 0x02,             // Usage (Mouse)
            0xA1.toByte(), 0x01,    // Collection (Application)
            0x85.toByte(), 0x01,    //   Report ID (1)
            0x09, 0x01,             //   Usage (Pointer)
            0xA1.toByte(), 0x00,    //   Collection (Physical)
            0x05, 0x09,             //     Usage Page (Button)
            0x19, 0x01,             //     Usage Minimum (1)
            0x29, 0x03,             //     Usage Maximum (3)
            0x15, 0x00,             //     Logical Minimum (0)
            0x25, 0x01,             //     Logical Maximum (1)
            0x95.toByte(), 0x03,    //     Report Count (3)
            0x75, 0x01,             //     Report Size (1)
            0x81.toByte(), 0x02,    //     Input (Data,Var,Abs)
            0x95.toByte(), 0x01,    //     Report Count (1)
            0x75, 0x05,             //     Report Size (5)
            0x81.toByte(), 0x03,    //     Input (Const,Var,Abs)
            0x05, 0x01,             //     Usage Page (Generic Desktop)
            0x09, 0x30,             //     Usage (X)
            0x09, 0x31,             //     Usage (Y)
            0x09, 0x38,             //     Usage (Wheel)
            0x15, 0x81.toByte(),    //     Logical Minimum (-127)
            0x25, 0x7F,             //     Logical Maximum (127)
            0x75, 0x08,             //     Report Size (8)
            0x95.toByte(), 0x03,    //     Report Count (3)
            0x81.toByte(), 0x06,    //     Input (Data,Var,Rel)
            0x05, 0x0C,             //     Usage Page (Consumer)
            0x0A, 0x38, 0x02,       //     Usage (AC Pan)
            0x15, 0x81.toByte(),    //     Logical Minimum (-127)
            0x25, 0x7F,             //     Logical Maximum (127)
            0x75, 0x08,             //     Report Size (8)
            0x95.toByte(), 0x01,    //     Report Count (1)
            0x81.toByte(), 0x06,    //     Input (Data,Var,Rel)
            0xC0.toByte(),          //   End Collection
            0xC0.toByte(),          // End Collection

            // ---- 键盘 ----
            0x05, 0x01,             // Usage Page (Generic Desktop)
            0x09, 0x06,             // Usage (Keyboard)
            0xA1.toByte(), 0x01,    // Collection (Application)
            0x85.toByte(), 0x02,    //   Report ID (2)
            0x05, 0x07,             //   Usage Page (Keyboard)
            0x19, 0xE0.toByte(),    //   Usage Minimum (LeftControl)
            0x29, 0xE7.toByte(),    //   Usage Maximum (Right GUI)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x01,             //   Logical Maximum (1)
            0x75, 0x01,             //   Report Size (1)
            0x95.toByte(), 0x08,    //   Report Count (8)
            0x81.toByte(), 0x02,    //   Input (Data,Var,Abs)
            0x95.toByte(), 0x01,    //   Report Count (1)
            0x75, 0x08,             //   Report Size (8)
            0x81.toByte(), 0x03,    //   Input (Const,Var,Abs)
            0x95.toByte(), 0x06,    //   Report Count (6)
            0x75, 0x08,             //   Report Size (8)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x65,             //   Logical Maximum (101)
            0x05, 0x07,             //   Usage Page (Keyboard)
            0x19, 0x00,             //   Usage Minimum (0)
            0x29, 0x65,             //   Usage Maximum (101)
            0x81.toByte(), 0x00,    //   Input (Data,Array,Abs)
            0xC0.toByte(),          // End Collection

            // ---- 音量（消费者控制）----
            0x05, 0x0C,             // Usage Page (Consumer)
            0x09, 0x01,             // Usage (Consumer Control)
            0xA1.toByte(), 0x01,    // Collection (Application)
            0x85.toByte(), 0x03,    //   Report ID (3)
            0x15, 0x00,             //   Logical Minimum (0)
            0x26, 0xFF.toByte(), 0x03, // Logical Maximum (1023)
            0x19, 0x00,             //   Usage Minimum (0)
            0x2A, 0xFF.toByte(), 0x03, // Usage Maximum (1023)
            0x75, 0x10,             //   Report Size (16)
            0x95.toByte(), 0x01,    //   Report Count (1)
            0x81.toByte(), 0x00,    //   Input (Data,Array,Abs)
            0xC0.toByte()           // End Collection
        )

        // 消费者用法码
        /** 消费者页的"回到主屏"。比 Cmd+H 更底层，作为主页键的第二条路。 */
        const val USAGE_AC_HOME = 0x0223

        const val USAGE_VOL_UP = 0x00E9
        const val USAGE_VOL_DOWN = 0x00EA

        // 键盘修饰键位
        const val MOD_LSHIFT = 0x02
        const val MOD_LGUI = 0x08
    }
}
