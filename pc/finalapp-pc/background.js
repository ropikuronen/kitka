importScripts("sync.js");
// Tracks minutes per day on social sites, based on the active tab.
const SITES = ["reddit.com","youtube.com","instagram.com","tiktok.com"];
// YouTube counts only on Shorts. Normal YouTube is not tracked or blocked.
let active = null; // {site, since}

function siteOf(url) {
  try {
    const u = new URL(url);
    const h = u.hostname.replace(/^www\./, "");
    const site = SITES.find(s => h === s || h.endsWith("." + s)) || null;
    if (site === "youtube.com" && !u.pathname.startsWith("/shorts")) return null;
    return site;
  } catch { return null; }
}
function today() { return new Date().toISOString().slice(0, 10); }

async function flush() {
  if (!active) return;
  const secs = Math.round((Date.now() - active.since) / 1000);
  const site = active.site;
  active = null;
  if (secs <= 0) return;
  const key = "day_" + today();
  const data = await chrome.storage.local.get(key);
  const day = data[key] || {};
  day[site] = (day[site] || 0) + secs;
  day.total = (day.total || 0) + secs;
  await chrome.storage.local.set({ [key]: day });
  syncNow().catch(() => {});
}

async function refresh() {
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  const site = tab && tab.url ? siteOf(tab.url) : null;
  if (active && active.site === site) return;
  await flush();
  if (site) active = { site, since: Date.now() };
}

chrome.tabs.onActivated.addListener(refresh);
chrome.tabs.onUpdated.addListener((id, info) => { if (info.url || info.status === "complete") refresh(); });
chrome.windows.onFocusChanged.addListener(w => { if (w === chrome.windows.WINDOW_ID_NONE) flush(); else refresh(); });
setInterval(refresh, 30000);
setInterval(() => syncNow().catch(() => {}), 120000);
syncNow().catch(() => {});
refresh();
