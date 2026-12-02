const state = { bots: [], selectedId: null, configDirty: false, poll: null };

const $ = (id) => document.getElementById(id);
const botList = $("botList");
const detail = $("detail");
const empty = $("empty");

function esc(s) { return String(s ?? ""); }
function fmtTime(ts) {
  if (!ts) return "-";
  const d = new Date(ts * 1000);
  return d.toLocaleString();
}
function fmtUptime(sec) {
  sec = Math.max(0, Math.floor(sec || 0));
  const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = sec % 60;
  return [h, m, s].map(v => String(v).padStart(2, "0")).join(":");
}
async function api(path, opts = {}) {
  const res = await fetch(path, { headers: { "Content-Type": "application/json" }, ...opts });
  const text = await res.text();
  let data;
  try { data = text ? JSON.parse(text) : {}; } catch { data = { raw: text }; }
  if (!res.ok) throw new Error(data.error || res.statusText || "request failed");
  return data;
}

function selectedBot() { return state.bots.find(b => b.id === state.selectedId) || null; }

function renderBotList() {
  botList.innerHTML = "";
  for (const bot of state.bots) {
    const el = document.createElement("div");
    el.className = "bot" + (bot.id === state.selectedId ? " active" : "");
    const st = bot.status || {};
    const status = document.createElement("div");
    status.className = "status " + (st.running ? "" : "stopped");
    status.innerHTML = `<span class="dot"></span>${st.running ? "RUNNING" : "STOPPED"}`;
    el.innerHTML = `<div class="name"></div><div class="meta"></div><div class="meta meta2"></div>`;
    el.querySelector(".name").textContent = bot.name;
    el.querySelector(".meta").textContent = bot.package || bot.id;
    el.querySelector(".meta2").replaceChildren(status);
    el.onclick = () => { if (state.configDirty && !confirm("Config chưa lưu, chuyển bot?")) return; state.selectedId = bot.id; state.configDirty = false; renderAll(); loadLogs(); loadFiles(); };
    botList.appendChild(el);
  }
}

function renderConfig(bot) {
  const form = $("configForm");
  const checks = $("configChecks");
  form.innerHTML = ""; checks.innerHTML = "";
  const schema = bot.config_schema || [];
  const cfg = bot.config || {};
  for (const field of schema) {
    const value = cfg[field.key];
    if (field.type === "bool") {
      const label = document.createElement("label");
      const input = document.createElement("input");
      input.type = "checkbox"; input.checked = !!value; input.dataset.key = field.key; input.dataset.type = "bool";
      input.onchange = () => state.configDirty = true;
      label.append(input, document.createTextNode(" " + field.label));
      checks.appendChild(label);
    } else {
      const wrap = document.createElement("div");
      wrap.className = "field";
      const label = document.createElement("label");
      label.textContent = field.label;
      const input = document.createElement("input");
      input.type = field.type === "str" ? "text" : "number";
      if (field.type !== "str") { input.step = field.type === "float" ? "any" : "1"; if (field.min !== undefined) input.min = field.min; if (field.max !== undefined) input.max = field.max; }
      input.value = value ?? "";
      input.dataset.key = field.key; input.dataset.type = field.type;
      input.oninput = () => state.configDirty = true;
      label.appendChild(input);
      wrap.appendChild(label);
      form.appendChild(wrap);
    }
  }
}

function collectConfig(bot) {
  const schema = bot.config_schema || [];
  const cfg = { ...(bot.config || {}) };
  for (const field of schema) {
    const el = document.querySelector(`[data-key="${CSS.escape(field.key)}"]`);
    if (!el) continue;
    if (field.type === "bool") cfg[field.key] = !!el.checked;
    else if (field.type === "int") cfg[field.key] = parseInt(el.value, 10);
    else if (field.type === "float") cfg[field.key] = parseFloat(el.value);
    else cfg[field.key] = el.value;
  }
  return cfg;
}

function renderDetail() {
  const bot = selectedBot();
  if (!bot) { detail.classList.add("hidden"); empty.classList.remove("hidden"); return; }
  empty.classList.add("hidden"); detail.classList.remove("hidden");
  $("botName").textContent = bot.name;
  const st = bot.status || {};
  const status = st.running ? `<span class="status"><span class="dot"></span>RUNNING</span>` : `<span class="status stopped"><span class="dot"></span>STOPPED</span>`;
  $("botMeta").innerHTML = `${status} &nbsp; PID ${st.pid || "-"} · Uptime ${fmtUptime(st.uptime)} · Last action: ${esc(bot.last_action || "-")}`;
  $("botDesc").textContent = bot.description || "";
  $("logPath").textContent = bot.paths?.log || "";
  $("dumpsPath").textContent = bot.paths?.dumps || "";
  $("logcatPath").textContent = bot.paths?.logcat || "";
  $("startBtn").disabled = !!st.running;
  $("stopBtn").disabled = !st.running;
  $("restartBtn").disabled = false;
  if (!detail.dataset.renderedConfigFor || detail.dataset.renderedConfigFor !== bot.id || !state.configDirty) {
    // render config only when needed to avoid wiping edits
  }
}

function ensureConfigRendered() {
  const bot = selectedBot();
  if (!bot) return;
  if (detail.dataset.renderedConfigFor !== bot.id) {
    renderConfig(bot);
    detail.dataset.renderedConfigFor = bot.id;
    state.configDirty = false;
  }
}

function renderAll() {
  renderBotList();
  ensureConfigRendered();
  renderDetail();
}

async function loadBots() {
  const data = await api("/api/bots");
  state.bots = data.bots || [];
  if (!state.selectedId && state.bots.length) state.selectedId = state.bots[0].id;
  if (state.selectedId && !state.bots.some(b => b.id === state.selectedId)) state.selectedId = state.bots[0]?.id || null;
  // if config dirty, keep local config values by not re-rendering schema; but update status/paths
  if (state.configDirty) {
    const bot = selectedBot();
    if (bot) {
      const fresh = state.bots.find(b => b.id === bot.id);
      if (fresh) { fresh.config = bot.config; } // preserve displayed config
    }
  }
  renderAll();
}

async function saveConfig() {
  const bot = selectedBot(); if (!bot) return;
  const cfg = collectConfig(bot);
  $("saveMsg").textContent = "Đang lưu...";
  try {
    const data = await api(`/api/bots/${bot.id}/config`, { method: "PUT", body: JSON.stringify({ config: cfg }) });
    bot.config = data.config;
    state.configDirty = false;
    $("saveMsg").textContent = "Đã lưu";
    setTimeout(() => { if ($("saveMsg").textContent === "Đã lưu") $("saveMsg").textContent = ""; }, 1500);
    await loadBots();
  } catch (e) { $("saveMsg").textContent = "Lỗi: " + e.message; }
}

async function doAction(action) {
  const bot = selectedBot(); if (!bot) return;
  const cfg = collectConfig(bot);
  $("saveMsg").textContent = action + "...";
  try {
    const data = await api(`/api/bots/${bot.id}/${action}`, { method: "POST", body: JSON.stringify({ config: cfg }) });
    if (data.bot) {
      const idx = state.bots.findIndex(b => b.id === bot.id);
      if (idx >= 0) state.bots[idx] = data.bot;
      state.configDirty = false;
      detail.dataset.renderedConfigFor = ""; // re-render config from server
    }
    $("saveMsg").textContent = "OK";
    setTimeout(() => { if ($("saveMsg").textContent === "OK") $("saveMsg").textContent = ""; }, 1200);
    renderAll(); loadLogs(); loadFiles();
  } catch (e) { $("saveMsg").textContent = "Lỗi: " + e.message; }
}

async function loadLogs() {
  const bot = selectedBot(); if (!bot) return;
  try {
    const data = await api(`/api/bots/${bot.id}/logs?tail=200`);
    $("logBox").textContent = (data.lines || []).join("\n");
    $("logBox").scrollTop = $("logBox").scrollHeight;
  } catch (e) { $("logBox").textContent = "Lỗi tải log: " + e.message; }
}

function renderFiles(containerId, kind, files) {
  const el = $(containerId);
  el.innerHTML = "";
  if (!files || !files.length) { el.innerHTML = '<div class="muted">Không có file.</div>'; return; }
  for (const f of files) {
    const row = document.createElement("div"); row.className = "file";
    const left = document.createElement("div"); left.className = "file-name";
    const btn = document.createElement("button"); btn.textContent = f.name;
    btn.onclick = () => viewFile(kind, f.name);
    left.appendChild(btn);
    const right = document.createElement("div"); right.className = "file-meta";
    const kb = Math.max(1, Math.round((f.size || 0) / 1024));
    right.textContent = `${kb} KB · ${fmtTime(f.mtime)}`;
    row.append(left, right);
    el.appendChild(row);
  }
}

async function loadFiles() {
  const bot = selectedBot(); if (!bot) return;
  try {
    const dumps = await api(`/api/bots/${bot.id}/files?kind=dumps`);
    renderFiles("dumpsList", "dumps", dumps.files || []);
  } catch (e) { $("dumpsList").innerHTML = `<div class="muted">Lỗi: ${esc(e.message)}</div>`; }
  try {
    const logcat = await api(`/api/bots/${bot.id}/files?kind=logcat`);
    renderFiles("logcatList", "logcat", logcat.files || []);
  } catch (e) { $("logcatList").innerHTML = `<div class="muted">Lỗi: ${esc(e.message)}</div>`; }
}

async function viewFile(kind, name) {
  const bot = selectedBot(); if (!bot) return;
  $("fileDialogTitle").textContent = `${kind}/${name}`;
  $("fileDialogBody").textContent = "Đang tải...";
  $("fileDialog").showModal();
  try {
    const res = await fetch(`/api/bots/${bot.id}/file?kind=${encodeURIComponent(kind)}&name=${encodeURIComponent(name)}`);
    const text = await res.text();
    $("fileDialogBody").textContent = text;
  } catch (e) { $("fileDialogBody").textContent = "Lỗi: " + e.message; }
}

$("saveBtn").onclick = saveConfig;
$("startBtn").onclick = () => doAction("start");
$("stopBtn").onclick = () => doAction("stop");
$("restartBtn").onclick = () => doAction("restart");
$("refreshBtn").onclick = () => { loadBots(); loadLogs(); loadFiles(); };
$("closeDialog").onclick = () => $("fileDialog").close();
$("fileDialog").addEventListener("click", (e) => { if (e.target === $("fileDialog")) $("fileDialog").close(); });

function tickClock() { $("clock").textContent = new Date().toLocaleTimeString(); }
tickClock(); setInterval(tickClock, 1000);

async function boot() {
  await loadBots();
  await loadLogs();
  await loadFiles();
  setInterval(async () => { try { await loadBots(); } catch {} }, 3000);
  setInterval(async () => { try { await loadLogs(); } catch {} }, 2000);
  setInterval(async () => { try { await loadFiles(); } catch {} }, 10000);
}
boot().catch(e => { console.error(e); $("empty").textContent = "Lỗi khởi động dashboard: " + e.message; });
