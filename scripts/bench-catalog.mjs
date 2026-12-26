// Synthetic app-server and desktop metadata only. Run from either source root.
import {randomUUID} from "node:crypto";
import {mkdtempSync,rmdirSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {pathToFileURL} from "node:url";
import assert from "node:assert/strict";
const {createController}=await import(pathToFileURL(join(process.cwd(),"desktop","controller.mjs")));
const folder=mkdtempSync(join(tmpdir(),"catalog-"));
const threads=Array.from({length:5000},(_,i)=>({
  id:"00000000-0000-4000-8000-"+String(i).padStart(12,"0"),name:"项目测试".repeat(9)+i
}));
const pending=new Map();
let calls=0;
const controller=createController({
  sidebarHome:folder,
  readMetadata:async()=>({preferences:{complete:true,global:{},owner:{},expanded:{}},
    placement:{complete:true,threads:[]}}),
  send({id,method,params}){
    calls++;
    const start=Number(params.cursor??0);
    const data=method==="thread/list"?threads.slice(start,start+150):[];
    const nextCursor=data.length===150?String(start+150):null;
    queueMicrotask(()=>controller.desktopOutput({id,result:{data,nextCursor}}));
  },
  deliver(message){pending.get(message.id)?.(message);pending.delete(message.id);}
});
const read=params=>new Promise(resolve=>{
  const id=randomUUID();
  pending.set(id,resolve);
  controller.receive({id,method:"remote/sidebar/get",params});
});
const rows=[];
try {
  for(let i=0;i<20;i++){
    controller.desktopOutput({method:"project/changed",params:{}});
    calls=0;
    const start=performance.now();
    const {result:first}=await read({paged:true});
    const head=performance.now()-start;
    const parts=[Buffer.from(first.data,"base64")];
    for(let offset=parts[0].length;offset<first.bytes;){
      const {result}=await read({paged:true,pageRevision:first.revision,offset});
      assert.equal(result.offset,offset);
      const part=Buffer.from(result.data,"base64");
      assert.ok(part.length);
      parts.push(part);offset+=part.length;
    }
    const full=performance.now()-start;
    assert.equal(JSON.parse(Buffer.concat(parts)).roots[0].children.length,threads.length);
    const cached=performance.now();
    const after=calls;
    const repeated=await read({paged:true,revision:first.revision});
    assert.equal(repeated.result.unchanged,true);
    rows.push({head,full,repeat:performance.now()-cached,bytes:first.bytes,pages:parts.length,
      calls:after,repeatCalls:calls-after,rss:process.memoryUsage().rss});
  }
  console.log(JSON.stringify(rows));
} finally {controller.close();rmdirSync(folder);}
