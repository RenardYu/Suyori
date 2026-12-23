package dev.mobileagent

import android.icu.text.BreakIterator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

// 每一轮推理单独组帧，工具参数和推理字段都不进入正文。
internal class WorkStream(private val api: String) {
    private var state: JSONObject? = null
    var response: JSONObject? = null
        private set
    private val text = StringBuilder()

    suspend fun receive(seq: Int, frame: String, update: suspend (String) -> Unit): Boolean {
        val command = JSONObject().put("v", 1).put("op", "agent_frame").put("api", api)
            .put("state", state).put("seq", seq).put("frame", frame)
        val reply = JSONObject(checkNotNull(Core.call("", command.toString())))
        check(!reply.has("error"))
        state = reply.optJSONObject("state")
        response = reply.optJSONObject("response")
        val delta = reply.optString("delta")
        if (delta.isNotEmpty()) {
            text.append(delta)
            check(text.length <= 65536)
            update(text.toString())
        }
        return response != null
    }
}

// 网络不等动画。积压时加快，终帧后最多再用 26 拍追上正文。
internal class Playback(private val scope: CoroutineScope) {
    var id by mutableStateOf<Long?>(null)
        private set
    var visible by mutableStateOf("")
        private set
    var target = ""
        private set
    private var tick: Job? = null
    private var tail = -1
    private val characters = BreakIterator.getCharacterInstance()

    fun start(turn: Long?) {
        tick?.cancel()
        tick = null
        id = turn
        target = ""
        visible = ""
        tail = -1
    }

    fun update(text: String, final: Boolean = false) {
        if (id == null) return
        if (!text.startsWith(visible)) visible = ""
        target = text
        if (final) tail = 26
        if (tick?.isActive == true) return
        tick = scope.launch {
            while (visible.length < target.length) {
                val remaining = target.length - visible.length
                val count = if (tail > 0) maxOf(2, (remaining + tail - 1) / tail--) else maxOf(2, (remaining + 17) / 18)
                val end = (visible.length + count).coerceAtMost(target.length)
                characters.setText(target)
                visible = target.substring(0, characters.following(end - 1))
                delay(32)
            }
            if (tail >= 0) id = null
        }
    }
}
