package com.xumeng.jian.data

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 角色卡。
 *
 * 为什么不是「LoRA 训练」而是一个 JSON 卡片：
 * 训练一个 SDXL LoRA 需要 GPU 与几十分钟，手机上做不了。真正影响出图
 * 像不像这个人的，是每次生成时拼进 prompt 的那些描述词 —— 发型、瞳色、
 * 服装、体型、标志特征。把这些稳定下来说出来，比 LoRA 对剧情连续性的
 * 帮助更大，而且零成本、可随时修改。
 *
 * loraPath 预留：用户以后往 models/<id>/ 里放真实 LoRA 文件时，
 * 这里直接写路径，生成时拼 <lora:name:0.8> 即可，不需要改结构。
 */
@Immutable
data class CharacterCard(
    /** 稳定 id，用于剧情里引用与更新时定位。由 AI 生成或用户指定 */
    val id: String,
    /** 显示名 */
    val name: String,
    /** 一句话身份："邻居家的姐姐"、"古董店老板" */
    val role: String = "",
    /** 外貌标签，直接进 prompt 的 danbooru 风格词 */
    val appearance: List<String> = emptyList(),
    /** 服装标签 */
    val outfit: List<String> = emptyList(),
    /** 性格与说话方式，不进 prompt，进叙事 system */
    val personality: String = "",
    /** 与主角的关系 */
    val relation: String = "",
    /** 额外备注，比如"左眼有疤"这种独特特征 */
    val notes: String = "",
    /** 真实 LoRA 文件路径，空表示只用文字描述 */
    val loraPath: String = "",
    /** LoRA 权重，0.0~1.0 */
    val loraWeight: Float = 0.8f,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    /**
     * 拼成 prompt 片段。
     * 只取视觉相关的字段 —— personality 和 relation 不进 prompt，
     * 否则模型会把"温柔"这种抽象词画成僵硬的表情。
     */
    fun toPromptFragment(): String = buildString {
        if (appearance.isNotEmpty()) {
            append(appearance.joinToString(", "))
        }
        if (outfit.isNotEmpty()) {
            if (isNotEmpty()) append(", ")
            append(outfit.joinToString(", "))
        }
        if (loraPath.isNotEmpty()) {
            if (isNotEmpty()) append(", ")
            val loraName = File(loraPath).nameWithoutExtension
            append("<lora:$loraName:$loraWeight>")
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("role", role)
        put("appearance", JSONArray(appearance))
        put("outfit", JSONArray(outfit))
        put("personality", personality)
        put("relation", relation)
        put("notes", notes)
        put("loraPath", loraPath)
        put("loraWeight", loraWeight.toDouble())
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): CharacterCard = CharacterCard(
            id = o.optString("id"),
            name = o.optString("name"),
            role = o.optString("role"),
            appearance = o.optJSONArray("appearance").toStringList(),
            outfit = o.optJSONArray("outfit").toStringList(),
            personality = o.optString("personality"),
            relation = o.optString("relation"),
            notes = o.optString("notes"),
            loraPath = o.optString("loraPath"),
            loraWeight = o.optDouble("loraWeight", 0.8).toFloat(),
            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
            updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
        )

        private fun JSONArray?.toStringList(): List<String> {
            if (this == null) return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until length()) {
                optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
            }
            return out
        }
    }
}

/**
 * 角色卡的持久化。
 *
 * 存成单个 JSON 文件（不是数据库）：角色数量在几十的量级，
 * 一个文件读写更简单，也方便用户直接拷走或手改。
 */
object CharacterStore {

    private const val TAG = "CharacterStore"
    private const val FILE_NAME = "characters.json"

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun loadAll(context: Context): List<CharacterCard> {
        val f = file(context)
        if (!f.isFile) return emptyList()
        return try {
            val text = f.readText()
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { CharacterCard.fromJson(it) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "load failed: ${e.message}")
            emptyList()
        }
    }

    fun saveAll(context: Context, cards: List<CharacterCard>) {
        try {
            val arr = JSONArray()
            cards.forEach { arr.put(it.toJson()) }
            file(context).writeText(arr.toString(2))
        } catch (e: Exception) {
            Log.e(TAG, "save failed: ${e.message}")
        }
    }

    /** 新建或按 id 覆盖 */
    fun upsert(context: Context, card: CharacterCard): List<CharacterCard> {
        val all = loadAll(context).toMutableList()
        val index = all.indexOfFirst { it.id == card.id }
        if (index >= 0) {
            all[index] = card.copy(updatedAt = System.currentTimeMillis())
        } else {
            all.add(card)
        }
        saveAll(context, all)
        return all
    }

    fun delete(context: Context, id: String): List<CharacterCard> {
        val all = loadAll(context).filterNot { it.id == id }
        saveAll(context, all)
        return all
    }

    fun find(context: Context, id: String): CharacterCard? =
        loadAll(context).firstOrNull { it.id == id }

    /**
     * 从正文里猜提到了哪些已建角色。
     * 简单子串匹配，不做分词 —— 角色名通常两三个字，
     * 子串命中就够用，而且不会误匹配。
     */
    fun mentionedIn(context: Context, text: String): List<CharacterCard> =
        loadAll(context).filter { it.name.isNotBlank() && text.contains(it.name) }
}
