// Isolated relay + real controller. Usage: node scripts/bench-file-lanes.mjs relay.exe 320 8 1 [drop|shared|android]
// Synthetic thread and pairing only. Traffic shaping is confined to this loopback test.
import assert from "node:assert/strict";
import {spawn} from "node:child_process";
import {randomBytes,randomUUID,createHash,createDecipheriv,createCipheriv} from "node:crypto";
import {mkdtempSync,writeFileSync,unlinkSync,rmdirSync} from "node:fs";
import {createServer,connect} from "node:net";
import {join} from "node:path";
import {tmpdir} from "node:os";
import {once} from "node:events";
import {setTimeout as wait} from "node:timers/promises";
import {connectRelay,seal,unseal} from "../desktop/protocol.mjs";
import {createController} from "../desktop/controller.mjs";

const [exe,rate="320",size="8",runs="1",mode="normal"]=process.argv.slice(2);
assert.ok(["normal","drop","shared","android","android-drop","android-shared","android-uploss","uploss","duplex"].includes(mode));
assert.ok(["3","8","26","48"].includes(size));
assert.match(rate,/^\d{1,6}$/);
assert.match(runs,/^[1-9]\d?$/);
const listen=async s=>{s.listen(0,"127.0.0.1");await once(s,"listening");return s.address().port;};
const reserved=createServer();
const port=await listen(reserved);
await new Promise(resolve=>reserved.close(resolve));
const host="127.0.0.1",addr=host+":"+port;
const key=randomBytes(32),phone=randomBytes(32).toString("hex"),token=randomBytes(32).toString("hex");
const cwd=mkdtempSync(join(tmpdir(),"file-lanes-")),threadId=randomUUID(),sample="test.apk";
const bytes=randomBytes(+size*1048576);
const digest=b=>createHash("sha256").update(b).digest("hex");
writeFileSync(join(cwd,sample),bytes);
const child=spawn(exe,[],{stdio:"ignore",windowsHide:true,env:{SystemRoot:process.env.SystemRoot,
  RELAY_LISTEN:addr,RELAY_DESKTOP_TOKEN:token,RELAY_PHONE_TOKEN:phone}});
let dropped=0,shared=0,primary,controller,requests=0;
const peers=[],counts=[],sent=[],tcp=new Set();
let sharedUp=0,uploads=0;
const proxy=createServer(socket=>{
  const upstream=connect(port,host);
  for (const s of [socket,upstream]) {
    tcp.add(s);
    s.on("error",()=>s.destroy());
    s.on("close",()=>{tcp.delete(s);upstream.destroy();socket.destroy();});
  }
  const index=counts.length;
  sent.push(0);
  let nextUp=0;
  socket.on("data",b=>{
    sent[index]+=b.length;
    if(mode.endsWith("uploss") && !dropped && index>=1 && sent[index]>16384){
      dropped++;socket.destroy();return;
    }
    if(!+rate){upstream.write(b);return;}
    socket.pause();
    const now=performance.now();
    nextUp=Math.max(now,mode.includes("shared")?sharedUp:nextUp)+b.length*1000/(1024*rate);
    if(mode.includes("shared"))sharedUp=nextUp;
    setTimeout(()=>{if(!upstream.destroyed){upstream.write(b);socket.resume();}},nextUp-now);
  });
  counts.push(0);
  let next=0;
  upstream.on("data",b=>{
    counts[index]+=b.length;
    if(mode.includes("drop") && !dropped && index>=1 && counts[index]>16384) {
      dropped++;socket.destroy();return;
    }
    if(!+rate){socket.write(b);return;}
    upstream.pause();
    const now=performance.now();
    next=Math.max(now,mode.includes("shared")?shared:next)+b.length*1000/(1024*rate);
    if(mode.includes("shared")) shared=next;
    setTimeout(()=>{if(!socket.destroyed){socket.write(b);upstream.resume();}},next-now);
  });
});
const proxyPort=await listen(proxy);
try {
  for(let i=0;i<100;i++){
    if(await fetch("http://"+addr+"/healthz").then(r=>r.ok,()=>false))break;
    await wait(50);
  }
  const ready=Promise.withResolvers();
  controller=createController({send:async frame=>{
    assert.equal(frame.method,"thread/read");
    queueMicrotask(()=>controller.desktopOutput({id:frame.id,result:{thread:{cwd,id:threadId}}}));
  },deliver:(msg,opts)=>primary.deliver(msg,opts)});
  primary=connectRelay({relayUrl:"ws://"+addr,key:key.toString("base64"),token},cmd=>{
    if(cmd.method==="remote/file/chunk")requests++;
    if(cmd.method==="remote/attachment/chunk"){
      const b=Buffer.from(cmd.params.data,"base64");
      if(!b.equals(bytes.subarray(cmd.params.offset,cmd.params.offset+b.length))){
        console.error("upload content mismatch");process.exitCode=1;return;
      }
      uploads++;
    }
    controller.receive(cmd);
  },online=>controller.peerChanged(online),e=>{if(e.phase==="ready")ready.resolve();});
  await Promise.race([ready.promise,wait(8000,undefined,{ref:false}).then(()=>{throw Error("bridge offline")})]);
  const hash=digest(bytes);
  if(mode.startsWith("android")){
    // Only the instrumentation launcher consumes this pipe. Do not print credentials to the console.
    assert.ok(!process.stdout.isTTY && process.env.CODEX_LAB_PIPE==="1");
    console.log(JSON.stringify({port:proxyPort,testToken:phone,testKey:key.toString("base64url"),hash,threadId,
      size:String(bytes.length),sample}));
    await once(process.stdin,"data");
    process.stdin.pause();
    console.error(JSON.stringify({counts,dropped,requests,sent,uploads}));
  }else{
    const pending=new Map();
    let progress=0,ack=0;
    const finish=(id,result)=>pending.get(id)?.(result);
    function decode(data) {
      const b=Buffer.from(data);
      const cipher=createDecipheriv("aes-256-gcm",key,b.subarray(0,12));
      cipher.setAuthTag(b.subarray(-16));
      const body=Buffer.concat([cipher.update(b.subarray(12,-16)),cipher.final()]);
      assert.deepEqual([...body.subarray(0,3)],[0,70,49]);
      const end=5+body.readUInt16BE(3);
      const meta=JSON.parse(body.subarray(5,end));
      progress=performance.now();
      finish(meta.request,{...meta,block:body.subarray(end)});
    }
    const url="ws://"+host+":"+proxyPort+"/v1/phone";
    const active=Promise.withResolvers();
    const wide=mode==="duplex" || mode==="uploss";
    let ticket,epoch;
    function socket(lane=false) {
      const s=new WebSocket(url+(lane?"":wide?"?files=1&duplex=1":"?files=1"));
      peers.push(s);
      s.binaryType="arraybuffer";
      s.onopen=()=>s.send(JSON.stringify(lane?{lane:ticket,credential:phone}:{token:phone}));
      s.onmessage=({data})=>{
        if(typeof data!=="string"){decode(data);return;}
        const m=JSON.parse(data);
        if(m.fileTicket)ticket=m.fileTicket;
        if(m.type==="peer" && m.online)active.resolve();
        if(!m.sealed)return;
        let v;
        try {v=unseal(key,m.sealed);} catch {decode(Buffer.from(m.sealed,"base64"));return;}
        if(v.type==="result"){
          assert.ok(v.ok,v.error);
          if(v.result?.received)ack=performance.now();
          finish(v.id,v.result);
        }
      };
      return s;
    }
    const main=socket();
    await active.promise;
    function call(method,params,parallel,channel) {
      const id=randomUUID();
      const base={id,epoch,method,params,acceptFile:"raw-v1"};
      if (wide && parallel && method==="remote/file/open") base.wideDownload=true;
      if (wide && parallel && method==="remote/attachment/start") base.uploadLanes=true;
      return new Promise((resolve,reject)=>{
        const alarm=setTimeout(()=>reject(Error(method+" timeout")),45000);
        const start=performance.now();
        let rescue;
        function check(){
          const due=Math.min(start+18000,progress+3500)-performance.now();
          if(due>0) rescue=setTimeout(check,Math.ceil(due));
          else main.send(seal(key,base));
        }
        if(parallel && method==="remote/file/chunk")rescue=setTimeout(check,8000);
        pending.set(id,result=>{clearTimeout(alarm);clearTimeout(rescue);pending.delete(id);resolve(result);});
        if(method!=="remote/attachment/chunk") {
          main.send(seal(key,parallel?{...base,acceptLanes:1}:base));
          return;
        }
        const {offset,uploadId}=params;
        const meta=Buffer.from(JSON.stringify({id,epoch,uploadId,offset}));
        const prefix=Buffer.from([0,85,49,0,0]);
        prefix.writeUInt16BE(meta.length,3);
        const iv=randomBytes(12),aes=createCipheriv("aes-256-gcm",key,iv);
        const raw=Buffer.concat([prefix,meta,bytes.subarray(offset,offset+262144)]);
        const frame=Buffer.concat([iv,aes.update(raw),aes.final(),aes.getAuthTag()]);
        const primarySend=()=>main.send(JSON.stringify({sealed:frame.toString("base64")}));
        if(channel?.readyState===WebSocket.OPEN){
          channel.send(frame);
          function repair(){
            const now=performance.now(),due=Math.min(start+18000,ack+3500);
            if(due>now)rescue=setTimeout(repair,Math.ceil(due-now));
            else {ack=now-2000;primarySend();}
          }
          rescue=setTimeout(repair,8000);
        } else primarySend();
      });
    }
    if(wide)epoch=(await call("remote/status",{},false)).epoch;
    for(const parallel of mode==="drop" || wide?[true]:[false,true]){
      for(let i=0;i<+runs;i++){
        const before=counts.reduce((a,b)=>a+b,0),n=requests,started=performance.now();
        const info=await call("remote/file/open",{threadId,path:sample},parallel);
        if(parallel){
          assert.equal(info.fileLanes,1);
          assert.ok(ticket);
          if(i===0)await Promise.all(Array.from({length:info.downloadWidth || 4},async()=>{
            const s=socket(true);
            await once(s,"message");
          }));
        }
        const sha=createHash("sha256"),queue=[];
        let next=0,done=0;
        while(done<bytes.length){
          while(queue.length<(wide?12:8) && next<bytes.length){
            queue.push(call("remote/file/chunk",{id:info.id,offset:next,threadId},parallel));
            next+=info.chunkBytes;
          }
          const b=await queue.shift();
          assert.equal(b.offset,done);assert.equal(b.id,info.id);
          assert.equal(digest(b.block),b.sha256);
          done+=b.block.length;sha.update(b.block);
        }
        assert.equal(sha.digest("hex"),hash);
        const ms=Math.round(performance.now()-started);
        console.log(JSON.stringify({mode,parallel,round:i,ms,KiBs:Math.round(bytes.length/1.024/ms),
          bytes:bytes.length,rateKiBs:+rate,wire:counts.reduce((a,b)=>a+b,0)-before,
          requests:requests-n,lanes:counts.slice(1).filter(n=>n>16384).length,dropped,verified:true}));
        if(parallel)assert.ok(counts.slice(1).filter(n=>n>16384).length>=3);
        if(mode==="drop")assert.equal(dropped,1);
        if(wide && bytes.length<=32*1048576){
          const uploadId=randomUUID(),upStart=performance.now(),prior=uploads;
          const upBytes=sent.reduce((a,b)=>a+b,0);
          const reservation=await call("remote/attachment/start",{threadId,name:"copy.txt",uploadId,bytes:bytes.length},true);
          assert.equal(reservation.uploadLanes,size==="8"||size==="26"?8:4);
          let offset=0;
          const pipe=[];
          while(offset<bytes.length||pipe.length){
            while(offset<bytes.length && pipe.length<8){
              const lane=peers[1+(offset/262144)%(peers.length-1)];
              pipe.push({promise:call("remote/attachment/chunk",{uploadId,offset},true,lane),end:offset+262144});
              offset+=262144;
            }
            const {promise,end}=pipe.shift();
            assert.equal((await promise).received,end);
          }
          const elapsed=Math.round(performance.now()-upStart);
          assert.equal((await call("remote/attachment/status",{uploadId})).received,bytes.length);
          assert.equal((await call("remote/attachment/cancel",{uploadId})).cancelled,true);
          if(mode==="uploss")assert.equal(dropped,1);
          console.log(JSON.stringify({mode,direction:"up",round:i,ms:elapsed,KiBs:Math.round(bytes.length/1.024/elapsed),
            bytes:bytes.length,rateKiBs:+rate,wire:sent.reduce((a,b)=>a+b,0)-upBytes,requests:uploads-prior,
            lanes:sent.slice(1).filter(n=>n>16384).length,dropped,verified:true}));
        }
      }
    }
  }
} finally {
  for(const p of peers)p.close();
  primary?.close();controller?.close();
  for(const s of tcp)s.destroy();
  proxy.close();child.kill();
  unlinkSync(join(cwd,sample));rmdirSync(cwd);
}
