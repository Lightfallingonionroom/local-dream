package com.xumeng.jian.data

import androidx.compose.runtime.Immutable
import java.io.File

/**
 * 一个本地大语言模型（GGUF）。
 *
 * 和生图模型一起挂在同一个 models 根目录下，但布局不同：
 *   生图模型：models/<id>/ 里放 SDXL/ clip.mnn / unet.mnn 等
 *   LLM：    models/<id>/ 里放一个或多个 .gguf
 *
 * 为什么单独一类而不复用 Model：
 *   Model 带 generationSize / isSdxl / ditKind 这些生图概念，
 *   LLM 一个都用不上；混在一起会让分类判断变成一堆 if。
 */
@Immutable
data class LlmModel(
    val id: String,
    val name: String,
    val dir: String,
    /** 主权重文件（第一个 .gguf） */
    val gguf: String,
    /** 目录内全部 .gguf，按体积降序。多分片时不止一个 */
    val allGguf: List<String> = emptyList(),
    /** 字节数，用于排序与显示 */
    val sizeBytes: Long = 0L,
    /** 从文件里读出的架构名（qwen3 / llama …），读不到就空 */
    val arch: String = "",
    /** 是否多分片（00001-of-0000N） */
    val isSplit: Boolean = false,
) {
    val sizeText: String
        get() {
            val gb = sizeBytes / 1024.0 / 1024.0 / 1024.0
            return if (gb >= 1.0) String.format("%.2f GB", gb) else String.format("%.0f MB", sizeBytes / 1024.0 / 1024.0)
        }
}

object LlmScanner {
    private const val TAG = "LlmScanner"

    /**
     * 扫描 models 根目录，找出所有含 .gguf 的子目录。
     *
     * 判定方式不用 marker 文件：GGUF 本身就是标记。
     * 生图模型目录里不会有 .gguf（就算有，也只会被当成 LLM，不会破坏生图）。
     */
    fun scan(modelsDir: File): List<LlmModel> {
        if (!modelsDir.exists() || !modelsDir.isDirectory) return emptyList()
        val out = mutableListOf<LlmModel>()
        modelsDir.listFiles()?.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            val ggufs = dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }
                ?.sortedByDescending { it.length() }
                ?: return@forEach
            if (ggufs.isEmpty()) return@forEach

            // 多分片时真正能加载的只有第一片（00001-of-0000N）
            val split = ggufs.firstOrNull { it.name.contains("-of-") }
            val main = split ?: ggufs.first()
            val total = ggufs.sumOf { it.length() }

            out.add(
                LlmModel(
                    id = dir.name,
                    name = dir.name,
                    dir = dir.absolutePath,
                    gguf = main.absolutePath,
                    allGguf = ggufs.map { it.absolutePath },
                    sizeBytes = total,
                    arch = readArch(main),
                    isSplit = split != null,
                ),
            )
        }
        return out.sortedByDescending { it.sizeBytes }
    }

    /**
     * 从 GGUF 头部读 architecture 名。
     *
     * GGUF 格式：magic(4) version(4) n_tensors(8) n_kv(8) 然后是一串 KV。
     * 第一个 KV 的 key 通常是 "general.architecture"，value 是字符串。
     * 这里只读到找到为止，不做完整解析——扫描 100 个模型也不会卡。
     */
    private fun readArch(f: File): String {
        return try {
            f.inputStream().buffered().use { ins ->
                val head = ByteArray(24)
                if (ins.read(head) != 24) return ""
                if (String(head, 0, 4) != "GGUF") return ""
                val nKv = readLongLE(head, 8)
                if (nKv <= 0 || nKv > 4096) return ""
                var found = ""
                var i = 0L
                while (i < nKv && found.isEmpty()) {
                    val keyLen = readLongLE(ins.readNBytes(8), 0)
                    if (keyLen <= 0 || keyLen > 512) break
                    val key = String(ins.readNBytes(keyLen.toInt()))
                    val type = readIntLE(ins.readNBytes(4), 0)
                    when (type) {
                        8 -> { // string
                            val vLen = readLongLE(ins.readNBytes(8), 0)
                            if (vLen < 0 || vLen > 4096) break
                            val v = String(ins.readNBytes(vLen.toInt()))
                            if (key == "general.architecture") found = v
                        }
                        4, 5, 6 -> ins.skipFully(4)
                        7 -> ins.skipFully(1)
                        10, 11, 12 -> ins.skipFully(8)
                        0, 1, 2, 3 -> ins.skipFully(1)
                        9 -> { // array：跳过
                            val elemType = readIntLE(ins.readNBytes(4), 0)
                            val cnt = readLongLE(ins.readNBytes(8), 0)
                            if (cnt < 0 || cnt > 1_000_000) break
                            when (elemType) {
                                8 -> repeat(cnt.toInt().coerceAtMost(64)) {
                                    val l = readLongLE(ins.readNBytes(8), 0)
                                    if (l > 0 && l < 4096) ins.skipFully(l)
                                }
                                4, 5, 6 -> ins.skipFully(4L * cnt)
                                7 -> ins.skipFully(cnt)
                                10, 11, 12 -> ins.skipFully(8L * cnt)
                                else -> ins.skipFully(cnt)
                            }
                        }
                        else -> break
                    }
                    i++
                }
                found
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun java.io.InputStream.skipFully(n: Long) {
        var left = n
        while (left > 0) {
            val s = skip(left)
            if (s <= 0) { read(); left-- } else left -= s
        }
    }

    private fun readLongLE(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    private fun readIntLE(b: ByteArray, off: Int): Int {
        var v = 0
        for (i in 3 downTo 0) v = (v shl 8) or (b[off + i].toInt() and 0xFF)
        return v
    }
}
