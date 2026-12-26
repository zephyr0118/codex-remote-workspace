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
const [relay, latency="120",samples="5"] = process.argv.slice(2);
assert.match(samples,/^[1-9][0-9]?$/);
const fixture = spawn(process.execPath,[fileURLToPath(new URL("./bench-transport.mjs",import.meta.url)),
  relay, latency,samples,"android"],{windowsHide:true,stdio:["pipe","pipe","inherit"]});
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
    ({round:+round,direction,ms:+ms,KiBs:Math.round(1024000/ms)}));
  assert.equal(rows.length,Number(samples)*2);
  console.log(JSON.stringify({version,latency:+latency,bytes:1048576,rows},null,2));
} finally {
  fixture.stdin.end("done\n");
}
