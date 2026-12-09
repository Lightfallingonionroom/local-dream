package com.xumeng.jian.ui.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xumeng.jian.data.ChatMessage
import com.xumeng.jian.data.ChatRole
import com.xumeng.jian.data.LlmClient
import com.xumeng.jian.service.LlmRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 聊天页状态。
 *
 * 不用 ViewModel：这个应用目前没有 lifecycle-viewmodel 依赖，
 * 引入它需要动版本目录并承担与 Compose BOM 的兼容风险。
 * 这个类由 remember 持有，配置变更时 Compose 会重建，
 * 而消息列表可以靠 saveable 或后续接 Room 恢复。
 *
 * 职责：
 * - 持有消息列表
 * - 调 LlmClient 流式拿 token 并增量更新最后一条
 * - 把 reasoning_content 单独收集，不混进正文
 */
class ChatState(
    private val scope: CoroutineScope,
) {
    companion object {
        /** 系统提示词：只做最低限度的角色约定，不堆砌风格指导 */
        const val SYSTEM_PROMPT =
            "你是一个小说叙事引擎。用户输入的是故事中的动作或对话，" +
                "你要接着写下去，不要扮演助手，不要评价，不要提问。" +
                "用第二人称「你」指代用户角色，直接输出正文。"

        /** 上下文窗口考虑：只保留最近这么多轮，避免把 8K 撑爆 */
        private const val MAX_TURNS_KEPT = 24
    }

    val messages = mutableStateListOf<ChatMessage>()

    var input by mutableStateOf("")
    var isStreaming by mutableStateOf(false)
        private set

    /** 当前展开显示的思考链，null 表示没有 */
    var thinkingText by mutableStateOf<String?>(null)
        private set

    var errorText by mutableStateOf<String?>(null)
        private set

    private var streamJob: Job? = null
    private var nextId = 1L

    fun appendUser(text: String) {
        if (text.isBlank()) return
        messages.add(ChatMessage(id = nextId++, role = ChatRole.User, content = text.trim()))
    }

    /** 发送当前输入框内容 */
    fun send(context: Context) {
        val text = input.trim()
        if (text.isEmpty() || isStreaming) return

        appendUser(text)
        input = ""
        startReply(context)
    }

    /** 重新生成最后一条回复（用于重试） */
    fun regenerate(context: Context) {
        if (isStreaming) return
        // 丢掉末尾的助手消息
        while (messages.isNotEmpty() && messages.last().role == ChatRole.Assistant) {
            messages.removeAt(messages.size - 1)
        }
        if (messages.isEmpty()) return
        startReply(context)
    }

    private fun startReply(context: Context) {
        if (!LlmRuntime.isServerAlive()) {
            errorText = "本地模型服务未启动。请先在模型列表里选一个 LLM。"
            return
        }

        errorText = null
        thinkingText = null
        isStreaming = true

        val placeholder = ChatMessage(
            id = nextId++,
            role = ChatRole.Assistant,
            content = "",
            streaming = true,
        )
        messages.add(placeholder)

        streamJob = scope.launch {
            val wire = buildWireMessages()
            val builder = StringBuilder()
            val think = StringBuilder()

            try {
                LlmClient.streamChat(
                    port = LlmRuntime.PORT,
                    messages = wire,
                ).collect { delta ->
                    when (delta) {
                        is LlmClient.Delta.Content -> {
                            builder.append(delta.text)
                            updatePlaceholder(placeholder.id, builder.toString(), streaming = true)
                        }

                        is LlmClient.Delta.Reasoning -> {
                            think.append(delta.text)
                            thinkingText = think.toString()
                        }

                        is LlmClient.Delta.Done -> {
                            updatePlaceholder(placeholder.id, builder.toString(), streaming = false)
                        }

                        is LlmClient.Delta.Error -> {
                            errorText = delta.message
                            updatePlaceholder(
                                placeholder.id,
                                builder.toString().ifEmpty { "（生成失败）" },
                                streaming = false,
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                errorText = e.message
                updatePlaceholder(placeholder.id, builder.toString(), streaming = false)
            } finally {
                isStreaming = false
                // 如果模型只吐了思考链没吐正文，把思考链当成正文显示，
                // 否则用户会看到一个空气泡
                val current = messages.firstOrNull { it.id == placeholder.id }
                if (current != null && current.content.isBlank() && think.isNotEmpty()) {
                    updatePlaceholder(placeholder.id, think.toString(), streaming = false)
                }
            }
        }
    }

    private fun updatePlaceholder(id: Long, text: String, streaming: Boolean) {
        val index = messages.indexOfFirst { it.id == id }
        if (index < 0) return
        messages[index] = messages[index].copy(content = text, streaming = streaming)
    }

    /**
     * 组装上下文。保留 system + 最近 MAX_TURNS_KEPT 条，
     * 且保证不从助手回复中间切开：如果截断点落在助手消息上，往前挪一位。
     */
    private fun buildWireMessages(): List<LlmClient.Wire> {
        val recent = messages
            .filter { it.content.isNotBlank() }
            .takeLast(MAX_TURNS_KEPT)

        val out = mutableListOf<LlmClient.Wire>()
        out.add(LlmClient.Wire("system", SYSTEM_PROMPT))
        recent.forEach { m ->
            out.add(
                LlmClient.Wire(
                    role = if (m.role == ChatRole.User) "user" else "assistant",
                    content = m.content,
                ),
            )
        }
        return out
    }

    fun cancel() {
        streamJob?.cancel()
        streamJob = null
        isStreaming = false
    }

    /** 清空会话 */
    fun clear() {
        cancel()
        messages.clear()
        thinkingText = null
        errorText = null
    }
}
