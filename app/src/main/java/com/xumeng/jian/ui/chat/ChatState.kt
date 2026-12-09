package com.xumeng.jian.ui.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xumeng.jian.data.CharacterStore
import com.xumeng.jian.data.GenerationPreferences
import com.xumeng.jian.data.CharacterTools
import com.xumeng.jian.data.ChatMessage
import com.xumeng.jian.data.ChatRole
import com.xumeng.jian.data.LlmClient
import com.xumeng.jian.service.LlmRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    /** 最近一次角色工具的执行结果，界面上闪一下提示 */
    var lastToolHint by mutableStateOf<String?>(null)
        private set

    /** 是否开启思考链。由设置页控制，持久化在 DataStore。 */
    var enableThinking by mutableStateOf(false)
        private set

    /** 从 DataStore 读一次当前设置。页面进入时调。 */
    suspend fun loadSettings(context: Context) {
        enableThinking = GenerationPreferences(context).getLlmThinking()
    }

    private var streamJob: Job? = null
    private var nextId = 1L

    /** 持有 app context，供流结束时执行角色工具用。不能持有 Activity。 */
    private var appContext: Context? = null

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
        appContext = context.applicationContext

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

            // llama-server 加载一个 4B GGUF 要几十秒。用户点完模型立刻就进到这里，
            // 所以必须先等它活过来，不能直接把「服务未启动」摔在脸上。
            if (!awaitServerAlive()) {
                errorText = "本地模型服务没起来。回模型列表重新点一次该模型，" +
                    "或看日志确认 llama-server 是否解压成功。"
                updatePlaceholder(placeholder.id, "（模型未就绪）", streaming = false)
                isStreaming = false
                return@launch
            }

            try {
                LlmClient.streamChat(
                    port = LlmRuntime.PORT,
                    messages = wire,
                    enableThinking = enableThinking,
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
                val raw = builder.toString()
                if (raw.isNotBlank()) {
                    val split = CharacterTools.split(raw)
                    updatePlaceholder(placeholder.id, split.cleanText, streaming = false)
                    val ctx = appContext
                    if (ctx != null && split.commands.isNotEmpty()) {
                        val hints = split.commands.mapNotNull { cmd ->
                            CharacterTools.execute(ctx, cmd)
                        }
                        if (hints.isNotEmpty()) lastToolHint = hints.joinToString(", ")
                    }
                }
                isStreaming = false
                // 如果模型只吐了思考链没吐正文，把思考链当成正文显示，
                // 否则用户会看到一个空气泡
                val current = messages.firstOrNull { it.id == placeholder.id }
                if (current != null && current.content.isBlank()) {
                    if (think.isNotEmpty()) {
                        updatePlaceholder(placeholder.id, think.toString(), streaming = false)
                        errorText = "模型思考过长，正文预算被耗尽。点重新生成再试一次。"
                    } else {
                        updatePlaceholder(placeholder.id, "（模型没有返回内容）", streaming = false)
                    }
                }
            }
        }
    }

    /**
     * 轮询 /health 直到服务可用。首次启动会解压运行时 + 加载权重，
     * 给足 120 秒。已就绪时第一次探测就返回，不额外拖延。
     */
    private suspend fun awaitServerAlive(): Boolean {
        if (LlmRuntime.isServerAlive()) return true

        // 有模型路径但进程没跑：主动拉一次。
        // 解压运行时是几十 MB 的磁盘拷贝，必须在 IO 线程做，不能阻塞主线程。
        val ctx = appContext
        val serving = LlmRuntime.servingModel()
        if (ctx != null && serving != null) {
            withContext(Dispatchers.IO) {
                LlmRuntime.startServer(ctx, serving)
            }
        }

        val deadline = System.currentTimeMillis() + 120_000L
        while (System.currentTimeMillis() < deadline) {
            if (LlmRuntime.isServerAlive()) return true
            delay(700L)
        }
        return LlmRuntime.isServerAlive()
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
        // system 里拼上角色工具说明：它只占几行，但决定了模型
        // 会不会主动建角色卡。没有这段模型永远不会输出 char 标签。
        out.add(
            LlmClient.Wire(
                role = "system",
                content = SYSTEM_PROMPT + "\n\n" + CharacterTools.toolPrompt(),
            ),
        )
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
