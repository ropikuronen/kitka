const { app, BrowserWindow, ipcMain } = require("electron");
const fs = require("fs");
const path = require("path");

const SITES = {
  "YouTube Shorts": "https://www.youtube.com/shorts",
  "Instagram": "https://www.instagram.com",
  "TikTok": "https://www.tiktok.com",
  "Reddit": "https://www.reddit.com"
};
let dash = null;
const siteWins = {};
let activeSite = null;
let lastTick = Date.now();

function storePath() { return path.join(app.getPath("userData"), "finalapp-pc.json"); }
function load() { try { return JSON.parse(fs.readFileSync(storePath(), "utf8")); } catch { return {}; } }
function save(d) { fs.writeFileSync(storePath(), JSON.stringify(d)); }
function today() { return new Date().toLocaleDateString("sv-SE"); }
function dayData(d) { const k = "day_" + today(); if (!d[k]) d[k] = { total: 0 }; return d[k]; }
function nightNow() { const h = new Date().getHours(); return h >= 23 || h < 7; }

setInterval(() => {
  const now = Date.now();
  const secs = Math.round((now - lastTick) / 1000);
  lastTick = now;
  if (activeSite && secs > 0 && secs < 10) {
    const d = load(); const day = dayData(d);
    day[activeSite] = (day[activeSite] || 0) + secs;
    day.total = (day.total || 0) + secs;
    save(d);
    if (dash && !dash.isDestroyed()) {
      dash.webContents.executeJavaScript(
        "localStorage.setItem(" + JSON.stringify("day_" + today()) + "," + JSON.stringify(JSON.stringify(day)) + ");" +
        "localStorage.setItem('limitMin'," + JSON.stringify(JSON.stringify(d.limitMin || 15)) + ")"
      ).catch(() => {});
      dash.webContents.send("tick");
    }
    const limit = d.limitMin || 15;
    const combined = Math.max(Math.floor(day.total / 60), d.combined_today_min || 0);
    if ((combined >= limit || nightNow()) && siteWins[activeSite] && !siteWins[activeSite].isDestroyed()) {
      siteWins[activeSite].close();
    }
  }
}, 1000);

function pauseWindow(site, url) {
  const d = load(); const day = dayData(d);
  const limit = d.limitMin || 15;
  const combined = Math.max(Math.floor((day.total || 0) / 60), d.combined_today_min || 0);
  const blocked = nightNow() ? "Night mode. Locked until 07:00."
    : combined >= limit ? "Daily limit reached. " + combined + " of " + limit + " min used (phone + PC)."
    : null;
  const win = new BrowserWindow({ width: 520, height: 700, backgroundColor: "#000000", autoHideMenuBar: true,
    webPreferences: { nodeIntegration: true, contextIsolation: false } });
  const html = `<!doctype html><html><head><meta charset="utf-8"><style>
    body{background:#000;color:#fff;font-family:system-ui,sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;height:100vh;margin:0;text-align:center;padding:24px;box-sizing:border-box}
    h1{font-size:34px;margin:0 0 12px}p{color:#aaa;font-size:17px;line-height:1.5}
    button{border:0;border-radius:26px;padding:14px 32px;font-size:16px;font-weight:600;cursor:pointer;margin-top:16px}
    #close{background:#fff;color:#000}#cont{background:none;color:#555}</style></head><body>
    <h1>${blocked ? site + " is locked." : "Pause."}</h1>
    <p>${blocked || (site + " closes when the time is up.<br>" + combined + " of " + limit + " min used today (phone + PC).")}</p>
    <button id="close">Close</button>
    ${blocked ? "" : '<button id="cont" disabled>Continue anyway in 15s</button>'}
    <script>
      const { ipcRenderer } = require("electron");
      document.getElementById("close").onclick = () => window.close();
      const cont = document.getElementById("cont");
      if (cont) { let left = 15; const t = setInterval(() => { left--;
        if (left <= 0) { clearInterval(t); cont.disabled = false; cont.textContent = "Continue anyway"; cont.style.color = "#aaa"; }
        else cont.textContent = "Continue anyway in " + left + "s"; }, 1000);
        cont.onclick = () => ipcRenderer.send("open-site-now", ${JSON.stringify(site)}, ${JSON.stringify(url)}); }
    </script></body></html>`;
  win.loadURL("data:text/html;charset=utf-8," + encodeURIComponent(html));
  return win;
}

ipcMain.on("open-site", (e, site) => { if (SITES[site]) pauseWindow(site, SITES[site]); });
ipcMain.on("open-site-url", (e, site, url) => { if (/^https:\/\//.test(url)) pauseWindow(site, url); });
ipcMain.on("open-site-now", (e, site, url) => {
  const from = BrowserWindow.fromWebContents(e.sender);
  const win = new BrowserWindow({ width: 1100, height: 800, autoHideMenuBar: true, title: site + " — FinalApp PC" });
  siteWins[site] = win;
  win.loadURL(url);
  win.on("focus", () => { activeSite = site; lastTick = Date.now(); });
  win.on("blur", () => { if (activeSite === site) activeSite = null; });
  win.on("closed", () => { if (activeSite === site) activeSite = null; delete siteWins[site]; });
  activeSite = site; lastTick = Date.now();
  if (from && !from.isDestroyed()) from.close();
});

app.whenReady().then(() => {
  dash = new BrowserWindow({ width: 520, height: 860, backgroundColor: "#000000", autoHideMenuBar: true,
    webPreferences: { nodeIntegration: true, contextIsolation: false } });
  dash.loadFile("index.html");
});
app.on("window-all-closed", () => app.quit());
