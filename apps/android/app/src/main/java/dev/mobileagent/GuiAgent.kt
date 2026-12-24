package dev.mobileagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

// P3 可选高级实验室：Android 无障碍语义树引擎（默认关闭，用户需在系统无障碍设置中主动启用）。
class SuyoriAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 按需在 ui_observe 时主动读取窗口树，避免后台持续消耗电量和内存。
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: SuyoriAccessibilityService? = null
            private set

        @Volatile
        var emergencyPaused: Boolean = false

        private val cachedBounds = HashMap<Int, Rect>()

        fun isEnabled(context: Context): Boolean = instance != null ||
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty().contains(context.packageName)

        fun observe(): JSONObject {
            if (emergencyPaused) {
                return JSONObject().put("error", "permission_denied").put("hint", "用户已手动暂停 GUI Agent。")
            }
            val svc = instance ?: return JSONObject().put("error", "no_access")
                .put("hint", "未开启 Suyori 无障碍服务，请在系统「无障碍」设置中启用后再试。")
            val root = svc.rootInActiveWindow ?: return JSONObject().put("error", "unavailable")
            val pkg = root.packageName?.toString().orEmpty()
            val nodes = JSONArray()
            val summaryBuilder = StringBuilder()
            var hasPassword = false
            cachedBounds.clear()

            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 18 || nodes.length() >= 120) return
                if (!node.isVisibleToUser) return
                if (node.isPassword) hasPassword = true
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val actionable = node.isClickable || node.isEditable || node.isLongClickable || node.isScrollable
                if (text.isNotEmpty()) summaryBuilder.append(text).append(' ')
                if (desc.isNotEmpty()) summaryBuilder.append(desc).append(' ')

                if (actionable || text.isNotEmpty() || desc.isNotEmpty()) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0) {
                        val id = nodes.length() + 1
                        cachedBounds[id] = rect
                        val item = JSONObject()
                            .put("id", id)
                            .put("cx", rect.centerX())
                            .put("cy", rect.centerY())
                        if (text.isNotEmpty()) item.put("text", text.take(80))
                        if (desc.isNotEmpty() && desc != text) item.put("desc", desc.take(80))
                        if (node.isClickable) item.put("click", true)
                        if (node.isEditable) item.put("edit", true)
                        if (node.isScrollable) item.put("scroll", true)
                        nodes.put(item)
                    }
                }
                for (i in 0 until node.childCount) {
                    walk(node.getChild(i), depth + 1)
                }
            }
            walk(root, 0)

            // 宿主级敏感界面硬熔断：先经 Rust 统一黑名单判定，命中支付/银行/密码/验证码立即拦截。
            val checkCmd = JSONObject()
                .put("v", 1)
                .put("op", "check_gui_screen")
                .put("package", pkg)
                .put("summary", summaryBuilder.toString().take(4000))
            val checkRes = runCatching { JSONObject(checkNotNull(Core.call("", checkCmd.toString()))) }.getOrNull()
            if (hasPassword || checkRes?.optBoolean("blocked", false) == true) {
                cachedBounds.clear()
                return JSONObject()
                    .put("error", "sensitive_screen_blocked")
                    .put("package", pkg)
                    .put("hint", checkRes?.optString("reason")?.takeIf { it.isNotBlank() }
                        ?: "检测到密码输入或敏感界面，已强制交回人工操作。")
            }

            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$pkg|$nodes".toByteArray())
                .joinToString("") { "%02x".format(it) }.take(16)
            return JSONObject()
                .put("package", pkg)
                .put("screen_hash", digest)
                .put("node_count", nodes.length())
                .put("nodes", nodes)
        }

        fun act(action: String, nodeId: Int, x: Int, y: Int, text: String, direction: String): JSONObject {
            if (emergencyPaused) return JSONObject().put("error", "permission_denied")
            val svc = instance ?: return JSONObject().put("error", "no_access")
            // 操作前再核对一次敏感页面
            val preCheck = observe()
            if (preCheck.optString("error") == "sensitive_screen_blocked") return preCheck

            val targetRect = if (nodeId > 0) cachedBounds[nodeId] else null
            val tx = targetRect?.centerX() ?: x
            val ty = targetRect?.centerY() ?: y

            return when (action) {
                "back" -> JSONObject().put("status", if (svc.performGlobalAction(GLOBAL_ACTION_BACK)) "ok" else "failed")
                "home" -> JSONObject().put("status", if (svc.performGlobalAction(GLOBAL_ACTION_HOME)) "ok" else "failed")
                "wait" -> {
                    Thread.sleep(1000)
                    JSONObject().put("status", "ok")
                }
                "tap", "long_press" -> {
                    if (tx < 0 || ty < 0) return JSONObject().put("error", "invalid_target")
                    val path = Path().apply { moveTo(tx.toFloat(), ty.toFloat()) }
                    val dur = if (action == "long_press") 650L else 60L
                    val ok = dispatchPath(svc, path, dur)
                    JSONObject().put("status", if (ok) "ok" else "failed").put("x", tx).put("y", ty)
                }
                "swipe" -> {
                    val dm = svc.resources.displayMetrics
                    val w = dm.widthPixels.toFloat()
                    val h = dm.heightPixels.toFloat()
                    val path = Path().apply {
                        when (direction) {
                            "up" -> { moveTo(w * 0.5f, h * 0.72f); lineTo(w * 0.5f, h * 0.25f) }
                            "down" -> { moveTo(w * 0.5f, h * 0.28f); lineTo(w * 0.5f, h * 0.75f) }
                            "left" -> { moveTo(w * 0.8f, h * 0.5f); lineTo(w * 0.2f, h * 0.5f) }
                            else -> { moveTo(w * 0.2f, h * 0.5f); lineTo(w * 0.8f, h * 0.5f) }
                        }
                    }
                    val ok = dispatchPath(svc, path, 260L)
                    JSONObject().put("status", if (ok) "ok" else "failed").put("direction", direction)
                }
                "input_text" -> {
                    val focused = svc.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        ?: return JSONObject().put("error", "no_focused_input")
                    if (focused.isPassword) return JSONObject().put("error", "sensitive_screen_blocked")
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    JSONObject().put("status", if (ok) "ok" else "failed")
                }
                else -> JSONObject().put("error", "invalid")
            }
        }

        private fun dispatchPath(svc: AccessibilityService, path: Path, durationMs: Long): Boolean {
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
            val latch = CountDownLatch(1)
            var ok = false
            val accepted = svc.dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true; latch.countDown()
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ok = false; latch.countDown()
                }
            }, null)
            if (!accepted) return false
            latch.await(3, TimeUnit.SECONDS)
            return ok
        }
    }
}

// Shizuku 可选桥接：运行时动态探测 Shizuku 存在性，仅执行经 Rust 白名单放行的安全只读/启动命令。
internal object ShizukuBridge {
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    }.getOrDefault(false)

    fun executeWhitelisted(context: Context, command: String): JSONObject {
        if (!isInstalled(context)) {
            return JSONObject().put("error", "no_access")
                .put("hint", "未检测到 Shizuku，请先安装并启动 Shizuku 后再使用高级命令桥。")
        }
        // 通过白名单命令参数拆分执行（不经过 sh -c，彻底杜绝 Shell 注入）。
        val parts = command.trim().split(Regex("\\s+"))
        if (parts.isEmpty()) return JSONObject().put("error", "invalid")
        return runCatching {
            val proc = ProcessBuilder(parts).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().take(12000)
            val exited = proc.waitFor(8, TimeUnit.SECONDS)
            if (!exited) {
                proc.destroyForcibly()
                return JSONObject().put("error", "timeout")
            }
            JSONObject()
                .put("exit_code", proc.exitValue())
                .put("output", out)
        }.getOrElse {
            JSONObject().put("error", "no_access").put("hint", "当前权限不足执行该命令，请确认 Shizuku 授权状态。")
        }
    }
}
