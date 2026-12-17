
// Desktop app storage shim (same keys as the extension).
const chrome = { storage: { local: {
  async get(keys) {
    if (keys === null) { const o = {}; for (let i = 0; i < localStorage.length; i++) { const k = localStorage.key(i); o[k] = JSON.parse(localStorage.getItem(k)); } return o; }
    const list = Array.isArray(keys) ? keys : [keys]; const o = {};
    for (const k of list) { const v = localStorage.getItem(k); if (v !== null) o[k] = JSON.parse(v); }
    return o;
  },
  async set(obj) { for (const k in obj) localStorage.setItem(k, JSON.stringify(obj[k])); }
}}};
// Syncs with FinalApp on the phone through the same league code.
// The PC joins the league as a member named "PC" and writes only its
// social minutes per day. The phone already writes its own minutes.
// Combined minutes = phone + PC, so one daily limit covers both.
const FB_KEY = "AIzaSyDreXScj7EGOVzlYWlSti45lKcm-vyR26E";
const FB_DOCS = "https://firestore.googleapis.com/v1/projects/finalapp-ab415/databases/(default)/documents";

async function fbToken() {
  const d = await chrome.storage.local.get(["fb_token", "fb_exp", "fb_refresh", "fb_uid"]);
  if (d.fb_token && Date.now() < (d.fb_exp || 0) - 60000) return d.fb_token;
  let json;
  if (d.fb_refresh) {
    const r = await fetch("https://securetoken.googleapis.com/v1/token?key=" + FB_KEY, {
      method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: "grant_type=refresh_token&refresh_token=" + d.fb_refresh
    });
    const j = await r.json();
    json = { idToken: j.id_token, refreshToken: j.refresh_token, expiresIn: j.expires_in, localId: j.user_id };
  } else {
    const r = await fetch("https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=" + FB_KEY, {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ returnSecureToken: true })
    });
    json = await r.json();
  }
  await chrome.storage.local.set({
    fb_token: json.idToken, fb_refresh: json.refreshToken, fb_uid: json.localId,
    fb_exp: Date.now() + Number(json.expiresIn) * 1000
  });
  return json.idToken;
}

async function fb(method, path, body) {
  const token = await fbToken();
  const r = await fetch(FB_DOCS + path, {
    method, headers: { Authorization: "Bearer " + token, "Content-Type": "application/json" },
    body: body ? JSON.stringify(body) : undefined
  });
  if (!r.ok) throw new Error("HTTP " + r.status);
  return r.json();
}

// Push PC minutes for today, then read everyone and store the combined total.
async function syncNow() {
  const d = await chrome.storage.local.get(["league_code", "fb_uid"]);
  const code = (d.league_code || "").trim().toUpperCase();
  if (!code) return null;
  await fbToken();
  const uid = (await chrome.storage.local.get("fb_uid")).fb_uid;
  const today = new Date().toISOString().slice(0, 10);
  const dayData = await chrome.storage.local.get("day_" + today);
  const pcMin = Math.floor(((dayData["day_" + today] || {}).total || 0) / 60);
  const days = {};
  // Keep the last 40 days like the phone does.
  const all = await chrome.storage.local.get(null);
  for (const k of Object.keys(all)) {
    if (!k.startsWith("day_")) continue;
    const date = k.slice(4);
    if ((Date.now() - new Date(date).getTime()) / 86400000 > 40) continue;
    days[date] = { integerValue: String(Math.floor((all[k].total || 0) / 60)) };
  }
  await fb("PATCH", "/groups/" + code + "/members/" + uid, {
    fields: {
      name: { stringValue: "PC" },
      days: { mapValue: { fields: days } }
    }
  });
  const list = await fb("GET", "/groups/" + code + "/members?pageSize=100");
  let phoneMin = 0, combined = pcMin;
  for (const doc of list.documents || []) {
    const id = doc.name.split("/").pop();
    if (id === uid) continue;
    const f = doc.fields?.days?.mapValue?.fields?.[today];
    const v = f ? Number(f.integerValue || 0) : 0;
    phoneMin += v;
    combined += v;
  }
  await chrome.storage.local.set({ pc_today_min: pcMin, phone_today_min: phoneMin, combined_today_min: combined, sync_at: Date.now() });
  return { pcMin, phoneMin, combined };
}
