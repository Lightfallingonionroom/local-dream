package com.xumeng.jian.data

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * 生图 prompt 的组装与预算收敛。
 *
 * 背景：我们用的是 CLIP 文本编码器，位置固定 77 个（[BOS] + 75 词 + [EOS]），
 * SDXL 的两个编码器各 77 位。这个模型（waiIllustriousSDXL_v170）没有
 * qnn_context.txt，也没有任何 .patch，所以 max_chunks = 1，
 * 上限就是 77 —— 超出的部分 UNet 的 cross-attention 根本看不到，等于白写。
 *
 * 为什么不能只靠提示词约束：4B 级模型数不清 token，让它「不超过 45 个标签」
 * 它无法自我验证。实测 45 个三词标签会到 112 token，早溢出了；而 33 个
 * 单词标签才 68 token。决定容量的不是标签个数，而是标签里的词数。
 *
 * 所以这里做两层：
 *   1. 提示词里给可执行的写法约束（CharacterTools.toolPrompt）
 *   2. 拼好之后用后端 /tokenize 实测，超了就按标签粒度往回削
 * 第二层是真正的保险，因为它是用模型自己的 tokenizer 量的。
 */
object ImagePrompt {

    private const val TAG = "ImagePrompt"

    /** 后端起不来的话，最多等这么久。7 秒足够一次本地 HTTP。 */
    private const val TOKENIZE_TIMEOUT_MS = 7000

    /**
     * 从角色卡 + 场景标签拼出生图 prompt。
     *
     * 去重但保持顺序：同一个标签出现两次没有意义，反而挤占预算。
     * 大小写不同视为同一个（danbooru 里 Long_Hair 和 long_hair 是一回事）。
     * 进 prompt 前统一把空格换成下划线 —— danbooru 标签的规范写法就是这样，
     * 而且下划线在 BPE 里比 ", " 省 token。
     */
    fun build(sceneChars: List<CharacterCard>, vibe: List<String> = emptyList()): String {
        val parts = mutableListOf<String>()
        sceneChars.forEach { card ->
            parts += card.appearance
            parts += card.outfit
        }
        parts += vibe

        val seen = HashSet<String>()
        val deduped = parts.asSequence()
            .map { it.trim().replace(' ', '_') }
            .filter { it.isNotEmpty() }
            .filter { seen.add(it.lowercase()) }
            .toList()

        return deduped.joinToString(", ")
    }

    /**
     * 把 prompt 削到实际装得下的长度。
     *
     * 做法是按标签从尾部一个个扔，二分找最大可用前缀，每批都问一次 /tokenize。
     * 为什么不用「估算词数」：CLIP 的 BPE 对下划线标签、数字、符号的切分
     * 不直观（1girl 是 3 个 token，solo 是 1 个），估算误差能到 30%，
     * 而这里只多花一两次本地 HTTP 就能量准。
     *
     * 不可用时的降级：后端没起来 / 请求失败就原样返回。
     * 宁可多写几个看不见的词，也不能因为量 token 失败就让用户出不了图。
     */
    fun fitToBudget(prompt: String, backendHost: String): String {
        if (prompt.isBlank()) return prompt

        val initial = tokenCount(prompt, backendHost) ?: return prompt
        if (initial.first <= initial.second) return prompt

        Log.i(TAG, "prompt overflows: ${initial.first}/${initial.second}, trimming")

        val tags = prompt.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tags.size <= 1) return prompt

        var lo = 1
        var hi = tags.size - 1
        var best = 1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val candidate = tags.take(mid).joinToString(", ")
            val count = tokenCount(candidate, backendHost) ?: return prompt
            if (count.first <= count.second) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }

        val trimmed = tags.take(best).joinToString(", ")
        Log.i(TAG, "trimmed to $best/${tags.size} tags")
        return trimmed
    }

    /**
     * 问后端这段文本占多少 token。返回 (count, maxLength)，失败返回 null。
     *
     * 后端返回的 max_length 是它自己算的真实上限
     * （max_chunks * 75 + 2，本模型这里是 77），比自己猜可靠。
     * 注意：调用方必须在 IO 线程上跑，这是阻塞式 HTTP。
     */
    fun tokenCount(text: String, backendHost: String): Pair<Int, Int>? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$backendHost/tokenize")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = TOKENIZE_TIMEOUT_MS
                readTimeout = TOKENIZE_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json")
            }
            val body = JSONObject().put("prompt", text).toString()
            conn.outputStream.use { it.write(body.toByteArray()) }

            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "tokenize http ${conn.responseCode}")
                return null
            }
            val resp = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(resp)
            val count = json.optInt("count", -1)
            val maxLength = json.optInt("max_length", -1)
            if (count < 0 || maxLength <= 0) return null
            count to maxLength
        } catch (e: Exception) {
            Log.w(TAG, "tokenize failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }
}