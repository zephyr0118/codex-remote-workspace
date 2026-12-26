import test from 'node:test';
import assert from 'node:assert/strict';
import { createAccountSwitch } from './account-switch.mjs';

const now = Date.parse('2026-12-26T11:10:00+08:00');
function fixture(t) {
  let clock = now;
  let data = { status: 'available', updatedAt: clock - 3600000,
    secondary: { usedPercent: 30, windowMinutes: 10080, resetAt: clock + 86400000 } };
  const calls = [];
  const bridge = createAccountSwitch({ namespace:'quota371', now:()=>clock,
    rpc:async method=>method==='account/read'?{account:null}:{sessions:[]},
    provider:{list:async()=>({accounts:[{sourceId:'codex_'+'a'.repeat(32),label:'last'}]}),
      quota:async (key,options)=>{calls.push(options.refresh);return data;}} });
  t.after(()=>bridge.close());
  return { calls, update(change) { clock+=5000; data={...data,...change}; },
    async list(opts) { return (await bridge.list(opts)).accounts[0].quota; } };
}
test('7-day window accepts a newer full balance even if its reset was corrected backwards', async t=>{
  const f=fixture(t);
  assert.equal((await f.list()).windows[0].usedPercent,30);
  f.update({updatedAt:now,secondary:{usedPercent:0,windowMinutes:10080,resetAt:now+72000000}});
  const refreshed=await f.list({refresh:true});
  assert.equal(refreshed.windows[0].usedPercent,0);
  assert.equal(refreshed.windows[0].sampledAtMs,now);
  f.update({updatedAt:now-1000,secondary:{usedPercent:30,windowMinutes:10080,resetAt:now+86400000}});
  assert.equal((await f.list({refresh:true})).windows[0].usedPercent,0);
});
test('explicit refresh returning the same old sample is not a fresh verification',async t=>{
  const f=fixture(t);
  await f.list();
  f.update({});
  const q=await f.list({refresh:true});
  assert.equal(q.issue,'unchanged');
  assert.equal(q.windows[0].historical,true);
  f.update({updatedAt:now,secondary:{usedPercent:0,windowMinutes:10080}});
  const fresh=await f.list({refresh:true});
  assert.equal(fresh.windows[0].usedPercent,0);
  assert.ok(!fresh.issue && !fresh.windows[0].historical);
});
test('cached old balance in a future window becomes historical and is rechecked on panel open',async t=>{
  const f=fixture(t);
  const q=await f.list();
  assert.equal(q.windows[0].historical,true);
  f.update({});
  await f.list();
  assert.deepEqual(f.calls,[false,true]);
});

test('targeting one row asks only that provider and does not change account', async t=>{
  const calls=[];
  const bridge=createAccountSwitch({ namespace:'two', now:()=>now,
    rpc:async method=>method==='account/read'?{account:null}:{sessions:[]},
    provider:{
      list:async()=>({accounts:['a','b'].map(c=>({label:c,sourceId:'codex_'+c.repeat(32)}))}),
      quota:async (key,{refresh})=>{
        calls.push([key.at(-1),refresh]);
        return {status:'available',updatedAt:now,secondary:{usedPercent:refresh?0:30,windowMinutes:10080}};
      }
    }
  });
  t.after(()=>bridge.close());
  const first=await bridge.list();
  const targetId=first.accounts[1].id;
  const fresh=await bridge.list({refresh:true,targetId});
  assert.deepEqual(calls,[['a',false],['b',false],['b',true]]);
  assert.deepEqual(fresh.accounts.map(a=>a.quota.windows[0].usedPercent),[30,0]);
  assert.equal(fresh.targetedQuota,true);
  assert.equal(fresh.currentId,first.currentId);
});
