import subprocess, time, urllib.request, json, sys
BASE="http://127.0.0.1:8899"
def therm():
    return subprocess.run("sh /root/llm/therm.sh",shell=True,capture_output=True,text=True).stdout.strip()
def chat(n=64):
    body={"messages":[{"role":"user","content":"写一段两百字的雨夜街景描写。"}],
          "temperature":0.9,"max_tokens":n,"chat_template_kwargs":{"enable_thinking":False}}
    req=urllib.request.Request(f"{BASE}/v1/chat/completions",data=json.dumps(body).encode(),
        headers={"Content-Type":"application/json"})
    t0=time.time(); d=json.loads(urllib.request.urlopen(req,timeout=300).read()); sec=time.time()-t0
    ct=d.get("usage",{}).get("completion_tokens",0)
    return round(ct/sec,2) if sec>0 else 0, ct, round(sec,2)
for i in range(6):
    tps,ct,sec = chat()
    print(f"轮{i+1}: {tps}t/s {ct}tok {sec}s | {therm()}", flush=True)
    time.sleep(3)
