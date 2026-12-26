// Only run against the isolated QA AVD. No install, real profile or external endpoint.
import {spawn, execFileSync} from "node:child_process";
import {createInterface} from "node:readline";
import {once} from "node:events";
import assert from "node:assert/strict";
import {fileURLToPath} from "node:url";

const device = ["-s","emulator-5592"];
const adb = (...args) => execFileSync("adb",[...device,...args],{encoding:"utf8",windowsHide:true}).trim();
assert.equal(adb("emu","avd","name").split(/\s/)[0],"Lab370QA");
assert.equal(adb("shell","getprop","sys.boot_completed"),"1");
assert.match(adb("shell","wm","size"),/1440x3168/);
assert.match(adb("shell","wm","density"),/640/);
const version = adb("shell","dumpsys","package","local.codex.remote.debug").match(/versionName=(\S+)/)?.[1];
assert.ok(version);
const [relay, latency="120",samples="5", sizeMiB="1",wireKiB="0",mode="auto"] = process.argv.slice(2);
const lanes = ["android","android-drop","android-shared","android-uploss"].includes(mode);
assert.ok(lanes ? ["3","8","26","48"].includes(sizeMiB) && latency==="0" :
  ["1","8","26","48"].includes(sizeMiB) && ["auto","legacy"].includes(mode));
assert.match(wireKiB,/^\d{1,6}$/);
const size=Number(sizeMiB)*1048576;
assert.match(samples,/^[1-9][0-9]?$/);
const fixture = spawn(process.execPath,lanes ?
  [fileURLToPath(new URL("./bench-file-lanes.mjs",import.meta.url)),relay,wireKiB,sizeMiB,samples,mode] :
  [fileURLToPath(new URL("./bench-transport.mjs",import.meta.url)),
  relay, latency,samples,"android",sizeMiB,wireKiB,mode],{env:{...process.env,CODEX_LAB_PIPE:"1"},windowsHide:true,stdio:["pipe","pipe","inherit"]});
try {
  const stream = createInterface({input:fixture.stdout});
  const [line] = await once(stream,"line",{signal:AbortSignal.timeout(20000)});
  const {port,...test} = JSON.parse(line);
  const opts = Object.entries({labPort:port,...test,samples}).flatMap(([key,value])=>["-e",key,value]);
  const task=spawn("adb",[...device,"shell","am","instrument","-w","-e","class",
    "local.codex.remote.TransportLoopbackTest",...opts,
    "local.codex.remote.debug.test/androidx.test.runner.AndroidJUnitRunner"],{windowsHide:true});
  let log="";
  task.stdout.on("data",b=>{log+=b;});
  task.stderr.pipe(process.stderr);
  await once(task,"exit");
  if(!log.includes("OK (1 test)")) throw Error(log.slice(-2000));
  const rows=[...log.matchAll(/LAB370 (\d+) (up|down) (\d+)/g)].map(([,round,direction,ms])=>
    ({round:+round,direction,ms:+ms,KiBs:Math.round(size*1000/1024/ms)}));
  assert.equal(rows.length,Number(samples)*(sizeMiB==="8" || (!lanes && sizeMiB==="1")?2:1));
  console.log(JSON.stringify({version,latency:+latency,bytes:size,wireKiB:+wireKiB,mode,rows},null,2));
} finally {
  fixture.stdin.end("done\n");
}
