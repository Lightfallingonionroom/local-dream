package com.xumeng.jian.service

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * llama-server 子进程管理。
 *
 * 为什么走子进程而不是 JNI：
 * llama.cpp 官方发布的 Android 包就是一套动态链接的 bionic 可执行文件，
 * 与 NDK 编译的 .so 相比，它已经调好了 Hexagon NPU 后端与各版本 SoC 的分发，
 * 直接拿来跑比重新交叉编译稳定得多。现在的方式：
 * - 把 assets/llama/ 下的 bin 与 lib 解到 filesDir/llama/
 * - 用 ProcessBuilder 拉起 llama-server 可执行文件
 * - 用 HTTP /health 探活
 *
 * 二进制来源：llama.cpp 官方 release 的 llama-b*-bin-android-arm64-snapdragon
 * 包，依赖 /system/bin/linker64，只能在 Android 原生环境跑。
 */
object LlmRuntime {

    private const val TAG = "LlmRuntime"

    /** 解压后的目录名，改版本号时需要同步改这里以触发重解压 */
    private const val RUNTIME_VERSION = "b13098"
    private const val RUNTIME_DIR = "llama-$RUNTIME_VERSION"

    /** llama-server 默认端口，与 Web 版保持一致 */
    const val PORT = 8899

    private var process: Process? = null

    /** 是否随着保活服务自动拉起 */
    @Volatile
    var shouldAutoStart: Boolean = true

    @Volatile
    private var currentModel: String? = null

    fun isServerAlive(): Boolean {
        val p = process
        if (p != null && p.isAlive) return true
        return probeHealth()
    }

    fun probeHealth(): Boolean {
        return try {
            val url = URL("http://127.0.0.1:$PORT/health")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 1200
            conn.readTimeout = 1200
            conn.requestMethod = "GET"
            val code = conn.responseCode
            conn.disconnect()
            code == 200
        } catch (e: Exception) {
            false
        }
    }

    /** 当前正在服务的模型绝对路径 */
    fun servingModel(): String? = currentModel

    /**
     * 把 assets/llama/ 下的运行时释放到私有目录。
     * 每次都检查版本标记，已解压就跳过，避免每次启动拷几十 MB。
     */
    fun ensureRuntimeExtracted(context: Context): File? {
        val base = File(context.filesDir, RUNTIME_DIR)
        val marker = File(base, ".extracted")
        if (marker.isFile) return base

        return try {
            base.mkdirs()
            copyAssetDir(context, "llama", base)
            marker.writeText(RUNTIME_VERSION)
            Log.i(TAG, "runtime extracted to ${base.absolutePath}")
            base
        } catch (e: Exception) {
            Log.e(TAG, "extract failed: ${e.message}")
            null
        }
    }

    private fun copyAssetDir(context: Context, assetPath: String, dest: File) {
        val am = context.assets
        val children = am.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            // 是文件而不是目录
            val out = File(dest.parentFile, dest.name)
            am.open(assetPath).use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            // 可执行文件需要 +x，否则 ProcessBuilder 会报权限拒绝
            if (assetPath.endsWith("llama-server") || assetPath.contains("/bin/")) {
                out.setExecutable(true, false)
            }
            return
        }

        dest.mkdirs()
        for (child in children) {
            copyAssetDir(context, "$assetPath/$child", File(dest, child))
        }
    }

    /**
     * 启动 llama-server。
     *
     * 参数选择来自实测：
     * - -t 6      ：8 颗核心开满反而因调度竞争降速（实测 9.62 → 5.48 t/s）
     * - -fa on    ：flash attention，配合 KV 量化才能翻倍
     * - -ctk/-ctv q8_0：KV cache 量化，显存/内存占用降一半
     * - --spec-type ngram-map-k：推测解码，实测 +20%
     */
    @Synchronized
    fun startServer(
        context: Context,
        modelPath: String? = null,
        contextSize: Int = 8192,
        threads: Int = 6,
    ): Boolean {
        val model = modelPath ?: currentModel ?: return false
        val file = File(model)
        if (!file.isFile) {
            Log.e(TAG, "model not found: $model")
            return false
        }

        stopServer()

        val base = ensureRuntimeExtracted(context) ?: return false
        val binary = File(base, "bin/llama-server")
        if (!binary.isFile) {
            Log.e(TAG, "llama-server not found at ${binary.absolutePath}")
            return false
        }
        binary.setExecutable(true, false)

        return try {
            val pb = ProcessBuilder(
                binary.absolutePath,
                "-m", file.absolutePath,
                "-c", contextSize.toString(),
                "-t", threads.toString(),
                "-tb", "8",
                "-fa", "on",
                "-ctk", "q8_0",
                "-ctv", "q8_0",
                "--spec-type", "ngram-map-k",
                "--host", "127.0.0.1",
                "--port", PORT.toString(),
            ).apply {
                // 让子进程能找到同目录下的 .so：动态链接器需要 LD_LIBRARY_PATH
                environment()["LD_LIBRARY_PATH"] = File(base, "lib").absolutePath
                directory(base)
                redirectErrorStream(true)
            }

            val proc = pb.start()
            process = proc
            currentModel = model

            // 抽干输出，否则管道写满会让子进程阻塞。
            // 同时保留最后几行以便报错时定位。
            Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                        var kept = ArrayDeque<String>()
                        lines.forEach { line ->
                            kept.addLast(line)
                            if (kept.size > 40) kept.removeFirst()
                            Log.d(TAG, "llama: $line")
                        }
                        lastOutput = kept.toList()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "reader ended: ${e.message}")
                }
            }.apply { isDaemon = true }.start()

            // Process.pid() 是 Java 9+ API，在 Android 上并不存在（Android 的
            // Process 子类未实现它，编译期直接 Unresolved reference）。
            // minSdk 28 也不该去碰它，所以只记录启动成功。
            Log.i(TAG, "llama-server started")
            true
        } catch (e: Exception) {
            Log.e(TAG, "start failed: ${e.message}")
            false
        }
    }

    @Volatile
    var lastOutput: List<String> = emptyList()
        private set

    fun stopServer() {
        val p = process ?: return
        try {
            p.destroy()
            if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly()
            }
        } catch (e: Exception) {
            Log.w(TAG, "stop failed: ${e.message}")
        }
        process = null
    }
}
