const $ = id => document.getElementById(id);
const FB_KEY = "AIzaSyDreXScj7EGOVzlYWlSti45lKcm-vyR26E";
const FS = "https://firestore.googleapis.com/v1/projects/finalapp-ab415/databases/(default)/documents";
const DEFAULT_SITES = [
  { name: "YouTube Shorts", url: "https://www.youtube.com/shorts", on: true },
  { name: "Instagram", url: "https://www.instagram.com", on: true },
  { name: "TikTok", url: "https://www.tiktok.com", on: true },
  { name: "Reddit", url: "https://www.reddit.com", on: true }
];
function lsGet(k, def) { try { const v = localStorage.getItem(k); return v ? JSON.parse(v) : def; } catch { return def; } }
function lsSet(k, v) { localStorage.setItem(k, JSON.stringify(v)); }
function today() { return new Date().toLocaleDateString("sv-SE"); }
function sites() { return lsGet("sites", DEFAULT_SITES); }

async function auth(email, password) {
  for (const ep of ["signInWithPassword", "signUp"]) {
    const r = await fetch(`https://identitytoolkit.googleapis.com/v1/accounts:${ep}?key=${FB_KEY}`, {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ email, password, returnSecureToken: true })
    });
    const j = await r.json();
    if (r.ok) return j;
    if (ep === "signUp") throw new Error(j.error?.message || "Sign in failed");
  }
}
async function syncAccount() {
  const acc = lsGet("account", null);
  if (!acc) return null;
  const day = lsGet("day_" + today(), { total: 0 });
  const pcMin = Math.floor((day.total || 0) / 60);
  const headers = { "Content-Type": "application/json", Authorization: "Bearer " + acc.idToken };
  const patch = await fetch(`${FS}/users/${acc.localId}?updateMask.fieldPaths=pc_days&updateMask.fieldPaths=email`, {
    method: "PATCH", headers,
    body: JSON.stringify({ fields: {
      email: { stringValue: acc.email },
      pc_days: { mapValue: { fields: { [today()]: { integerValue: String(pcMin) } } } }
    }})
  });
  if (!patch.ok) throw new Error("Sync failed (" + patch.status + "). Sign in again.");
  const doc = await (await fetch(`${FS}/users/${acc.localId}`, { headers })).json();
  const phoneMin = Number(doc.fields?.phone_days?.mapValue?.fields?.[today()]?.integerValue || 0);
  lsSet("phone_today_min", phoneMin);
  lsSet("combined_today_min", phoneMin + pcMin);
  return { phoneMin, pcMin, combined: phoneMin + pcMin };
}

function renderSites() {
  const wrap = $("sites-open"); wrap.innerHTML = "";
  for (const s of sites().filter(x => x.on)) {
    const b = document.createElement("button"); b.textContent = s.name;
    b.onclick = () => { try { require("electron").ipcRenderer.send("open-site-url", s.name, s.url); } catch {} };
    wrap.appendChild(b);
  }
  const checks = $("sitechecks"); checks.innerHTML = "";
  sites().forEach((s, i) => {
    const row = document.createElement("div"); row.className = "row";
    row.innerHTML = "<span>" + s.name + "</span>";
    const c = document.createElement("input"); c.type = "checkbox"; c.checked = s.on;
    c.style.width = "22px"; c.style.height = "22px";
    c.onchange = () => { const all = sites(); all[i].on = c.checked; lsSet("sites", all); renderSites(); };
    row.appendChild(c); checks.appendChild(row);
  });
}
function render() {
  const day = lsGet("day_" + today(), { total: 0 });
  const pc = Math.floor((day.total || 0) / 60);
  const phone = lsGet("phone_today_min", 0);
  const combined = Math.max(pc, lsGet("combined_today_min", 0));
  const limit = lsGet("limitMin", 15);
  $("combined").textContent = combined + " min";
  $("phone").textContent = phone + " min";
  $("pc").textContent = pc + " min";
  $("limitTxt").textContent = limit + " min";
  $("barfill").style.width = Math.min(100, combined / limit * 100) + "%";
  const names = Object.keys(day).filter(k => k !== "total").sort((a, b) => day[b] - day[a]);
  $("sites").innerHTML = names.length ? "" : "<div class='row'><span>No social media yet today</span><b>0 min</b></div>";
  for (const n of names) {
    const r = document.createElement("div"); r.className = "row";
    r.innerHTML = "<span>" + n + "</span><b>" + Math.floor(day[n] / 60) + " min</b>";
    $("sites").appendChild(r);
  }
  $("limit").value = String(limit);
  const acc = lsGet("account", null);
  if (acc) { $("email").value = acc.email; }
}
$("signin").onclick = async () => {
  $("status").textContent = "Signing in...";
  try {
    const j = await auth($("email").value.trim(), $("password").value);
    lsSet("account", { email: $("email").value.trim(), localId: j.localId, idToken: j.idToken, refreshToken: j.refreshToken });
    const r = await syncAccount();
    $("status").textContent = "Signed in. Phone " + r.phoneMin + " min + PC " + r.pcMin + " min = " + r.combined + " min today.";
  } catch (e) { $("status").textContent = e.message; }
  render();
};
$("limit").onchange = () => { lsSet("limitMin", Number($("limit").value)); render(); };
$("addsite").onclick = () => {
  let v = $("newsite").value.trim().toLowerCase().replace(/^https?:\/\//, "").replace(/\/.*$/, "");
  if (!v.includes(".")) { $("status").textContent = "Write a site like example.com"; return; }
  const all = sites(); all.push({ name: v, url: "https://" + v, on: true });
  lsSet("sites", all); $("newsite").value = ""; renderSites();
};
$("backup").onclick = () => {
  const data = {};
  for (let i = 0; i < localStorage.length; i++) { const k = localStorage.key(i); data[k] = localStorage.getItem(k); }
  const a = document.createElement("a");
  a.href = URL.createObjectURL(new Blob([JSON.stringify({ app: "FinalApp PC", date: today(), data }, null, 2)], { type: "application/json" }));
  a.download = "finalapp-pc-backup-" + today() + ".json"; a.click();
};
$("restoreBtn").onclick = () => $("restore").click();
$("restore").onchange = async () => {
  const f = $("restore").files[0]; if (!f) return;
  const j = JSON.parse(await f.text());
  for (const k in j.data) localStorage.setItem(k, j.data[k]);
  $("status").textContent = "Backup restored."; renderSites(); render();
};
try { require("electron").ipcRenderer.on("tick", () => render()); } catch {}
renderSites(); render();
syncAccount().then(r => { if (r) { $("status").textContent = "Synced. Phone " + r.phoneMin + " min + PC " + r.pcMin + " min."; render(); } }).catch(() => {});
setInterval(() => { syncAccount().then(() => render()).catch(() => {}); }, 60000);
