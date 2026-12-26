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
