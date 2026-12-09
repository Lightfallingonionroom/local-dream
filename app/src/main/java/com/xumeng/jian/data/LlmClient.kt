package com.xumeng.jian.data

import android.util.Log
import com.xumeng.jian.utils.Http
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地 llama-server 的 OpenAI 兼容客户端。
 *
 * 为什么走 /v1/chat/completions 而不是 /completion：
 * chat 端点会自动套用 GGUF 自带的 chat template，不需要客户端拼接
 * <|im_start|> 这些标记。换模型时不用改代码。
 *
 * 重要：这个模型族（Qwen3.5 微调）会先输出 reasoning_content 再输出
 * content。如果把两者混在一起，界面上会把思考链当成正文显示。
 * 所以这里把它们分开，只把 content 当正文，reasoning 单独回传。
 */
object LlmClient {

    private const val TAG = "LlmClient"
    private const val JSON = "application/json; charset=utf-8"

    /** 流式事件 */
    sealed interface Delta {
        /** 正文增量 */
        data class Content(val text: String) : Delta

        /** 思考链增量，默认不显示 */
        data class Reasoning(val text: String) : Delta

        /** 结束，附带结束原因 */
        data class Done(val finishReason: String?) : Delta

        data class Error(val message: String) : Delta
    }

    /** 一条发给模型的对话 */
    data class Wire(
        val role: String,
        val content: String,
    )

    /**
     * 发起一次流式对话。
     *
     * @param port llama-server 端口
     * @param messages 完整上下文（含 system）
     * @param temperature 从 0 到 2；写作用 0.8 左右
     * @param maxTokens 上限，防止模型跑飛
     */
    fun streamChat(
        port: Int,
        messages: List<Wire>,
        temperature: Double = 0.8,
        topP: Double = 0.95,
        // 实测依据：Hauhau-4B 的思考链能到 2000+ token。若 max_tokens
        // 小于这个量，预算全被 reasoning 吃光，content 直接是空串
        // （实测 finish_reason=length, content 长度 0, reasoning 2343 字）。
        maxTokens: Int = 1024,
        // 是否允许模型先写思考链。默认 false —— 实测开启时 800 token
        // 预算全被 2343 字的草稿吃光，正文直接为空。
        enableThinking: Boolean = false,
    ): Flow<Delta> = callbackFlow {
        // 流式请求不能设读超时，否则长思考会被当成断流
        val client = Http.client.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .build()

        val payload = JSONObject().apply {
            put("stream", true)
            put("temperature", temperature)
            put("top_p", topP)
            put("max_tokens", maxTokens)
            // 思考链开关透传给 chat template。
            // 实测（Hauhau-4B Q4_K_M）：
            //   true  -> reasoning 2343 字 + content 0 字，finish=length
            //   false -> reasoning 0 字 + content 137 字，只花 99 token
            // 所以默认关。用户可在设置里打开。
            put("chat_template_kwargs", JSONObject().put("enable_thinking", enableThinking))
            put(
                "messages",
                JSONArray().apply {
                    messages.forEach { m ->
                        put(
                            JSONObject().apply {
                                put("role", m.role)
                                put("content", m.content)
                            },
                        )
                    }
                },
            )
        }

        val request = Request.Builder()
            .url("http://127.0.0.1:$port/v1/chat/completions")
            .post(payload.toString().toRequestBody(JSON.toMediaType()))
            .build()

        val call = client.newCall(request)

        val reader = try {
            val response = call.execute()
            if (!response.isSuccessful) {
                val body = response.body?.string().orEmpty()
                trySendBlocking(Delta.Error("HTTP ${response.code}: ${body.take(200)}"))
                close()
                return@callbackFlow
            }
            BufferedReader(InputStreamReader(response.body!!.byteStream(), Charsets.UTF_8))
        } catch (e: Exception) {
            trySendBlocking(Delta.Error(e.message ?: "connect failed"))
            close()
            return@callbackFlow
        }

        // 解析放在独立线程：callbackFlow 的块本身不该阻塞
        val worker = Thread {
            try {
                var line = reader.readLine()
                while (line != null) {
                    if (line.startsWith("data: ")) {
                        val data = line.substring(6).trim()
                        if (data == "[DONE]") {
                            trySendBlocking(Delta.Done(null))
                            break
                        }
                        parseChunk(data)?.let { trySendBlocking(it) }
                    }
                    line = reader.readLine()
                }
            } catch (e: Exception) {
                Log.w(TAG, "stream ended: ${e.message}")
            } finally {
                try {
                    reader.close()
                } catch (_: Exception) {
                }
                close()
            }
        }.apply {
            isDaemon = true
            name = "llm-stream"
            start()
        }

        awaitClose {
            call.cancel()
            worker.interrupt()
        }
    }

    /**
     * 解析单个 SSE data 行。
     *
     * 一个 chunk 里可能同时有 reasoning_content 和 content（很少见），
     * 此时只发 content，reasoning 丢了不影响阅读。
     */
    private fun parseChunk(data: String): Delta? {
        return try {
            val obj = JSONObject(data)
            val choices = obj.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val choice = choices.getJSONObject(0)

            val finish = choice.optString("finish_reason", "")
            if (finish.isNotEmpty() && finish != "null") {
                return Delta.Done(finish)
            }

            val delta = choice.optJSONObject("delta") ?: return null
            val content = delta.optString("content", "")
            if (content.isNotEmpty()) return Delta.Content(content)

            val reasoning = delta.optString("reasoning_content", "")
            if (reasoning.isNotEmpty()) return Delta.Reasoning(reasoning)

            null
        } catch (e: Exception) {
            Log.w(TAG, "bad chunk: ${e.message}")
            null
        }
    }
}
