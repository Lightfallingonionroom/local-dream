package com.xumeng.jian.data

import androidx.compose.runtime.Immutable

/** 消息作者 */
enum class ChatRole { User, Assistant, System }

/**
 * 一条聊天消息。
 *
 * imagePath 为空表示这一轮没有出图。之所以把图片路径挂在消息上而不是
 * 单独列表：用户要的是「文字和图一起出来」，两者天生同属一轮。
 */
@Immutable
data class ChatMessage(
    val id: Long,
    val role: ChatRole,
    val content: String,
    // 流式输出时为 true，用于显示光标与禁用发送
    val streaming: Boolean = false,
    // 本轮生成的图片绝对路径，null 表示纯文本轮
    val imagePath: String? = null,
    // 图片生成中的进度 0f..1f，null 表示没在画
    val imageProgress: Float? = null,
    // 出图失败时的错误信息，用于在气泡里显示可重试提示
    val imageError: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
)

/**
 * 一次会话。
 *
 * 只保存 id 与绑定模型，消息流由 ChatStore 单独持有，
 * 避免大对象频繁拷贝导致重组抖动。
 */
@Immutable
data class ChatSession(
    val id: String,
    val title: String,
    val modelPath: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)
