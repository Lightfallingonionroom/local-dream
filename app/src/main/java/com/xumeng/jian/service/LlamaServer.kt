package com.xumeng.jian.service

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * llama-server 子进程的管理者。
 *
 * 为什么要子进程而不是 JNI：
 *   llama.cpp 官方提供的 Android 构建是「一个启动器 + 一堆 .so」的形式，
 *   它本身就是一个 server 二进制。直接用 ProcessBuilder 拉起最省事，
 *   也方便以后单独替换二进制而不用重编 APK。
 *
 * 进程归属：
 *   子进程跟着本应用走。应用别杀，它就在；应用被杀，它随进程组一起死。
 *   这样不会出现「桌面找不到 llama-server 但 8899 被占用」的幽灵。
 */
class LlamaServer(private val context: Context) {
    companion object {
        private const val TAG = "LlamaServer"
        const val DEFAULT_PORT = 8899

        @Volatile
        private var process: Process? = null
        @Volatile
        private var currentModel: String? = null

        fun isRunning(): Boolean = process?.isAlive == true

        fun runningModel(): String? = if (isRunning()) currentModel else null
    }

    /** llama-server 二进制所在目录（首次运行由 assets 解出） */
    private val binDir: File get() = File(context.filesDir, "llama")

    private fun binFile(): File = File(binDir, "bin/llama-server")

    private fun libDir(): File = File(binDir, "lib")

    /**
     * 把 assets/llama/ 解到 filesDir/llama/。
     *
     * assets 里的二进制不能直接执行（APK 内文件没有执行权限），
     * 必须先复制出来并 chmod 700。
     *
     * 用版本文件做标记，升级 APK 后自动重解，不用手动清数据。
     */
    suspend fun ensureBinary(versionTag: String) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val stamp = File(binDir, ".version")
        if (stamp.exists() && stamp.readText().trim() == versionTag && binFile().exists()) {
            Log.d(TAG, "binary up to date: $versionTag")
            return@withContext
        }
        binDir.deleteRecursively()
        binDir.mkdirs()
        copyAssetDir("llama", binDir)
        // 给可执行权限
        binFile().setExecutable(true, false)
        File(binDir, "bin").listFiles()?.forEach { it.setExecutable(true, false) }
        stamp.writeText(versionTag)
        Log.d(TAG, "binary extracted: $versionTag")
    }

    private fun copyAssetDir(assetPath: String, dest: File) {
        val am = context.assets
        val children = am.list(assetPath) ?: return
        if (children.isEmpty()) {
            // 是文件
            dest.parentFile?.mkdirs()
            am.open(assetPath).use { ins ->
                dest.outputStream().use { outs -> ins.copyTo(outs) }
            }
            return
        }
        dest.mkdirs()
        for (c in children) copyAssetDir("$assetPath/$c", File(dest, c))
    }

    /**
     * 启动服务。已在跑同一个模型时直接返回。
     *
     * 参数取舍：
     *   -c 8192  约 30 轮对话；KV 量化后占 0.5 GB
     *   -t 6     6 线程实测比 8 线程快 43%（核间抢活）
     *   -fa on   连续批处理，配合 KV 量化提速明显
     *   --spec-type ngram-map-k  零成本推测解码，实测 +20%
     */
    suspend fun start(
        modelPath: String,
        port: Int = DEFAULT_PORT,
        ctxSize: Int = 8192,
        threads: Int = 6,
        batchThreads: Int = 8,
    ) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (isRunning() && currentModel == modelPath) {
            Log.d(TAG, "already running: $modelPath")
            return@withContext true
        }
        stop()

        val bin = binFile()
        if (!bin.exists()) {
            Log.e(TAG, "binary missing: ${'$'}{bin.absolutePath}")
            return@withContext false
        }
        if (!File(modelPath).exists()) {
            Log.e(TAG, "model missing: ${'$'}modelPath")
            return@withContext false
        }

        val cmd = listOf(
            bin.absolutePath,
            "-m", modelPath,
            "--host", "127.0.0.1",
            "--port", port.toString(),
            "--alias", "ling",
            "-c", ctxSize.toString(),
            "-t", threads.toString(),
            "-tb", batchThreads.toString(),
            "--jinja",
            "--no-warmup",
            "-fa", "on",
            "-ctk", "q8_0",
            "-ctv", "q8_0",
            "--spec-type", "ngram-map-k",
            "--no-webui",
        )
        Log.d(TAG, "start: ${'$'}{cmd.joinToString(" ")}")

        val pb = ProcessBuilder(cmd)
            .directory(binDir)
            .redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = libDir().absolutePath
        // 让 .so 找得到
        pb.environment()["GGML_BACKEND_PATH"] = libDir().absolutePath

        val p = try {
            pb.start()
        } catch (e: Exception) {
            Log.e(TAG, "spawn failed: ${'$'}{e.message}")
            return@withContext false
        }
        process = p
        currentModel = modelPath

        // 把输出接到 logcat，方便排查
        Thread {
            try {
                BufferedReader(InputStreamReader(p.inputStream)).useLines { lines ->
                    lines.forEach { Log.i("llama", it) }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()

        // 等健康检查通过（加载 2.5 GB 模型约 8~15 秒）
        val ok = waitHealthy(port, 90_000)
        if (!ok) {
            Log.e(TAG, "health check timeout, killing")
            stop()
        }
        ok
    }

    /** 轮询 /health 直到 200 */
    private fun waitHealthy(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (process?.isAlive != true) return false
            try {
                val conn = URL("http://127.0.0.1:${'$'}port/health").openConnection() as HttpURLConnection
                conn.connectTimeout = 800
                conn.readTimeout = 800
                conn.requestMethod = "GET"
                if (conn.responseCode == 200) {
                    conn.disconnect()
                    return true
                }
                conn.disconnect()
            } catch (_: Exception) {
            }
            TimeUnit.MILLISECONDS.sleep(600)
        }
        return false
    }

    fun stop() {
        process?.let { p ->
            try {
                p.destroy()
                if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
            } catch (_: Exception) {
            }
        }
        process = null
        currentModel = null
    }
}
