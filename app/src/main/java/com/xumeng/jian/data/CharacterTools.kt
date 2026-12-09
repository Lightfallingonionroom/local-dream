package com.xumeng.jian.data

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 角色工具的解析与执行。
 *
 * 为什么不用 OpenAI function calling：
 * llama-server 虽然支持 tools 参数，但 4B 级模型在工具调用上很不稳，
 * 经常变成把 JSON 当正文念出来。改用「正文末尾附加一个注释块」的约定：
 * 模型写完正文，如果剧情里出现了新角色或角色有变化，自己追一行
 * <char>...</char>，客户端把这段抽掉再解析，正文不受影响。
 *
 * 格式：
 *   <char>{"action":"create","name":"林晓","role":"邻居","appearance":["long hair"]}</char>
 *
 * action 取值：
 *   create  新建角色卡
 *   update  按 id 或 name 更新已有角色卡
 *   delete  删除（很少用，但允许）
 *
 * 容错原则：解析失败就当没这回事，正文照常显示。
 * 因为一个坏掉的标签不能把整轮回复废掉。
 */
object CharacterTools {

    private const val TAG = "CharacterTools"

    /** 标签正则：允许属性顺序变化、允许内部换行 */
    private val TAG_REGEX = Regex("""<char>([\s\S]*?)</char>""", RegexOption.IGNORE_CASE)

    /** 从模型输出里把 char 块切出来，同时返回干净正文 */
    data class SplitResult(
        val cleanText: String,
        val commands: List<String>,
    )

    /**
     * 从 char 命令里把 vibe 数组抽出来。
     *
     * vibe 不进角色卡（它描述的是这一轮的场景，不是某个人），
     * 但它是生图 prompt 的一部分，所以单独取一次。
     * 解析失败就当没有，不能让一个坏字段拖死出图。
     */
    fun extractVibe(commands: List<String>): List<String> {
        val out = mutableListOf<String>()
        commands.forEach { cmd ->
            try {
                val arr = JSONObject(cmd).optJSONArray("vibe") ?: return@forEach
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
            } catch (_: Exception) {
                // 不是合法 JSON 就算了
            }
        }
        return out
    }

    fun split(raw: String): SplitResult {
        val commands = mutableListOf<String>()
        TAG_REGEX.findAll(raw).forEach { m ->
            commands.add(m.groupValues[1].trim())
        }
        val clean = TAG_REGEX.replace(raw, "").trim()
        return SplitResult(clean, commands)
    }

    /**
     * 执行一条命令。返回执行结果描述（用于调试日志与界面提示）。
     *
     * 注意：命令里的 name 是模型自己写的，可能和已有角色同名。
     * 同名时优先复用已有 id，避免同一个角色被建两次。
     */
    fun execute(context: Context, json: String): String? {
        return try {
            val obj = JSONObject(json)
            val action = obj.optString("action", "create").lowercase()

            when (action) {
                "create" -> create(context, obj)
                "update" -> update(context, obj)
                "delete" -> delete(context, obj)
                else -> {
                    Log.w(TAG, "unknown action: $action")
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "execute failed: ${e.message}")
            null
        }
    }

    private fun create(context: Context, obj: JSONObject): String? {
        val name = obj.optString("name").trim().ifEmpty { return null }

        // 同名去重：模型有时会在相邻两轮重复建同一个人
        val existing = CharacterStore.loadAll(context).firstOrNull { it.name == name }
        if (existing != null) {
            return update(context, obj.put("id", existing.id))
        }

        val card = CharacterCard(
            id = obj.optString("id").ifEmpty { generateId(name) },
            name = name,
            role = obj.optString("role"),
            appearance = obj.optJSONArray("appearance").toStringList(),
            outfit = obj.optJSONArray("outfit").toStringList(),
            personality = obj.optString("personality"),
            relation = obj.optString("relation"),
            notes = obj.optString("notes"),
            loraPath = obj.optString("loraPath"),
            loraWeight = obj.optDouble("loraWeight", 0.8).toFloat(),
        )
        CharacterStore.upsert(context, card)
        Log.i(TAG, "created character: ${card.name} (${card.id})")
        return "新角色：${card.name}"
    }

    private fun update(context: Context, obj: JSONObject): String? {
        val all = CharacterStore.loadAll(context)
        val id = obj.optString("id")
        val name = obj.optString("name")

        val target = when {
            id.isNotEmpty() -> all.firstOrNull { it.id == id }
            name.isNotEmpty() -> all.firstOrNull { it.name == name }
            else -> null
        } ?: return null

        // 只覆盖命令里明确给了的字段，没给就保留原值。
        // 这样模型改一句「她今天换了黑色大衣」时不用重发整个卡。
        val merged = target.copy(
            role = obj.optString("role", target.role),
            appearance = obj.optJSONArray("appearance")?.toStringList() ?: target.appearance,
            outfit = obj.optJSONArray("outfit")?.toStringList() ?: target.outfit,
            personality = obj.optString("personality", target.personality),
            relation = obj.optString("relation", target.relation),
            notes = obj.optString("notes", target.notes),
            loraPath = obj.optString("loraPath", target.loraPath),
            loraWeight = obj.optDouble("loraWeight", target.loraWeight.toDouble()).toFloat(),
            updatedAt = System.currentTimeMillis(),
        )
        CharacterStore.upsert(context, merged)
        Log.i(TAG, "updated character: ${merged.name}")
        return "更新：${merged.name}"
    }

    private fun delete(context: Context, obj: JSONObject): String? {
        val id = obj.optString("id")
        val name = obj.optString("name")
        val target = CharacterStore.loadAll(context).firstOrNull {
            (id.isNotEmpty() && it.id == id) || (name.isNotEmpty() && it.name == name)
        } ?: return null
        CharacterStore.delete(context, target.id)
        return "删除：${target.name}"
    }

    private fun generateId(name: String): String {
        val base = name.lowercase().replace(Regex("[^a-z0-9\u4e00-\u9fff]"), "")
        val suffix = (System.currentTimeMillis() % 100000).toString()
        return if (base.isEmpty()) "char_$suffix" else "${base}_$suffix"
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until length()) {
            optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        return out
    }

    /**
     * 给模型的指令说明。拼在 system prompt 末尾，
     * 告诉它什么时候该建角色、格式怎么写。
     *
     * 写得很克制：只给规则和例子，不堆砌形容词，
     * 因为 4B 模型对长提示词的遵循度会下降。
     */
    fun toolPrompt(): String = """
|当剧情中出现新的人物，或已有人物的外貌/穿着发生变化时，
|在正文之后另起一行，用 char 标签记录。不要写进正文里。
|
|格式示例：
|<char>{"action":"create","name":"林晓","role":"邻居家的姐姐",
|"appearance":["1girl","long black hair","brown eyes"],
|"outfit":["white sweater"],"personality":"温柔但有点强势",
|"relation":"住在隔壁，常来借东西"}</char>
|
|已有人物改变时用 action:"update"，并带上 id 或 name，只写变化的字段。
|没有新人物、没有变化时，不要输出 char 标签。
|
|appearance 和 outfit 必须用英文 danbooru 标签，不要写中文描述。
|
|标签写法硬约束（生图模型只认 75 个词，超过就画不出来）：
|1. appearance 最多 12 个标签，outfit 最多 8 个标签，加起来不超过 20 个。
|2. 每个标签只能是 1-2 个英文单词，用下划线连接，例如 long_hair、blue_eyes。
|3. 一个标签里不要写句子，不要写从句，不要写 she_has、with_a_ 这类连接词。
|4. 不要重复同义标签：appearance 里写了 long_hair，outfit 里只写服装。
|5. 标签之间不要加逗号，它们已经在数组里了。
|6. 宁可少写，不要多写。没写到的细节下一次可以补，写多了会整段被丢掉。
|
|换场时的画面标签（可选，vibe 字段）：
|当场景、时间、天气、光线有明显变化时，额外用 vibe 字段给 8 个以内的英文标签。
|vibe 用英文 danbooru 标签，不要写句子。没有变化就不写这个字段。
|""".trimIndent()
}
