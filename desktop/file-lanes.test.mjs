import {randomBytes,randomUUID} from "node:crypto";
import {mkdtemp, rmdir} from "node:fs/promises";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {createAttachmentUploads} from "./operations.mjs";
import {openUpload, seal} from "./protocol.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import {once} from "node:events";
import {loopbackProxy, relaySocket} from "./protocol.mjs";

const local = {HTTPS_PROXY:"http://127.0.0.1:10809"};
test("only public WSS may inherit a credential-free literal local proxy",()=>{
  assert.equal(loopbackProxy("wss://relay.example",local),local.HTTPS_PROXY+"/");
  for (const target of ["ws://127.0.0.1", "wss://192.168.1.1", "wss://100.64.0.1", "wss://host.local",
    "wss://localhost", "wss://[::1]", "wss://127.0.0.2"]) assert.equal(loopbackProxy(target,local),null);
  for(const proxy of ["http://proxy.example:80","http://127.0.0.1:80/a","http://u:p@127.0.0.1:3128",
    "http://127.0.0.1:88888","socks5://localhost:3128"]) {
    assert.equal(loopbackProxy("wss://relay.example",{HTTPS_PROXY:proxy}),null);
  }
  assert.equal(loopbackProxy("wss://relay.example",{...local,CODEX_REMOTE_DIRECT:"1"}),null);
});

test("WSS uses CONNECT only for eligible destinations and restores Node routing", {
  skip: typeof http.setGlobalProxyFromEnv !== "function", timeout:10000,
},async t=>{
  const server=http.createServer();
  const seen=[];
  server.on("connect",(req,s)=>{
    seen.push(req.url);
    s.end("HTTP/1.1 502 Bad Gateway\r\n\r\n");
  });
  server.listen(0,"127.0.0.1");
  await once(server,"listening");
  const keys=["HTTPS_PROXY","https_proxy","NO_PROXY","no_proxy","NODE_USE_ENV_PROXY","CODEX_REMOTE_DIRECT"];
  const before=keys.map(k=>process.env[k]);
  t.after(()=>{
    keys.forEach((k,i)=>{if(before[i]===undefined)delete process.env[k];else process.env[k]=before[i];});
    server.close();
  });
  for(const k of keys)delete process.env[k];
  process.env.HTTPS_PROXY="http://127.0.0.1:"+server.address().port;
  process.env.NO_PROXY="skipped.invalid";
  await Promise.all([relaySocket("wss://download.invalid/"),relaySocket("wss://skipped.invalid/"),
      relaySocket("wss://fallback.invalid/",false),new WebSocket("wss://after.invalid/")].map(ws=>new Promise(resolve=>{ws.onerror=resolve;})));
  assert.deepEqual(seen,["download.invalid:443"]);
});

test("binary upload receivers never interpret commands or approvals",()=>{
  const key=randomBytes(32);
  for(const method of ["turn/start","remote/pending/respond","remote/attachment/chunk"]){
    const raw=Buffer.from(JSON.parse(seal(key,{method,params:{},id:randomUUID()})).sealed,"base64");
    assert.throws(()=>openUpload(key,raw),/Only compact/);
    raw[18]^=1;
    assert.throws(()=>openUpload(key,raw));
  }
});

test("duplex uploads only acknowledge the contiguous on-disk prefix and close gaps on cancel",async t=>{
  const cwd=await mkdtemp(join(tmpdir(),"file-lane-test-"));
  const uploads=createAttachmentUploads();
  t.after(async()=>{uploads.close();await rmdir(cwd);});
  const spec={name:"synthetic.zip",bytes:8*262144,threadId:randomUUID(),uploadId:randomUUID()};
  const rpc=async()=>({thread:{cwd}});
  const {uploadId,uploadLanes}=await uploads.start(spec,rpc,true);
  assert.equal(uploadLanes,4);
  const blocks=Array.from({length:8},()=>randomBytes(262144));
  const send=i=>uploads.chunk({uploadId,offset:i*262144,data:blocks[i]});
  const waiting=[7,5,1,3,6,2,4].map(async i=>{
    const response=await send(i);
    assert.equal(response.received,(i+1)*262144);
  });
  assert.equal(uploads.status({uploadId}).received,0);
  assert.equal((await send(0)).received,262144);
  await Promise.all(waiting);
  assert.equal(uploads.status({uploadId}).received,spec.bytes);
  assert.equal((await send(2)).received,3*262144);
  blocks[2][9]^=1;
  await assert.rejects(send(2),/不同/);
  await uploads.cancel({uploadId});
  await uploads.start(spec,rpc,true);
  const gap=assert.rejects(send(3),/结束/);
  await uploads.cancel({uploadId});
  await gap;
});
