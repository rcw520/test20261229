package com.example.wxredpacket

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 核心：基于无障碍服务（AccessibilityService）读取微信界面并模拟点击。
 * 不修改、不注入微信本身。
 *
 * 流程：
 *  通知栏出现 [微信红包] -> 打开通知进入聊天
 *  会话列表出现 [微信红包] -> 点进该会话
 *  聊天页出现未领取的“微信红包”气泡 -> 点击气泡
 *  弹出拆红包窗口 -> 点击“开”
 *  红包详情 / 手慢了 -> 自动返回
 *
 * 注意：微信不同版本界面文字/结构会变，以下匹配全部基于“文字”而非 view id，
 * 若失效请用 Android Studio 的 Layout Inspector 或 uiautomatorviewer 查看节点后调整关键词。
 */
class RedPacketService : AccessibilityService() {

    companion object {
        private const val TAG = "RedPacket"
        private const val WECHAT = "com.tencent.mm"

        private const val NOTIFY_KEY = "[微信红包]"
        private const val BUBBLE_KEY = "微信红包"

        /** 气泡上出现这些字说明已领过/不可领 */
        private val OPENED_KEYS = listOf("已领取", "已被领完", "已领完", "已过期", "已失效")

        /** 拆红包弹窗的特征文字（8.0.81 为“xxx的红包”） */
        private val DIALOG_KEYS = listOf("发了一个红包", "发出的红包", "给你发了一个红包")

        /** “开”按钮文字：8.0.81 使用繁体“開” */
        private val OPEN_KEYS = setOf("開", "开")

        /** “開”按钮中心在屏幕上的相对纵向位置（按 8.0.81 截图测得 ≈ 0.61） */
        private const val OPEN_BTN_Y_RATIO = 0.61f

        /** 红包结果页 / 结果弹窗的特征文字 */
        private val RESULT_KEYS = listOf(
            "已存入零钱", "红包详情", "手慢了", "红包派完了",
            "看看大家的手气", "已超过24小时", "该红包已过期"
        )
    }

    private val handler = Handler(Looper.getMainLooper())

    /** 由本服务触发打开的红包，结果页才自动返回，避免打扰用户手动查看 */
    private var openedByUs = false
    private var lastBubbleClick = 0L
    private var lastOpenClick = 0L
    private var lastBack = 0L

    /** 已点击过的气泡/会话，防止重复点击（例如别人领完前你自己发的私聊红包） */
    private val clickedKeys = LinkedHashSet<String>()

    private val scanRunnable = Runnable { scan() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!Prefs.bool(this, Prefs.ENABLED)) return
        if (event.packageName?.toString() != WECHAT) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> handleNotification(event)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // 内容变化事件非常频繁，做个去抖
                handler.removeCallbacks(scanRunnable)
                handler.postDelayed(scanRunnable, 120)
            }
        }
    }

    override fun onInterrupt() {}

    // ---------------------------------------------------------------- 通知

    private fun handleNotification(event: AccessibilityEvent) {
        if (!Prefs.bool(this, Prefs.WATCH_NOTIFY)) return
        val text = event.text.joinToString("")
        if (!text.contains(NOTIFY_KEY)) return
        val n = event.parcelableData as? Notification ?: return
        Log.i(TAG, "notification red packet: $text")
        try {
            sendPendingIntent(n.contentIntent)
            openedByUs = true
        } catch (e: Exception) {
            Log.w(TAG, "open notification failed", e)
        }
    }

    private fun sendPendingIntent(pi: PendingIntent?) {
        pi ?: return
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+ 需要显式允许后台启动 Activity
            val opts = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
            pi.send(this, 0, null, null, null, null, opts.toBundle())
        } else {
            pi.send()
        }
    }

    // ---------------------------------------------------------------- 界面扫描

    private fun scan() {
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != WECHAT) return
        val nodes = flatten(root)
        val texts = nodes.mapNotNull { it.textOrDesc() }
        if (Prefs.bool(this, Prefs.DEBUG_DUMP, false)) dumpTree(root)

        // 1. 结果页 / 手慢了：返回
        if (texts.any { t -> RESULT_KEYS.any { t.contains(it) } }) {
            handleResult()
            return
        }
        // 2. 拆红包弹窗：点“开”
        if (tryClickOpen(nodes, texts)) return
        // 3. 聊天页：点未领取的红包气泡
        if (tryClickBubble(nodes)) return
        // 4. 会话列表：进入含 [微信红包] 的会话
        if (Prefs.bool(this, Prefs.WATCH_LIST)) tryClickConversation(nodes)
    }

    private fun handleResult() {
        if (!openedByUs || !Prefs.bool(this, Prefs.AUTO_BACK)) return
        val now = System.currentTimeMillis()
        if (now - lastBack < 1000) return
        lastBack = now
        openedByUs = false
        handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 400)
    }

    private fun tryClickOpen(nodes: List<AccessibilityNodeInfo>, texts: List<String>): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastOpenClick < 1000) return false

        // 新版微信“开”按钮通常 contentDescription = "开"
        var target = nodes.firstOrNull {
            it.contentDescription?.toString()?.trim() in OPEN_KEYS || it.text?.toString()?.trim() in OPEN_KEYS
        }

        val isDialog = texts.any { t -> isDialogText(t) }
        if (target == null && isDialog) {
            // 兜底：弹窗里没有文字的可点击按钮
            target = nodes.firstOrNull {
                it.isClickable && it.text.isNullOrEmpty() &&
                    (it.className?.contains("Button") == true)
            }
        }
        if (target == null && !isDialog) return false

        lastOpenClick = now
        openedByUs = true
        val delay = Prefs.delay(this).toLong()
        if (target != null) {
            val t = target
            handler.postDelayed({ clickNode(t) }, delay)
        } else {
            // 最后兜底：手势点击屏幕中下方（“开”按钮的大致位置）
            val dm = resources.displayMetrics
            handler.postDelayed({ tap(dm.widthPixels / 2f, dm.heightPixels * OPEN_BTN_Y_RATIO) }, delay)
        }
        Log.i(TAG, "click open, target=$target")
        return true
    }

    /**
     * 判断是否为拆红包弹窗里的标题。
     * 8.0.81 弹窗标题是“helo~kugou的红包”；
     * 但聊天页的系统消息“你领取了xxx的红包”也以“的红包”结尾，需要排除。
     */
    private fun isDialogText(t: String): Boolean {
        if (DIALOG_KEYS.any { t.contains(it) }) return true
        return t.endsWith("的红包") && !t.contains("领取") && !t.contains("已") && t.length <= 40
    }

    private fun tryClickBubble(nodes: List<AccessibilityNodeInfo>): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastBubbleClick < 1500) return false
        val screenW = resources.displayMetrics.widthPixels
        val skipSelf = Prefs.bool(this, Prefs.SKIP_SELF)

        // 从下往上找（越靠下越新）
        val bubbles = nodes.filter { it.text?.toString() == BUBBLE_KEY }.asReversed()
        for (label in bubbles) {
            val bubble = clickableAncestor(label) ?: continue
            val sub = flatten(bubble).mapNotNull { it.textOrDesc() }
            if (sub.any { t -> OPENED_KEYS.any { t.contains(it) } }) continue

            val rect = Rect().also { bubble.getBoundsInScreen(it) }
            // 自己发的消息在右侧
            if (skipSelf && rect.centerX() > screenW / 2) continue

            val key = "b|" + sub.joinToString("|") + "|" + rect.toShortString()
            if (!clickedKeys.add(key)) continue
            trimKeys()

            lastBubbleClick = now
            openedByUs = true
            clickNode(bubble)
            Log.i(TAG, "click bubble: $sub")
            return true
        }
        return false
    }

    private fun tryClickConversation(nodes: List<AccessibilityNodeInfo>) {
        val now = System.currentTimeMillis()
        if (now - lastBubbleClick < 1500) return
        val item = nodes.firstOrNull { it.text?.toString()?.contains(NOTIFY_KEY) == true } ?: return
        val row = clickableAncestor(item) ?: return
        val key = "c|" + flatten(row).mapNotNull { it.textOrDesc() }.joinToString("|")
        if (!clickedKeys.add(key)) return
        trimKeys()
        lastBubbleClick = now
        clickNode(row)
        Log.i(TAG, "enter conversation: $key")
    }

    // ---------------------------------------------------------------- 工具方法

    private fun flatten(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            out.add(n)
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
        }
        return out
    }

    private fun AccessibilityNodeInfo.textOrDesc(): String? =
        (text ?: contentDescription)?.toString()?.takeIf { it.isNotBlank() }

    private fun clickableAncestor(node: AccessibilityNodeInfo, maxDepth: Int = 6): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth <= maxDepth) {
            if (cur.isClickable) return cur
            cur = cur.parent
            depth++
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo) {
        val target = clickableAncestor(node) ?: node
        if (!target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            // 有些节点 performAction 无效，改用手势点击其中心
            val r = Rect().also { target.getBoundsInScreen(it) }
            tap(r.exactCenterX(), r.exactCenterY())
        }
    }

    private fun tap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private var lastDump = 0L

    /** 调试：把当前微信界面的节点树打印到 logcat（adb logcat -s RedPacketDump），用于适配新版本 */
    private fun dumpTree(root: AccessibilityNodeInfo) {
        val now = System.currentTimeMillis()
        if (now - lastDump < 2000) return
        lastDump = now
        val sb = StringBuilder("==== window: ${root.packageName} nodes ====\n")
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            val r = Rect().also { n.getBoundsInScreen(it) }
            sb.append("  ".repeat(depth))
                .append(n.className?.toString()?.substringAfterLast('.'))
                .append(" id=").append(n.viewIdResourceName)
                .append(" text=").append(n.text)
                .append(" desc=").append(n.contentDescription)
                .append(" click=").append(n.isClickable)
                .append(" ").append(r.toShortString()).append('\n')
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        // logcat 单条有长度限制，分段输出
        sb.chunked(3000).forEach { Log.d("RedPacketDump", it) }
    }

    private fun trimKeys() {
        while (clickedKeys.size > 200) clickedKeys.remove(clickedKeys.first())
    }
}
