# 叙梦の笺 — 交接文档

最后更新：2026-12-09 22:40
当前 commit：178e4c2（CI 已全绿）

---

## 一、已完成并验证的部分

### 1. CI 构建链路（已全绿）
run `48316701061` / commit `178e4c2` 15 步全部 success，产物 152 MB。

曾经踩过的 5 个坑，改法都已在代码里：

| 坑 | 现象 | 改法 |
|---|---|---|
| `Process.pid()` | Android 上 Unresolved reference（Java 9+ API） | 只记日志，不取 pid |
| 字符串字面量裸换行 | `Syntax error: Expecting '"'` | 用 `"\n\n"` 转义 |
| keystore 路径 | `Keystore file 'app/xumeng.jks' not found` | `rootProject.file(storeName)` |
| artifact 路径 | 构建成功但 `total_count: 0` | 改为 `app/build/outputs/apk/**/*.apk` |
| submodule 被误删 | `git add app/src` 把 11 个 gitlink 记成删除 | 见下方恢复命令 |

submodule 恢复命令（本地 3rdparty 是空目录，必须用 cacheinfo）：
```bash
git ls-tree <good-commit> app/src/main/cpp/3rdparty/ \
 | while read mode type sha path; do
     git update-index --add --cacheinfo 160000,$sha,$path
   done
git ls-files -s app/src/main/cpp/3rdparty/ | wc -l   # 必须是 11
```
**提交前检查**：`git diff --cached --name-only` 里不能出现 `3rdparty`。

### 2. 生图 prompt 容量（结论已锁定 77）
waiIllustriousSDXL_v170 上限 **77 位 / 75 词**，`max_chunks = 1`。

硬证据：模型目录内无 `qnn_context.txt`、无 `154.patch`、无 `231.patch`、无 `unet.mnn`；
`cache/prompt_*.bin` 头为 `magic=PCLP, version=1, mode=3(kModeSdxlChunked), seq_len=77`，
`77 x 2048 + 1280 = 158976`，与文件长度 `(635928-24)/4` 完全一致。

`154/231` **不可得**，不是可选档位：
- `PipelineSdxl.hpp:207` 按 token 数拼 `model_dir_ + "/" + tokens + ".patch"`
- `QnnRuntime.hpp:213` 用 `ZSTD_decompress_usingDict(dctx, newBuffer, size, patch, patchLen, oldFile.data, oldFile.size)`
  以 `unet.bin` 为字典解压出**完整 UNet 权重**，必须在 UNet 转 QNN 时用 154 长 cross-attention 重导
- 官方 `xororz/sdxl-qnn` 的 47 个 zip、反编译的 `illustrious_v16` 包内**均无补丁**

### 3. token 预算实测（推翻了「45 个标签」）
真机 `/tokenize`，`max_length=77`：

| 标签数 | 形式 | token 数 | 结果 |
|---|---|---|---|
| 25 | 三词 | 75 | 不溢出 |
| 30 | 三词 | 86 | 溢出（offset 250）|
| 45 | 三词 | 112 | 溢出（offset 250）|
| 33 | 单词 | 68 | 不溢出 |

结论：**决定容量的是词数，不是标签个数**。代码按 `appearance <= 12、outfit <= 8、合计 <= 20、每条 1-2 词` 约束，
另有 `ImagePrompt.fitToBudget()` 二分削减兜底。

### 4. 本地大模型接入 Operit2（已可用）
provider `b1854e3f-d197-4e0f-90ba-ee2c87f04deb`「本地 ling 4B RP」，`OPENAI_LOCAL`，
endpoint `http://127.0.0.1:8899/v1/chat/completions`，模型 `ling`，`Context tokens: 8000`。

**必填参数**（否则只吐思考不出正文）：
```
chat_template_kwargs = {"enable_thinking": false}
  valueType OBJECT / category OTHER / isCustom true
```

模型本体：`hauhau-4b-unc-q4km.gguf`，Qwen3.5 系 4B RP 特化（`HauhauCS/Qwen3.5-4B-Uncensored-Aggressive`），
`n_params 4205751296`、`n_ctx 8192`、`n_ctx_train 262144`、`n_embd 2560`、`n_vocab 248320`、Q4_K_M、2.70 GB。

### 5. 保活（已实测生效）
- `KeepAliveService`：前台服务 `types=0x40000000`（SPECIAL_USE），常驻通知 `xumeng_keepalive`
- `PARTIAL_WAKE_LOCK 'xumeng:inference'` 已持有
- 1x1 透明悬浮窗，`SYSTEM_ALERT_WINDOW: allow`
- `BackendService`、`RemoteHostService` 均 isForeground=true
- 切后台 6 分钟后进程仍在（pid 未变）

---

## 二、未解决的核心 bug（交给下一位）

### 现象
在聊天页发消息，界面进入「生成中…」，气泡只有一个「…」，
120 秒后变成「（模型未就绪）」，顶部报：
> 本地模型服务没起来。回模型列表重新点一次该模型，或看日志确认 llama-server 是否解压成功。

### 已排除的可能
| 怀疑点 | 排查结果 |
|---|---|
| 8899 服务挂了 | 没挂。`curl /health` -> `{"status":"ok"}`，`/v1/chat/completions` 流式正常返回 |
| 明文 HTTP 被拦 | `network_security_config.xml` 已开 `cleartextTrafficPermitted=true`（base-config + localhost + 127.0.0.1）|
| INTERNET 权限 | `granted=true` |
| SSE 解析写错 | `LlmClient.parseChunk` 逻辑正确，`data: ` 前缀、`[DONE]`、`delta.content`、`reasoning_content` 都对 |
| 端口冲突 | 8899 被另一进程（uid 11105）占着，但那个进程**能正常服务**，不会造成超时 |

### 决定性证据
`/proc/net/tcp` 里查 8899 的连接，只有我 curl 的（uid 0），
**app（uid 11111）一次都没有建立过到 8899 的连接**。

`/slots` 显示所有 slot `is_processing:false`、`n_prompt_tokens:0` —— 请求根本没到达服务端。

所以问题在 app 内部，**在 `LlmClient.streamChat()` 的 OkHttp 调用之前或之中**，大概率是：
1. `ChatState.awaitServerAlive()` 里 `LlmRuntime.isServerAlive()` 恒为 false，导致 120s 空转后走超时分支
2. `LlmRuntime.startServer()` 因为 `assets/llama/` 解压或 `setExecutable` 失败返回 false
3. `ChatState` 的 `modelPath` 为 null，`startReply` 提前 return（但这会显示另一条错误文案）

### 建议下一步
```bash
# 1. 确认 assets 是否解压成功
adb shell run-as com.xumeng.jian ls -la files/llama-b13098/bin/

# 2. 看 LlmRuntime 的日志标签（目前 logcat 抓不到，说明可能根本没打）
adb logcat -s LlmRuntime:* LlmClient:* ChatState:*

# 3. 最小复现：跳过 awaitServerAlive，直接打 HTTP
#    在 ChatState.startReply 里临时把 awaitServerAlive() 改成 return true
```

注意：`LlmRuntime.PORT = 8899` 已经被 root 侧的 llama-server 占着。
app 自己起的 `llama-server` 会 bind 失败（`--host 127.0.0.1 --port 8899`），
但 `probeHealth()` 探到的是**别人的**服务，会返回 true。
这个「假就绪」是设计缺陷：`probeHealth` 只验 HTTP 200，不验 `/v1/models` 里的 model id 是不是自己要的那个。
**建议改成：app 用 8898 等独立端口，或 probeHealth 校验返回的 model 名。**

---

## 三、代码现状

### 本轮已回滚 / 未提交
用户明确要求导航层级保持原样，已回滚：
- `Navigation.kt`、`MainActivity.kt`、`ChatScreen.kt`、`ChatState.kt` 全部还原到 `178e4c2`
- `ModelListScreen.kt` 的返回按钮与 LLM 点击改道已还原
- `Preferences.kt` 的 `saveSelectedLlm` 已 `git checkout` 丢弃

### 已提交且应保留
- `ImagePrompt.kt`（137 行，`build` / `fitToBudget` / `tokenCount`）
- `CharacterTools.kt`（六条硬约束 + `extractVibe`）
- `ChatState.kt`（`drawForTurn` / `requestImage` / `rgbToBitmap` / `saveImage` / `updateImageState`）
- `LlmModel.kt`（`LlmScanner`，GGUF 头解析）
- `LlmClient.kt`、`LlmRuntime.kt`、`KeepAliveService.kt`、`FloatingDotManager.kt`

### 目录约定
- 模型根目录：`/sdcard/Download/LocalDream/models/<id>/`
- LLM 与生图模型共用这个根，GGUF 单文件也算一个模型目录
- 端口：`8899` = 本地 LLM（OpenAI 兼容）；`8081` = 生图 native backend（自有 `/generate` SSE、`/tokenize`，**不是 OpenAI 接口**）

### 打包命令
```bash
./gradlew assembleRelease \
  -PRELEASE_STORE_FILE=xumeng.jks \
  -PRELEASE_STORE_PASSWORD=xumeng2026 \
  -PRELEASE_KEY_ALIAS=xumeng \
  -PRELEASE_KEY_PASSWORD=xumeng2026 \
  --no-daemon --stacktrace
```

### 本机环境
SoC `SM8845`（DiT 阈值 >=8550，可用）、Android 17 / SDK 37、minSdk 28、16 GB 内存。

---

## 四、其他实测记录

### `/generate` 的 complete 事件字段
```json
{"type":"complete","image":"<base64>","format":"raw",
 "seed":123,"width":1024,"height":1024,"channels":3,
 "generation_time_ms":28600,"first_step_time_ms":2100}
```
裸 RGB，3 字节/像素，`rgbToBitmap` 按 `w*h*3` 校验。

### 三档出图速度（waiIllustriousSDXL_v170 / NPU / 1024）
单步约 2.0-2.3 秒，速度差完全由步数决定：
- `dpm`：28.6s / 40.9s / 62.3s（11 / 20 / 31 步）
- `dpm_sde_karras`：41.9s / 63.2s / 85.7s（17 / 30 / 47 步）
- `lcm`：19.9s / …（6 / 12 / 24 步）
