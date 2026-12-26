import test from 'node:test';
import assert from 'node:assert/strict';
import { createAccountSwitch } from './account-switch.mjs';

const reset = Date.parse('2026-12-26T10:00:00+08:00');
for (const [machine, used] of [['A', 0], ['B', 7]]) {
  test(machine + ': refresh, crossed reset, old cycle and late response', async t => {
    let clock = reset - 60000;
    let late = false;
    const calls = [];
    const bridge = createAccountSwitch({
      namespace: machine, now: () => clock,
      rpc: async method => method === 'account/read' ? { account: null } : { sessions: [] },
      provider: {
        list: async () => ({ accounts: ['a','b'].map(k => ({
          label: 'Same', email: 'same@example.test', sourceId: 'codex_'+k.repeat(32), workspace:k,
        })) }),
        async quota(id, { refresh } = {}) {
          calls.push([id.at(-1), refresh]);
          if (id.endsWith('b')) throw Object.assign(new Error(), {code:'TIMEOUT'});
          const fresh = refresh && clock >= reset + 120000 && !late;
          return { status:'available', updatedAt: fresh ? clock : reset-60000,
            primary:{usedPercent:fresh?used:98,windowMinutes:300,resetAt:fresh?reset+18000000:reset/1000},
            secondary:{usedPercent:39,windowMinutes:10080,resetAt:reset/1000+86400} };
        }
      }
    });
    t.after(()=>bridge.close());
    const trace=[];
    for (const minute of [-1,0,1,2,3]) {
      clock=reset+minute*60000;
      late=minute===3;
      const lists=await Promise.all(Array.from({length:3},()=>bridge.list({refresh:true})));
      const q=lists[0].accounts[0].quota;
      trace.push([minute,calls.length,q.windows.map(w=>[w.usedPercent,w.resetsAt,w.expired]),q.sampledAtMs]);
    }
    console.log(machine,JSON.stringify(trace));
    assert.equal(trace[2][2][0][2],true);
    assert.equal(trace[3][2][0][0],used);
    assert.equal(trace[4][2][0][0],used);
    assert.equal(trace[4][2][0][1],reset/1000+18000);
    assert.equal(trace[4][2][1][0],39);
    assert.equal(calls.length,10);
    assert.ok(calls.every(([,force])=>force));
  });
}

test("slow refresh returns promptly, peer generation discards the delayed response",async t=>{
  let release, count=0;
  const stalled=new Promise(resolve=>{release=resolve;});
  const account={label:"same",sourceId:"codex_"+"a".repeat(32)};
  const server=createAccountSwitch({namespace:"late",now:()=>reset,
    rpc:async method=>method==="account/read"?{account:null}:{sessions:[]},
    provider:{list:async()=>({accounts:[account]}),quota:async()=>{
      const first=++count===1;
      if(first) await stalled;
      return {status:"available",primary:{usedPercent:first?98:7,resetAt:(reset+3600000)/1000}};
    }}});
  const timer=setTimeout(()=>release(),4000);
  t.after(()=>{clearTimeout(timer);server.close();});
  assert.equal((await server.list({refresh:true})).accounts[0].quota.syncing,true);
  await server.observe();
  assert.equal((await server.list({refresh:true})).accounts[0].quota.windows[0].usedPercent,7);
  release();
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal((await server.list({poll:true})).accounts[0].quota.windows[0].usedPercent,7);
  assert.equal(count,2);
});
