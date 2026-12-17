(async () => {
  const key = "day_" + new Date().toISOString().slice(0, 10);
  const data = await chrome.storage.local.get([key, "limitMin", "league_code", "phone_today_min", "combined_today_min"]);
  const day = data[key] || {};
  const list = document.getElementById("list");
  const sites = Object.keys(day).filter(k => k !== "total").sort((a, b) => day[b] - day[a]);
  if (!sites.length) list.innerHTML = "<div class='row'><span>No social media yet</span><span>0 min</span></div>";
  for (const s of sites) {
    const r = document.createElement("div"); r.className = "row";
    r.innerHTML = "<span>" + s + "</span><span>" + Math.floor(day[s] / 60) + " min</span>";
    list.appendChild(r);
  }
  const t = document.createElement("div"); t.className = "row total";
  t.innerHTML = "<span>Total</span><span>" + Math.floor((day.total || 0) / 60) + " min</span>";
  list.appendChild(t);
  const sel = document.getElementById("limit");
  sel.value = String(data.limitMin || 15);
  sel.onchange = () => chrome.storage.local.set({ limitMin: Number(sel.value) });
})();

  const codeInput = document.getElementById("code");
  codeInput.value = data.league_code || "";
  const syncRow = document.getElementById("syncrow");
  const showSync = (txt) => { syncRow.textContent = txt; };
  if (data.league_code) {
    showSync("Syncing...");
    syncNow().then(r => showSync("Synced. Phone " + r.phoneMin + " min + PC " + r.pcMin + " min = " + r.combined + " min today"))
      .catch(e => showSync("Sync failed: " + e.message));
  }
  else showSync("No code yet: create a league in FinalApp on your phone, then enter its code here once. It is remembered.");
  const doSave = async () => {
    const code = codeInput.value.trim().toUpperCase();
    await chrome.storage.local.set({ league_code: code });
    if (!code) { showSync("Sync off."); return; }
    showSync("Syncing...");
    try {
      const r = await syncNow();
      showSync("Synced. Phone " + r.phoneMin + " min + PC " + r.pcMin + " min = " + r.combined + " min today");
    } catch (e) { showSync("Sync failed: " + e.message); }
  };
  document.getElementById("save").onclick = doSave;
  codeInput.addEventListener("keydown", e => { if (e.key === "Enter") doSave(); });
  codeInput.onchange = doSave;

  document.getElementById("full").onclick = () => chrome.tabs.create({ url: chrome.runtime.getURL("options.html") });
