const $ = id => document.getElementById(id);
async function render() {
  const today = new Date().toLocaleDateString("sv-SE");
  const d = await chrome.storage.local.get(["day_" + today, "limitMin", "league_code", "phone_today_min", "combined_today_min"]);
  const day = d["day_" + today] || {};
  const pc = Math.floor((day.total || 0) / 60);
  const combined = Math.max(pc, d.combined_today_min || 0);
  const limit = d.limitMin || 15;
  $("combined").textContent = combined + " min";
  $("phone").textContent = (d.phone_today_min || 0) + " min";
  $("pc").textContent = pc + " min";
  $("limitTxt").textContent = limit + " min";
  $("barfill").style.width = Math.min(100, combined / limit * 100) + "%";
  const sites = Object.keys(day).filter(k => k !== "total").sort((a, b) => day[b] - day[a]);
  $("sites").innerHTML = sites.length ? "" : "<div class='row'><span>No social media yet today</span><b>0 min</b></div>";
  for (const s of sites) {
    const r = document.createElement("div"); r.className = "row";
    r.innerHTML = "<span>" + s + "</span><b>" + Math.floor(day[s] / 60) + " min</b>";
    $("sites").appendChild(r);
  }
  $("code").value = d.league_code || "";
  $("limit").value = String(limit);
  if (d.league_code) $("status").textContent = "Synced with code " + d.league_code + ". Phone " + (d.phone_today_min || 0) + " min + PC " + pc + " min.";
}
$("save").onclick = async () => {
  const code = $("code").value.trim().toUpperCase();
  await chrome.storage.local.set({ league_code: code });
  if (!code) { $("status").textContent = "Sync off."; return; }
  $("status").textContent = "Syncing...";
  try {
    const r = await syncNow();
    $("status").textContent = "Synced. Phone " + r.phoneMin + " min + PC " + r.pcMin + " min = " + r.combined + " min today.";
  } catch (e) { $("status").textContent = "Sync failed. Check the code and that the league exists on your phone."; }
  render();
};
$("code").addEventListener("keydown", e => { if (e.key === "Enter") $("save").click(); });
$("limit").onchange = async () => { await chrome.storage.local.set({ limitMin: Number($("limit").value) }); render(); };
render();
setInterval(render, 15000);

try {
  const { ipcRenderer } = require("electron");
  document.querySelectorAll("#sites-open button").forEach(b => {
    b.onclick = () => ipcRenderer.send("open-site", b.dataset.site);
  });
  ipcRenderer.on("tick", () => render());
} catch (e) {}
