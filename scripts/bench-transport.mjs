// Run with a local relay executable. No pairing, user data or external network.
import {spawn} from "node:child_process";
import {randomBytes, randomUUID, createHash} from "node:crypto";
import {mkdtempSync, writeFileSync, unlinkSync, rmdirSync} from "node:fs";
import {join} from "node:path";
import {tmpdir} from "node:os";
import {setTimeout as wait} from "node:timers/promises";
import {createServer} from "node:net";
import assert from "node:assert/strict";
import {seal, unseal} from "../desktop/protocol.mjs";
import {createAttachmentUploads} from "../desktop/operations.mjs";
import {createFileDownloads} from "../desktop/workspace.mjs";

const socket = createServer();
await new Promise(resolve => socket.listen(0,"127.0.0.1",resolve));
const addr = "127.0.0.1:" + socket.address().port;
await new Promise(resolve => socket.close(resolve));
const key = randomBytes(32), tokens = {desktop: randomBytes(32).toString("hex"), phone: randomBytes(32).toString("hex")};
const relay = spawn(process.argv[2],[],{windowsHide:true,stdio:"ignore",env:{
  SystemRoot:process.env.SystemRoot, RELAY_LISTEN:addr,
  RELAY_DESKTOP_TOKEN: tokens.desktop, RELAY_PHONE_TOKEN:tokens.phone,
}});
const uploads = createAttachmentUploads(), downloads = createFileDownloads();
const cwd = mkdtempSync(join(tmpdir(),"transport-")), threadId=randomUUID();
const bytes=randomBytes(1024*1024);
const rpc=async()=>({thread:{cwd}});
writeFileSync(join(cwd,"sample.txt"),bytes);
const pending=new Map(), clients=[];
let wire=0, requests=0;
const rtt=Number(process.argv[3] || 120);
const count=Number(process.argv[4] || 10);
const digest = data=>createHash("sha256").update(data).digest("hex");
function connect(role, handler) {
  return new Promise((resolve,reject)=>{
    const ws=new WebSocket("ws://"+addr+"/v1/"+role);
    clients.push(ws);
    ws.onopen=()=>ws.send(JSON.stringify({token:tokens[role]}));
    ws.onerror=()=>reject(new Error("relay connection failed"));
    ws.onmessage=({data})=>{
      const frame=JSON.parse(data);
      if(frame.type==="ready") resolve(ws);
      if(frame.sealed) handler(unseal(key,frame.sealed));
    };
  });
}
try {
  for(let i=0;i<100;i++){
    if(await fetch("http://"+addr+"/healthz").then(r=>r.ok,()=>false))break;
    await wait(80);
  }
  const android = process.argv[5] === "android";
  let legacy = false;
  const desktop=await connect("desktop",async ({id,method,params,acceptCompression})=>{
    if (method==="remote/status") {
      legacy = params.legacy === true;
      desktop.send(seal(key,{id,type:"result",ok:true,result:{features:{compression:["gzip"]}}}));
      return;
    }
    if (android && method==="remote/attachment/chunk") {
      const part = Buffer.from(params.data,"base64");
      assert.ok(bytes.subarray(params.offset,params.offset+part.length).equals(part));
    }
    const result = method.startsWith("remote/file/") ? await downloads.request(method,params,rpc)
      : await uploads[method.split("/").at(-1)](params,rpc);
    if (legacy && method==="remote/file/open") delete result.chunkBytes;
    const msg=seal(key,{id,type:"result",ok:true,result},acceptCompression==="gzip");
    wire+=msg.length;
    setTimeout(()=>desktop.send(msg),rtt);
  });
  if (android) {
    // Ephemeral loopback-only test data; no desktop profile or deployed relay.
    console.log(JSON.stringify({port:addr.split(":")[1],testToken:tokens.phone,
      testKey:key.toString("base64url"),hash:digest(bytes),threadId}));
    await Promise.race([wait(15*60000,undefined,{ref:false}),new Promise(resolve=>desktop.onclose=resolve),
      new Promise(resolve=>process.stdin.once("data",resolve))]);
    process.stdin.pause();
  } else {
  const phone=await connect("phone",({id,result})=>{pending.get(id)?.(result);pending.delete(id);});
  function call(method,params,compress=false){
    const id=randomUUID();
    const msg=seal(key,{id,method,params},compress);
    requests++; wire+=msg.length;
    return new Promise((resolve,reject)=>{
      const alarm=setTimeout(()=>reject(new Error(method+" timeout")),30000);
      pending.set(id,result=>{clearTimeout(alarm);resolve(result);});
      phone.send(msg);
    });
  }
  async function run(direction, modern){
    requests=wire=0;
    const start=performance.now();
    const up=direction==="up";
    const info=await call(up?"remote/attachment/start":"remote/file/open",up?
      {threadId,name:"sample.txt",bytes:bytes.length}:{threadId,path:"sample.txt"});
    const size=up?(modern?128:64)*1024:info.chunkBytes;
    const results=[];
    let next=0;
    async function worker(){
      while(next<bytes.length){
        const offset=next; next+=size;
        const block=bytes.subarray(offset,offset+size);
        if(up){
          const reply=await call("remote/attachment/chunk",{uploadId:info.uploadId,offset,data:block.toString("base64")},!modern);
          assert.equal(reply.received,offset+block.length);
        }else{
          const part=await call("remote/file/chunk",{threadId,id:info.id,offset});
          assert.equal(part.offset,offset);
          const raw=Buffer.from(part.data,"base64");
          assert.equal(digest(raw),part.sha256);
          assert.ok(block.equals(raw));
        }
      }
    }
    if(up) await Promise.all(Array.from({length:modern?4:1},worker));
    else {
      const n=modern?4:1;
      // The mobile receiver waits for the first block to estimate throughput.
      for(let i=0;i<n;i++){
        const offset=next;next+=size;
        results.push(call("remote/file/chunk",{threadId,id:info.id,offset}).then(p=>{
          const raw=Buffer.from(p.data,"base64");
          assert.equal(p.offset,offset); assert.equal(digest(raw),p.sha256);
          assert.ok(raw.equals(bytes.subarray(offset,offset+size)));
        }));
      }
      await results[0];
      await Promise.all([...results,...Array.from({length:8},worker)]);
    }
    const ms=performance.now()-start;
    const record={direction,modern,ms:Math.round(ms),KiBs:Math.round(1024000/ms),requests,wire};
    if(up) await call("remote/attachment/cancel",{uploadId:info.uploadId});
    return record;
  }
  const rows=[];
  for(let i=0;i<count;i++) for(const modern of i%2?[true,false]:[false,true]) {
    for(const direction of ["up","down"]) rows.push(await run(direction,modern));
  }
  console.log(JSON.stringify({rtt,count,bytes:bytes.length,rows},null,2));
  }
} finally {
  for(const ws of clients) ws.close();
  uploads.close();downloads.clear();
  relay.kill();
  unlinkSync(join(cwd,"sample.txt"));rmdirSync(cwd);
}
