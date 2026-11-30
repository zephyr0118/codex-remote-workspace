"use strict";

const el = id => document.getElementById(id);
const status = text => { el("status").textContent = text; };

async function request(path, method = "GET") {
  const response = await fetch("/v1/setup/" + path, { method, headers: {"X-Codex-Setup": "1"}, cache: "no-store" });
  if (!response.ok) throw new Error(response.status === 409 ? "已达到设备或接入码上限，请撤销不用的设备或等待接入码过期。" : "操作失败，请刷新页面后重试。");
  if (response.status !== 204) return response.json();
}

async function update() {
  const {devices, capacity, fixedDevices} = await request("devices");
  el("capacity").textContent = "已自助添加 " + devices.length + " / " + capacity + " 台。原有 " + fixedDevices + " 台继续用原配对。";
  const entries = devices.map(({id,name,online}) => {
    const row = document.createElement("li");
    const label = document.createElement("span");
    label.textContent = name + (online ? " · 在线" : " · 离线");
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = "撤销";
    button.addEventListener("click", () => action(button, async () => {
      if (!window.confirm("撤销「" + name + "」的远程连接？")) return;
      await request("devices/" + encodeURIComponent(id), "DELETE");
      await update();
      status("已撤销「" + name + "」。");
    }));
    row.append(label, button);
    return row;
  });
  el("devices").replaceChildren(...entries);
}

async function action(button, run) {
  button.disabled = true;
  try { await run(); }
  catch (error) { status(error.message); }
  finally { button.disabled = false; }
}

el("generate").addEventListener("click", () => action(el("generate"), async () => {
  const {code} = await request("invite", "POST");
  el("code").value = code;
  el("invitation").hidden = false;
  el("code").select();
  status("接入码已生成，请在新电脑输入。");
}));

el("copy").addEventListener("click", async () => {
  el("code").select();
  try {
    await navigator.clipboard.writeText(el("code").value);
    status("已复制。");
  } catch {
    status("已选中接入码，可以用系统快捷键复制。");
  }
});

update().catch(error => status(error.message));
