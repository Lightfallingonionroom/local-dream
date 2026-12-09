package com.xumeng.jian.data

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LLM 模型（GGUF）扫描与元数据解析。
 *
 * 设计取舍：
 * - 不引入新的存储体系。LLM 与生图模型同放在 ModelStorage.modelsDir() 下，
 *   即 Download/LocalDream/models/<modelId>/，这样一个目录既能放 SDXL 也能放 GGUF，
 *   用户拷文件进来即可，不需要额外迁移脚本。
 * - GGUF 是单文件格式，所以一个模型目录里只要有一个 .gguf 就算已安装。
 * - 只解析 GGUF 头部前 1 MiB 的 KV 来取架构名和上下文，不全量读取，
 *   避免为展示列表把 2.5 GB 文件读一遍。
 */
object LlmScanner {

    private const val TAG = "LlmScanner"

    /** GGUF magic: "GGUF" 小端 */
    private const val GGUF_MAGIC = 0x46554747

    /** 只读头部这么多字节，足够覆盖 architecture / name / block_count 等关键 KV */
    private const val HEADER_READ_LIMIT = 1 shl 20

    private const val TYPE_UINT8 = 0
    private const val TYPE_INT8 = 1
    private const val TYPE_UINT16 = 2
    private const val TYPE_INT16 = 3
    private const val TYPE_UINT32 = 4
    private const val TYPE_INT32 = 5
    private const val TYPE_FLOAT32 = 6
    private const val TYPE_BOOL = 7
    private const val TYPE_STRING = 8
    private const val TYPE_ARRAY = 9
    private const val TYPE_UINT64 = 10
    private const val TYPE_INT64 = 11
    private const val TYPE_FLOAT64 = 12

    /**
     * 扫描全部 LLM 模型。
     *
     * 目录布局兼容两种：
     * 1. models/<modelId>/xxx.gguf      —— 与生图模型一致，推荐
     * 2. models/xxx.gguf                —— 单文件直接丢进来，也认
     */
    fun scan(context: Context): List<Model> {
        val root = Model.getModelsDir(context)
        if (!root.exists() || !root.isDirectory) return emptyList()

        val result = mutableListOf<Model>()

        root.listFiles()?.forEach { entry ->
            when {
                entry.isDirectory -> {
                    val gguf = entry.listFiles()
                        ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
                        ?.maxByOrNull { it.length() }
                    if (gguf != null) {
                        result.add(buildModel(entry.name, gguf))
                    }
                }

                entry.isFile && entry.name.endsWith(".gguf", ignoreCase = true) -> {
                    val id = entry.nameWithoutExtension
                    result.add(buildModel(id, entry))
                }
            }
        }

        return result.sortedBy { it.name.lowercase() }
    }

    private fun buildModel(id: String, file: File): Model {
        val meta = readGgufMeta(file)
        val sizeMb = file.length() / (1024L * 1024L)
        val arch = meta.architecture.ifEmpty { "gguf" }
        val params = meta.parameterLabel

        val desc = buildString {
            append(arch)
            if (params.isNotEmpty()) {
                append(" · ")
                append(params)
            }
            append(" · ")
            append("${sizeMb} MB")
        }

        return Model(
            id = id,
            name = meta.displayName.ifEmpty { id },
            description = desc,
            baseUrl = "",
            fileUri = "",
            approximateSize = "${sizeMb} MB",
            isDownloaded = true,
            isCustom = true,
            isLlm = true,
            llmFile = file.absolutePath,
            llmArchitecture = arch,
            llmContextLength = meta.contextLength,
            llmLayerCount = meta.blockCount,
        )
    }

    data class GgufMeta(
        val architecture: String = "",
        val displayName: String = "",
        val parameterLabel: String = "",
        val contextLength: Int = 0,
        val blockCount: Int = 0,
    )

    /**
     * 读 GGUF 头部的 KV 区。任何解析异常都返回部分结果，
     * 因为一个能跑起来的模型比一个精确的描述重要 —— 列表里宁可显示
     * 文件名，也不能因为某条 KV 不认识就把模型藏起来。
     */
    fun readGgufMeta(file: File): GgufMeta {
        var arch = ""
        var name = ""
        var ctxLen = 0
        var blocks = 0
        var sizeLabel = ""

        try {
            RandomAccessFile(file, "r").use { raf ->
                val readLen = minOf(raf.length(), HEADER_READ_LIMIT.toLong()).toInt()
                if (readLen < 24) return GgufMeta()

                val bytes = ByteArray(readLen)
                raf.readFully(bytes)
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

                val magic = buf.int
                if (magic != GGUF_MAGIC) {
                    Log.w(TAG, "not a gguf: ${file.name}")
                    return GgufMeta()
                }

                val version = buf.int
                if (version < 2) {
                    return GgufMeta(displayName = file.nameWithoutExtension)
                }

                buf.long // tensorCount
                val kvCount = buf.long

                var i = 0L
                while (i < kvCount && buf.remaining() > 8) {
                    val key = readString(buf) ?: break
                    val type = buf.int

                    when {
                        key == "general.architecture" -> {
                            arch = readStringValue(buf, type) ?: ""
                        }

                        key == "general.name" -> {
                            name = readStringValue(buf, type) ?: ""
                        }

                        key.endsWith(".context_length") -> {
                            ctxLen = readIntValue(buf, type) ?: 0
                        }

                        key.endsWith(".block_count") -> {
                            blocks = readIntValue(buf, type) ?: 0
                        }

                        else -> skipValue(buf, type)
                    }
                    i++
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "gguf meta read failed for ${file.name}: ${e.message}")
        }

        // 参数量粗估：用文件体积映射到常见档位，够用户在列表里区分 4B / 8B
        sizeLabel = if (blocks > 0) {
            val gb = file.length() / (1024.0 * 1024.0 * 1024.0)
            when {
                gb < 1.0 -> "<1B"
                gb < 1.8 -> "~1.5B"
                gb < 2.4 -> "~2B"
                gb < 3.2 -> "~3B"
                gb < 5.5 -> "~4B"
                gb < 7.5 -> "~7B"
                gb < 10.0 -> "~8B"
                gb < 16.0 -> "~14B"
                else -> ">16B"
            }
        } else {
            ""
        }

        return GgufMeta(
            architecture = arch,
            displayName = name,
            parameterLabel = sizeLabel,
            contextLength = ctxLen,
            blockCount = blocks,
        )
    }

    private fun readString(buf: ByteBuffer): String? = try {
        val len = buf.long
        if (len < 0 || len > buf.remaining()) return null
        val arr = ByteArray(len.toInt())
        buf.get(arr)
        String(arr, Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }

    private fun readStringValue(buf: ByteBuffer, type: Int): String? {
        return if (type == TYPE_STRING) readString(buf) else {
            skipValue(buf, type)
            null
        }
    }

    private fun readIntValue(buf: ByteBuffer, type: Int): Int? {
        return when (type) {
            TYPE_UINT8 -> buf.get().toInt() and 0xFF
            TYPE_INT8 -> buf.get().toInt()
            TYPE_UINT16 -> buf.short.toInt() and 0xFFFF
            TYPE_INT16 -> buf.short.toInt()
            TYPE_UINT32, TYPE_INT32 -> buf.int
            TYPE_UINT64, TYPE_INT64 -> buf.long.toInt()
            else -> {
                skipValue(buf, type)
                null
            }
        }
    }

    private fun skipValue(buf: ByteBuffer, type: Int) {
        when (type) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> buf.get()
            TYPE_UINT16, TYPE_INT16 -> buf.short
            TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> buf.int
            TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> buf.long
            TYPE_STRING -> readString(buf)
            TYPE_ARRAY -> {
                val itemType = buf.int
                val count = buf.long
                var i = 0L
                while (i < count && buf.remaining() > 0) {
                    skipValue(buf, itemType)
                    i++
                }
            }

            else -> throw IllegalStateException("unknown gguf value type $type")
        }
    }
}
