# 测试数据与脚本归档

来自 `~/llm/`（本地 llama.cpp 性能与质量基准）。最后更新 2026-12-09。

## 文件说明

| 文件 | 用途 |
|---|---|
| `bench_final.py` | 基准主脚本，输出 bench_*.json |
| `bench_D.json` / `E` / `G` / `H` | 四组基准结果（不同采样参数）|
| `longtest.py` | 长上下文测试 |
| `long_DSV4Pro.json` / `long_Hauhau.json` | 两个 4B RP 模型的长文结果 |
| `nsfw_test.py` | 越狱/拒答边界测试 |
| `spec_test.py` | 推测解码（ngram-map-k）效果测试 |
| `stress.py` | 并发压测 |
| `runner.sh` | 启动 llama-server 的原始命令行 |
| `therm.sh` | 温控/降频观测 |
| `svc-run.sh` / `svc-stop.sh` | 常驻服务启停 |

## 推荐的 llama-server 启动参数
```bash
llama-server -m <model.gguf> \
  --host 127.0.0.1 --port 8899 --alias ling \
  -c 8192 -t 6 -tb 8 \
  --jinja --no-warmup -fa on \
  -ctk q8_0 -ctv q8_0 \
  --spec-type ngram-map-k --no-webui
```
实测依据：
- `-t 6`：8 核开满反而因调度竞争降速（9.62 -> 5.48 t/s）
- `-fa on` + `-ctk/-ctv q8_0`：KV 量化，内存占用减半
- `--spec-type ngram-map-k`：推测解码，实测 +20%

## 思考链开关（重要）
这个模型族默认开 thinking，`max_tokens` 小于 2000 时预算全被 reasoning 吃光，`content` 为空：
```
finish_reason: length, content: "", reasoning: 2343 字
```
必须传：
```json
"chat_template_kwargs": {"enable_thinking": false}
```
关闭后同样请求只花 8-99 token。
