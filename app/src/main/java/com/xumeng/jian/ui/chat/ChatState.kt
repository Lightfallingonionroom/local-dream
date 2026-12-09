package com.xumeng.jian.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xumeng.jian.data.CharacterStore
import com.xumeng.jian.data.GenerationPreferences
import com.xumeng.jian.data.CharacterTools
import com.xumeng.jian.data.ChatMessage
import com.xumeng.jian.data.ChatRole
import com.xumeng.jian.data.ImagePrompt
import com.xumeng.jian.data.LlmClient
import com.xumeng.jian.service.LlmRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import org.json.JSONObject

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
 * - 正文写完后按角色卡拼生图 prompt，出图后挂回同一条消息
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

        /** 生图后端的默认端口，与 BackgroundGenerationService 保持一致 */
        private const val BACKEND_HOST = "127.0.0.1:8081"

        /**
         * 出图用的默认参数。
         *
         * 口径和 ModelRunScreen 的「均衡」档对齐：28 步、CFG 7。
         * 不给用户暴露这些旋钮是有意的 —— 这个页面是「写作」，不是调参台。
         */
        private const val IMAGE_STEPS = 28
        private const val IMAGE_CFG = 7f
        private const val IMAGE_SIZE = 1024
    }

    val messages = mutableStateListOf<ChatMessage>()

    var input by mutableStateOf("")
    var isStreaming by mutableStateOf(false)
        private set

    /** 当前展开显示的思考链，null 表示没有 */
    var thinkingText by mutableStateOf<String?>(null)
        private set

    var errorText by mutableStateOf<String?>(null)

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
            // 这一轮模型给出的 char 命令，出图时要从中取 vibe
            var turnCommands: List<String> = emptyList()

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
                    turnCommands = split.commands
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

            // 正文已经落定，接着画这一轮的图。
            //
            // 三个前置条件，缺一不画：
            // 1. 有 appContext：没有就存不了图
            // 2. 正文非空且不是失败占位符：模型没回来时画一张空图没有意义
            // 3. 没有 errorText：出错时画的图会误导用户
            val ctx = appContext
            val finalText = messages.firstOrNull { it.id == placeholder.id }?.content
            val placeholderTexts = setOf("（模型未就绪）", "（生成失败）", "（模型没有返回内容）")
            if (ctx != null && !finalText.isNullOrBlank() &&
                finalText !in placeholderTexts && errorText == null
            ) {
                drawForTurn(ctx, placeholder.id, finalText, turnCommands)
            }
        }
    }

    /**
     * 为这一轮出图。
     *
     * 为什么用 /generate 而不是 BackgroundGenerationService：
     * 那个 Service 是为「用户主动点生成、可以切后台慢慢跑」设计的，
     * 会发常驻通知、走 startForegroundService。聊天页里一轮一张图、
     * 秒级到几十秒，直接打 HTTP 更轻，也不会莫名其妙弹出通知。
     *
     * 失败只写 imageError，不影响文字部分 —— 一个画不出来的图
     * 不能把一整段剧情废掉。
     */
    private suspend fun drawForTurn(
        context: Context,
        messageId: Long,
        text: String,
        commands: List<String> = emptyList(),
    ) {
        updateImageState(messageId, progress = 0f, error = null)

        try {
            // 1. 这一轮提到谁，就把谁的卡拼进去。
            val mentioned = withContext(Dispatchers.IO) {
                CharacterStore.mentionedIn(context, text)
            }
            // vibe 是这一轮的场景标签（光线、天气、地点），它不属于任何角色卡。
            val vibe = CharacterTools.extractVibe(commands)
            val prompt = ImagePrompt.build(mentioned, vibe)
            if (prompt.isBlank()) {
                // 没有角色卡可用，这一轮就是纯文字。不是错误，静默跳过。
                updateImageState(messageId, progress = null, error = null)
                return
            }

            // 2. 用真实 tokenizer 把 prompt 收到 77 位以内。
            //    放在 IO 线程，因为这是阻塞式 HTTP。
            val fitted = withContext(Dispatchers.IO) {
                ImagePrompt.fitToBudget(prompt, BACKEND_HOST)
            }

            // 3. 出图。返回原始 RGB，自己转 Bitmap 存文件。
            val bitmap = withContext(Dispatchers.IO) {
                requestImage(fitted)
            }
            if (bitmap == null) {
                updateImageState(messageId, progress = null, error = "本轮配图没有画出来")
                return
            }

            val path = withContext(Dispatchers.IO) {
                saveImage(context, bitmap, messageId)
            }
            updateImageState(messageId, progress = null, error = null, imagePath = path)
        } catch (e: Exception) {
            Log.w("ChatState", "draw failed: ${e.message}")
            updateImageState(messageId, progress = null, error = e.message ?: "出图失败")
        }
    }

    /**
     * 调 /generate，读 SSE 直到 complete，返回位图。
     *
     * 后端在 complete 事件里给原始 RGB（base64），尺寸是 effective_width ×
     * effective_height。这里不复用 BackgroundGenerationService 的解析代码：
     * 那段带着预览帧、UltraFix、进度条这些这里用不上的东西。
     */
    private fun requestImage(prompt: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            val body = JSONObject().apply {
                put("prompt", prompt)
                put("negative_prompt", "")
                put("steps", IMAGE_STEPS)
                put("cfg", IMAGE_CFG)
                put("width", IMAGE_SIZE)
                put("height", IMAGE_SIZE)
                put("scheduler", "dpm")
                // 不要逐步预览：聊天页一帧一帧刷新没意义，还拖慢出图。
                put("show_diffusion_process", false)
                put("aspect_ratio", "1:1")
            }.toString()

            conn = (URL("http://$BACKEND_HOST/generate").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                // 出图是长任务，读超时给足 5 分钟。
                connectTimeout = 10_000
                readTimeout = 300_000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toByteArray()) }

            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w("ChatState", "generate http ${conn.responseCode}")
                return null
            }

            conn.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data: ")) continue
                    val data = line.substring(6).trim()
                    if (data == "[DONE]") break

                    val msg = JSONObject(data)
                    if (msg.optString("type") != "complete") continue

                    val b64 = msg.optString("image")
                    if (b64.isEmpty()) return null
                    val bytes = Base64.getDecoder().decode(b64)
                    val w = msg.optInt("width", IMAGE_SIZE)
                    val h = msg.optInt("height", IMAGE_SIZE)
                    return rgbToBitmap(bytes, w, h)
                }
            }
            null
        } catch (e: Exception) {
            Log.w("ChatState", "generate failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 后端给的是 3 字节一像素的裸 RGB，转成 ARGB_8888 位图 */
    private fun rgbToBitmap(rgb: ByteArray, width: Int, height: Int): Bitmap? {
        val need = width * height * 3
        if (rgb.size < need) {
            Log.w("ChatState", "rgb too short: ${rgb.size} < $need")
            return null
        }
        val pixels = IntArray(width * height)
        var i = 0
        var p = 0
        while (p < pixels.size) {
            val r = rgb[i].toInt() and 0xFF
            val g = rgb[i + 1].toInt() and 0xFF
            val b = rgb[i + 2].toInt() and 0xFF
            pixels[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            i += 3
            p++
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** 存到 filesDir/chat_images/，文件名带消息 id，重绘同一条会覆盖 */
    private fun saveImage(context: Context, bitmap: Bitmap, messageId: Long): String {
        val dir = File(context.filesDir, "chat_images").apply { mkdirs() }
        val file = File(dir, "msg_$messageId.png")
        file.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return file.absolutePath
    }

    private fun updateImageState(
        id: Long,
        progress: Float?,
        error: String?,
        imagePath: String? = null,
    ) {
        val index = messages.indexOfFirst { it.id == id }
        if (index < 0) return
        messages[index] = messages[index].copy(
            imageProgress = progress,
            imageError = error,
            imagePath = imagePath ?: messages[index].imagePath,
        )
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