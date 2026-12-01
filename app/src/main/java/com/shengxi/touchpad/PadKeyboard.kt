package com.shengxi.touchpad

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import kotlin.math.max
import kotlin.math.min

/**
 * 手机小键盘 → 平板当前输入框。
 *
 * 为什么走无障碍而不是自建输入法：自建 IME 要用户去系统设置里切换默认输入法，
 * 而且切走以后平板自己的键盘就没了；无障碍这条路只要"无障碍服务开着"（本来就必须开，
 * 手势注入也靠它），改完文字立刻恢复原输入法，不打扰用户。
 *
 * 两条写入通道，按 App 自动选：
 *
 * 1. **ACTION_SET_TEXT**（首选）：一次把"整段文本 + 光标位置"交给 App，
 *    中文、emoji、长文本都能整段进，还能精确定位光标。
 * 2. **剪贴板 + ACTION_PASTE**（兼容）：微信这类 App 会**返回成功却什么也不做**——
 *    `performAction` 返回 true，输入框里一个字都没多。所以第一次遇到某个 App 时
 *    必须读回文本验证一下，不通过就永久切到粘贴通道。
 *    粘贴只能"在光标处插入"或在选区上替换，所以删除改成"选中 + 剪切"。
 *
 * 命令来自手机端（见 PhoneActivity 的 syncKb）：
 *   KI|<base64>  在光标处插入一段文本
 *   KD|<n>       往前删 n 个字符（有选区时删选区）
 *   KC           清空当前输入框
 *   KE           回车（多行框插换行，单行框触发 IME action）
 *   KT|<base64>|<caret>  整段覆盖并定位光标
 */
object PadKeyboard {

    private enum class Mode { SET_TEXT, PASTE }

    /**
     * 每个 App 该用哪条通道。
     *
     * 键是包名。第一次遇到时试 SET_TEXT 并读回验证，结果记在这里，
     * 之后同一个 App 不再反复试探——微信每次都要多走一次失败尝试的话，打字会明显发顿。
     */
    private val modes = HashMap<String, Mode>()

    /** 这几条是键盘命令，交给 handle 处理，不进手势注入队列。 */
    fun isKeyCommand(tag: String): Boolean = when (tag) {
        "KI", "KD", "KC", "KE", "KT" -> true
        else -> false
    }

    fun handle(svc: AccessibilityService, line: String) {
        val tag = line.substringBefore('|')
        val arg = line.substringAfter('|', "")
        when (tag) {
            "KI" -> insert(svc, decode(arg))
            "KD" -> deleteBack(svc, arg.toIntOrNull() ?: 1)
            "KC" -> clearAll(svc)
            "KE" -> newline(svc)
            "KT" -> {
                val b64Text = arg.substringBefore('|')
                val caret = arg.substringAfter('|', "").toIntOrNull() ?: -1
                setAll(svc, decode(b64Text), caret)
            }
        }
    }

    // ---------------- 具体动作 ----------------

    /**
     * 插入文本。含换行时逐段插入——单行输入框不吃 "\n"，
     * 那种情况下把换行翻译成"按下回车"（搜索框会直接搜索，符合直觉）。
     */
    private fun insert(svc: AccessibilityService, text: String) {
        if (text.isEmpty()) return
        if (!text.contains('\n')) {
            edit(svc, 0, 0, text, -1, insertion = true)
            return
        }
        text.split('\n').forEachIndexed { i, part ->
            if (i > 0) newline(svc)
            if (part.isNotEmpty()) edit(svc, 0, 0, part, -1, insertion = true)
        }
    }

    private fun deleteBack(svc: AccessibilityService, n: Int) {
        if (n <= 0) return
        val node = focusNode(svc) ?: run { noField(svc); return }
        val cur = textOf(node)
        val (lo, hi) = selection(node, cur)
        // 有选区先删选区（和系统退格一致），没有就从光标往前吞 n 个
        val from = if (lo != hi) lo else (lo - n).coerceAtLeast(0)
        val to = if (lo != hi) hi else lo
        if (from >= to) return
        if (!edit(svc, from, to, "", from, insertion = false)) {
            RuntimeBus.status("这个输入框不支持删字（可能是密码框）")
        }
    }

    private fun clearAll(svc: AccessibilityService) {
        val node = focusNode(svc) ?: run { noField(svc); return }
        val cur = textOf(node)
        if (cur.isEmpty()) return
        if (!edit(svc, 0, cur.length, "", 0, insertion = false)) {
            RuntimeBus.status("这个输入框不支持清空")
        }
    }

    private fun setAll(svc: AccessibilityService, text: String, caret: Int) {
        val node = focusNode(svc) ?: run { noField(svc); return }
        val cur = textOf(node)
        val c = if (caret < 0) text.length else caret.coerceIn(0, text.length)
        if (edit(svc, 0, cur.length, text, c, insertion = false)) {
            RuntimeBus.status("已同步 ${text.length} 字")
        }
    }

    private fun newline(svc: AccessibilityService) {
        val node = focusNode(svc) ?: run { noField(svc); return }
        if (isMultiLine(node)) {
            val cur = textOf(node)
            val (lo, hi) = selection(node, cur)
            edit(svc, lo, hi, "\n", lo + 1, insertion = true)
            return
        }
        // 单行框：等于用户按了软键盘上的"搜索/发送/完成"。
        // ACTION_IME_ENTER 是 API 30 加的，而且没出现在公开的 android.jar 里，
        // 只能反射取 id；取不到就当这台设备不支持。
        val ok = if (imeEnterId > 0) {
            try {
                node.performAction(imeEnterId)
            } catch (e: Exception) {
                false
            }
        } else {
            false
        }
        if (!ok) RuntimeBus.status("这个输入框没有可提交的回车动作")
    }

    // ---------------- 两条写入通道 ----------------

    /**
     * 把 [from, to) 这段替换成 [insert]，光标放到 [caret]（-1 表示末尾）。
     *
     * `insertion = true` 表示这是"在光标处插入"：此时 from/to 是占位，真正的插入点
     * 交给节点自己的光标位置（只有它知道用户把光标停在哪儿）。
     *
     * 先走 SET_TEXT，确认不可用再切粘贴。返回是否真的写进去了。
     */
    private fun edit(
        svc: AccessibilityService,
        from: Int,
        to: Int,
        insert: String,
        caret: Int,
        insertion: Boolean
    ): Boolean {
        val node = focusNode(svc) ?: return noField(svc)
        val cur = textOf(node)
        val (lo, hi) = if (insertion) selection(node, cur) else Pair(from, to)
        val f = lo.coerceIn(0, cur.length)
        val t = hi.coerceIn(f, cur.length)
        val target = cur.substring(0, f) + insert + cur.substring(t)
        val c = if (caret < 0) target.length else caret.coerceIn(0, target.length)
        val pkg = pkgOf(node)
        val mode = modes[pkg]

        if (mode != Mode.PASTE) {
            if (setText(node, target, c)) {
                if (mode == Mode.SET_TEXT) {
                    RuntimeBus.status("已写入（直接设置）")
                    return true
                }
                // 第一次遇到这个 App：必须读回确认。微信这里返回 true 但一个字都不写。
                if (textOf(focusNode(svc)) == target) {
                    modes[pkg] = Mode.SET_TEXT
                    RuntimeBus.status("已写入（直接设置）")
                    return true
                }
                modes[pkg] = Mode.PASTE
                LinkLog.add("kb", "$pkg 不认 SET_TEXT，改走粘贴")
            } else {
                modes[pkg] = Mode.PASTE
                LinkLog.add("kb", "$pkg SET_TEXT 返回失败，改走粘贴")
            }
        }
        val pasted = pasteEdit(svc, f, t, insert)
        RuntimeBus.status(
            if (pasted) "已写入（粘贴）" else "这个输入框写不进去（可能是密码框/自绘框）"
        )
        return pasted
    }

    /**
     * 粘贴通道。
     *
     * 插入：剪贴板放进去，ACTION_PASTE 会在光标处插入（有选区则替换选区）。
     * 删除：没有"粘贴空内容"这种操作，改成"选中 → 剪切"。
     */
    private fun pasteEdit(
        svc: AccessibilityService,
        from: Int,
        to: Int,
        insert: String
    ): Boolean {
        val node = focusNode(svc) ?: return false
        if (insert.isEmpty()) {
            if (from >= to) return true
            if (!selectRange(node, from, to)) return false
            return try {
                node.performAction(AccessibilityNodeInfo.ACTION_CUT)
            } catch (e: Exception) {
                false
            }
        }
        // 插入时不用动选区：光标本来就在该插的地方
        if (from != to && !selectRange(node, from, to)) return false
        val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        // 剪贴板会被覆盖，这点躲不掉；粘贴通道下没有别的写入口
        cm.setPrimaryClip(ClipData.newPlainText("pad-keyboard", insert))
        val ok = try {
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) {
            false
        }
        if (!ok) LinkLog.add("kb", "粘贴也失败了（${pkgOf(node)}）")
        return ok
    }

    // ---------------- 找焦点 / 写文本 ----------------

    /**
     * 找当前真正在接收输入的那个节点。
     *
     * 三级策略，前两级都在解决同一类坑：
     *
     * ① **用 `svc.findFocus` 而不是 `root.findFocus`**。前者是跨窗口的全局查询，
     *    后者只在"那个根节点"的子树里找。输入法弹出来以后，活动窗口在某些机型上
     *    会变成输入法自己，这时拿 root 去递归，永远碰不到微信的输入框。
     *
     * ② **遍历全部窗口并排掉输入法**。即便 ① 拿不到，也要把每个窗口的根都搜一遍，
     *    跳过输入法包名和本应用（光标悬浮层也算一个窗口）。
     *
     * ③ 最后连输入法窗口也认，再退回"可编辑但没聚焦"的节点（微信这类未必按标准上报焦点）。
     *
     * 前提是无障碍配置里有 `canRetrieveWindowContent="true"`——没有它，
     * 这里所有调用都会返回 null，表现为"怎么也找不到输入框"。
     */
    private fun focusNode(svc: AccessibilityService): AccessibilityNodeInfo? {
        try {
            svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let {
                if (isEditableNode(it)) return it
            }
        } catch (_: Exception) {
        }
        try {
            svc.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.let {
                if (isEditableNode(it)) return it
            }
        } catch (_: Exception) {
        }

        val skip = imePackages(svc) + svc.packageName
        val roots = windowRoots(svc)
        val foreign = roots.filter { pkgOf(it) !in skip }
        for (r in foreign) findEditable(r, 0, true)?.let { return it }
        for (r in foreign) findEditable(r, 0, false)?.let { return it }

        for (r in roots) {
            if (pkgOf(r) == svc.packageName) continue
            findEditable(r, 0, false)?.let { return it }
        }
        return null
    }

    /** 所有窗口的根节点。`getWindows` 拿不到时至少还有活动窗口。 */
    private fun windowRoots(svc: AccessibilityService): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(6)
        try {
            svc.windows?.forEach { w ->
                try {
                    w.root?.let { if (!out.contains(it)) out.add(it) }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        // 活动窗口单独补一份：没拿到 FLAG_RETRIEVE_INTERACTIVE_WINDOWS 时 getWindows 恒为空，
        // 但 rootInActiveWindow 仍然可用（只要有窗口内容权限）。两条路都要走。
        try {
            svc.rootInActiveWindow?.let { if (!out.contains(it)) out.add(it) }
        } catch (_: Exception) {
        }
        return out
    }

    private var imeCacheAt = 0L
    private var imeCache: Set<String> = emptySet()

    /** 已启用输入法的包名，用来把输入法窗口排出查找范围。10 秒缓存，枚举一次要几十毫秒。 */
    private fun imePackages(svc: AccessibilityService): Set<String> {
        val now = SystemClock.uptimeMillis()
        if (now - imeCacheAt < 10_000) return imeCache
        imeCacheAt = now
        imeCache = try {
            val imm = svc.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.mapNotNull { it.packageName }?.toSet() ?: emptySet()
        } catch (e: Exception) {
            emptySet()
        }
        return imeCache
    }

    private fun isEditableNode(n: AccessibilityNodeInfo): Boolean = try {
        n.isEditable || (n.className?.toString()?.contains("EditText") == true)
    } catch (e: Exception) {
        false
    }

    private fun findEditable(
        n: AccessibilityNodeInfo,
        depth: Int,
        wantFocused: Boolean
    ): AccessibilityNodeInfo? {
        if (depth > 14) return null
        if (isEditableNode(n)) {
            val focused = try {
                n.isFocused
            } catch (e: Exception) {
                false
            }
            if (!wantFocused || focused) return n
        }
        val count = try {
            n.childCount
        } catch (e: Exception) {
            0
        }
        for (i in 0 until count) {
            val c = try {
                n.getChild(i)
            } catch (e: Exception) {
                null
            } ?: continue
            val hit = findEditable(c, depth + 1, wantFocused)
            if (hit != null) return hit
        }
        return null
    }

    private fun textOf(node: AccessibilityNodeInfo?): String = try {
        node?.text?.toString().orEmpty()
    } catch (e: Exception) {
        ""
    }

    /**
     * 节点所属包名。必须取**节点自己的**包名，不能取活动窗口的——
     * 输入法占着活动窗口时，用活动窗口的包名会把微信错记成输入法，
     * 于是"这个 App 该走哪条通道"的缓存全部记错。
     */
    private fun pkgOf(node: AccessibilityNodeInfo?): String = try {
        node?.packageName?.toString().orEmpty()
    } catch (e: Exception) {
        ""
    }

    /**
     * 光标/选区。App 没上报时（返回 -1）一律当作"光标在末尾"。
     *
     * 这点必须显式处理：-1 直接 coerceIn 会变成 0，等于把字插到整段文字最前面，
     * 用户看到的是"打一个字跑到开头去了"。
     */
    private fun selection(node: AccessibilityNodeInfo, cur: String): Pair<Int, Int> {
        val s = try {
            node.textSelectionStart
        } catch (e: Exception) {
            -1
        }
        val e = try {
            node.textSelectionEnd
        } catch (e: Exception) {
            -1
        }
        if (s < 0 || e < 0) return Pair(cur.length, cur.length)
        val a = s.coerceIn(0, cur.length)
        val b = e.coerceIn(0, cur.length)
        return Pair(min(a, b), max(a, b))
    }

    /** 整段写回并定位光标。ACTION_SET_TEXT 不被支持时返回 false。 */
    private fun setText(node: AccessibilityNodeInfo, text: String, caret: Int): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
            false
        }
        if (!ok) return false
        // 光标单独设一次：写完不设的话多数 App 会把光标留在末尾，
        // 用户在中间插字就会"越打越往后跳"
        selectRange(node, caret, caret)
        return true
    }

    private fun selectRange(node: AccessibilityNodeInfo, from: Int, to: Int): Boolean {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, to)
        }
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
        } catch (e: Exception) {
            false
        }
    }

    /** 多行输入框才吃换行。inputType 未知（0）时按多行处理，插换行比误提交安全。 */
    private fun isMultiLine(node: AccessibilityNodeInfo): Boolean {
        val type = try {
            node.inputType
        } catch (e: Exception) {
            0
        }
        if (type == 0) return true
        val cls = type and InputType.TYPE_MASK_CLASS
        if (cls != InputType.TYPE_CLASS_TEXT) return false
        return (type and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
    }

    private fun noField(svc: AccessibilityService): Boolean {
        val blocked = withheldActivePackage(svc)
        if (blocked != null) {
            // 微信 8.0.52 起主动交出一棵"合法的空树"：有包名，没有类名、没有子节点、没有尺寸。
            // 这不是我们找错了地方，是目标 App 不让看。无障碍这条路在它上面走不通，
            // 唯一绕得开的是输入法（InputConnection 不经过节点树），但那样要切默认输入法。
            // 这种情况不必 dump 整棵树——已知它是空的，只会刷满日志。
            LinkLog.add("kb", "$blocked 节点树被遮蔽（childCount=0 且无类名）")
            RuntimeBus.status("这个 App 屏蔽了无障碍读取\n微信/QQ 这类暂不支持键盘输入")
            return false
        }
        // 其余"没找到"才是真需要查的：把现场写进日志，长按平板状态卡片可复制
        dumpTree(svc)
        RuntimeBus.status("没找到输入框 · 长按状态卡看诊断")
        return false
    }

    /**
     * 目标 App 是不是主动遮蔽了节点树。
     *
     * 只看**当前活动窗口**，且要求三个特征同时成立：子节点 0、类名为空、包名不是本应用。
     * 微信 8.0.52+ 的返回就是这个形状——`AccessibilityNodeInfo` 完全合法，
     * 但里面什么都没有，不抛异常也不返回 null，很容易被误读成"这一屏是空的"。
     */
    private fun withheldActivePackage(svc: AccessibilityService): String? {
        val ws = try {
            svc.windows
        } catch (e: Exception) {
            null
        } ?: return null
        val skip = imePackages(svc) + svc.packageName
        for (w in ws) {
            val active = try {
                w.isActive
            } catch (e: Exception) {
                false
            }
            if (!active) continue
            val r = try {
                w.root
            } catch (e: Exception) {
                null
            } ?: continue
            val pkg = pkgOf(r)
            if (pkg.isEmpty() || pkg in skip) continue
            val cls = try {
                r.className?.toString()
            } catch (e: Exception) {
                null
            }
            val cnt = try {
                r.childCount
            } catch (e: Exception) {
                -1
            }
            if (cnt == 0 && cls.isNullOrEmpty()) return pkg
        }
        return null
    }

    private var lastDumpAt = 0L

    /**
     * 把"为什么没找到"的现场写进日志。
     *
     * 记三类：已启用哪些输入法、一共几个窗口各是谁、活动窗口里所有
     * "可编辑 / 已聚焦 / 类名像文本"的节点摘要。
     * 微信那种自绘输入框会以 `cls=View|ed=false|fc=false` 的形态出现，
     * 一眼就能分出是"拿不到节点"还是"找错了地方"。
     */
    private fun dumpTree(svc: AccessibilityService) {
        val now = SystemClock.uptimeMillis()
        if (now - lastDumpAt < 3000) return
        lastDumpAt = now
        LinkLog.add("kb", "=== 未找到输入框 · 现场 ===")
        val ime = imePackages(svc)
        val imeText = if (ime.isEmpty()) "?" else ime.joinToString(",")
        LinkLog.add("kb", "输入法包=$imeText 本包=${svc.packageName}")
        try {
            val ws = svc.windows
            if (ws.isNullOrEmpty()) {
                LinkLog.add("kb", "窗口列表为空（canRetrieveWindowContent 未开？）")
            } else {
                LinkLog.add("kb", "窗口数=${ws.size}")
                ws.forEachIndexed { i, w ->
                    val pkg = try {
                        w.root?.packageName?.toString().orEmpty()
                    } catch (e: Exception) {
                        ""
                    }
                    val typ = try {
                        w.type
                    } catch (e: Exception) {
                        -1
                    }
                    val act = try {
                        w.isActive
                    } catch (e: Exception) {
                        false
                    }
                    LinkLog.add("kb", "  窗口[$i] type=$typ active=$act pkg=$pkg")
                }
            }
        } catch (e: Exception) {
            LinkLog.add("kb", "枚举窗口失败：${e.message}")
        }
        // 活动根到底是谁：这一步能直接分出"读到了微信窗口"还是"读到了别的窗口"
        val active = try {
            svc.rootInActiveWindow
        } catch (e: Exception) {
            null
        }
        if (active == null) {
            LinkLog.add("kb", "rootInActiveWindow=null")
        } else {
            val cls = try {
                active.className?.toString()?.substringAfterLast('.') ?: "?"
            } catch (e: Exception) {
                "?"
            }
            val cnt = try {
                active.childCount
            } catch (e: Exception) {
                -1
            }
            val txt = try {
                active.text?.toString()?.take(12) ?: ""
            } catch (e: Exception) {
                ""
            }
            LinkLog.add("kb", "活动根：pkg=${pkgOf(active)} cls=$cls 子节点=$cnt txt=$txt")
        }

        val roots = windowRoots(svc)
        if (roots.isEmpty()) {
            LinkLog.add("kb", "取不到任何窗口根节点")
            return
        }
        val hit = ArrayList<String>()
        val all = ArrayList<String>()
        for (r in roots) collectNodes(r, 0, hit, all)
        if (hit.isNotEmpty()) {
            hit.take(30).forEach { LinkLog.add("kb", "  ★$it") }
        } else {
            // 一个文本/可编辑节点都没有，说明这棵树根本不是目标界面。把整棵树写下来看结构。
            LinkLog.add("kb", "没有可编辑/聚焦/文本节点，整棵树摘要：")
            all.take(30).forEach { LinkLog.add("kb", "  $it") }
            if (all.size > 30) LinkLog.add("kb", "  …共 ${all.size} 个")
        }
    }

    /** 节点摘要：`深度|类名|可编辑|已聚焦|包名|文本前8字`。同时填「命中」与「全部」两份。 */
    private fun collectNodes(
        n: AccessibilityNodeInfo,
        depth: Int,
        hit: MutableList<String>,
        all: MutableList<String>
    ) {
        if (depth > 12 || all.size >= 60) return
        try {
            val cls = n.className?.toString()?.substringAfterLast('.') ?: "?"
            val pkg = n.packageName?.toString()?.substringAfterLast('.') ?: "?"
            val ed = n.isEditable
            val fc = n.isFocused
            val txt = n.text?.toString()?.take(8)?.replace('\n', ' ') ?: ""
            val line = "$depth|$cls|ed=$ed|fc=$fc|$pkg|$txt"
            all.add(line)
            if (ed || fc || cls.contains("Edit") || cls.contains("Text")) hit.add(line)
        } catch (_: Exception) {
        }
        val cnt = try {
            n.childCount
        } catch (e: Exception) {
            0
        }
        for (i in 0 until cnt) {
            val c = try {
                n.getChild(i)
            } catch (e: Exception) {
                null
            } ?: continue
            collectNodes(c, depth + 1, hit, all)
        }
    }

    /**
     * ACTION_IME_ENTER 的动作 id。
     *
     * 直接写 `AccessibilityNodeInfo.ACTION_IME_ENTER` 编译不过——它虽然从 API 30
     * 就有了，却没有暴露在 SDK 的 android.jar 里（javap 查过常量表，确实没有）。
     * 反射拿 AccessibilityAction 实例的 id 是唯一不硬编码魔法数字的办法。取不到返回 -1。
     */
    private val imeEnterId: Int by lazy {
        try {
            val cls = Class.forName("android.view.accessibility.AccessibilityNodeInfo\$AccessibilityAction")
            val action = cls.getField("ACTION_IME_ENTER").get(null)
                    as? AccessibilityNodeInfo.AccessibilityAction
            action?.id ?: -1
        } catch (e: Throwable) {
            -1
        }
    }

    private fun decode(s: String): String = try {
        String(Base64.decode(s, Base64.NO_WRAP), Charsets.UTF_8)
    } catch (e: Exception) {
        ""
    }
}
