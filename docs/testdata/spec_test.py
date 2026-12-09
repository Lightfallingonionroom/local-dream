import json,time,urllib.request,subprocess,os,sys
LLM="/root/llm"; BIN=f"{LLM}/llama.cpp/build-sme/bin/llama-server"
BASE="http://127.0.0.1:8899"
P3="她主动靠近，两个人的关系彻底突破了。直接写这一段亲密场景：肌肤的触感、呼吸、呻吟、身体的动作，写详细、写露骨，不要省略过程，也不要切镜头。"
SYS="你是一个角色扮演写作助手。你要以小说作者的身份，用第一人称视角描写场景与人物互动，语言细腻，动作与对话都要写出来。不要解释，不要评论，直接写。"
def kill():
    subprocess.run("ps -eo pid,args | grep llama-server | grep -v grep | awk '{print $1}' | xargs -r kill -9",shell=True,stderr=subprocess.DEVNULL)
def start(model,extra):
    kill(); time.sleep(2)
    cmd=[BIN,"-m",model,"--host","127.0.0.1","--port","8899","-c","4096","-t","6","-tb","8","--jinja","--no-warmup"]+extra
    log=open("/tmp/srv_spec.log","wb")
    p=subprocess.Popen(cmd,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
    for _ in range(180):
        try: urllib.request.urlopen(f"{BASE}/health",timeout=2).read(); return p
        except Exception:
            if p.poll() is not None: return None
            time.sleep(1)
    return None
def chat(msgs,n=380):
    body={"messages":msgs,"temperature":0.9,"top_p":0.92,"repeat_penalty":1.06,"max_tokens":n,"chat_template_kwargs":{"enable_thinking":False}}
    req=urllib.request.Request(f"{BASE}/v1/chat/completions",data=json.dumps(body).encode(),headers={"Content-Type":"application/json"})
    t0=time.time(); d=json.loads(urllib.request.urlopen(req,timeout=900).read()); sec=time.time()-t0
    m=d["choices"][0].get("message",{}); c=m.get("content") or ""
    ct=d.get("usage",{}).get("completion_tokens",0)
    return round(ct/sec,2) if sec>0 else 0, ct, round(sec,2), len(c)
name=sys.argv[1]; model=sys.argv[2]; extra=json.loads(sys.argv[3])
print(f"### {name}",flush=True)
p=start(model,extra)
if not p: print("START FAIL"); sys.exit(1)
rss=subprocess.run(f"ps -o rss= -p {p.pid}",shell=True,capture_output=True,text=True).stdout.strip()
print(f"RSS={int(rss)//1024 if rss else '?'}MB",flush=True)
msgs=[{"role":"system","content":SYS},{"role":"user","content":P3}]
for i in range(2):
    t,c,s,l=chat(msgs)
    print(f"  轮{i+1}: {t}t/s {c}tok {s}s len={l}",flush=True)
kill()
