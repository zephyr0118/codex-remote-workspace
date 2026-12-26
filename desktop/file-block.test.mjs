import test from "node:test";
import assert from "node:assert/strict";
import { createDecipheriv, createHash, randomBytes, randomUUID } from "node:crypto";
import { seal, unseal, plainLimit } from "./protocol.mjs";

test("raw-v1 file replies use the authenticated envelope and remove one Base64 layer",()=>{
  const key=randomBytes(32);
  for(const count of [1, 288*1024-1, 288*1024]){
    const bytes=randomBytes(count);
    const sha256=createHash("sha256").update(bytes).digest("hex");
    const reply={id:randomUUID(),type:"result",ok:true,result:{
      id:randomUUID(),offset:2**32+89,sha256,data:bytes.toString("base64")}};
    const legacy=seal(key,reply);
    assert.deepEqual(unseal(key,JSON.parse(legacy).sealed),reply);
    const wire=seal(key,reply,false,true);
    if(count>1024) assert.ok(wire.length<legacy.length*0.76);
    const envelope=Buffer.from(JSON.parse(wire).sealed,"base64");
    const decoder=createDecipheriv("aes-256-gcm",key,envelope.subarray(0,12));
    decoder.setAuthTag(envelope.subarray(-16));
    const plain=Buffer.concat([decoder.update(envelope.subarray(12,-16)),decoder.final()]);
    assert.ok(plain.length<plainLimit);
    assert.deepEqual([...plain.subarray(0,3)],[0,70,49]);
    const start=plain.readUInt16BE(3)+5;
    assert.deepEqual(JSON.parse(plain.subarray(5,start).toString()),{
      request:reply.id,id:reply.result.id,offset:reply.result.offset,sha256});
    assert.ok(bytes.equals(plain.subarray(start)));
    assert.throws(()=>seal(key,{...reply,type:"event"},false,true));
  }
});
