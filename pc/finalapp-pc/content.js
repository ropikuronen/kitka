// Pause gate + night block + daily limit, same rules as FinalApp on the phone.
(async () => {
  const hour = new Date().getHours();
  const night = hour >= 23 || hour < 7;
  const key = "day_" + new Date().toISOString().slice(0, 10);
  const data = await chrome.storage.local.get([key, "limitMin", "combined_today_min"]);
  const pcMin = Math.floor(((data[key] || {}).total || 0) / 60);
  const usedMin = Math.max(pcMin, data.combined_today_min || 0); // phone + PC together
  const limitMin = data.limitMin || 15;
  const overLimit = usedMin >= limitMin;

  if (!night && !overLimit && sessionStorage.getItem("finalapp_passed_" + location.hostname)) return;

  const show = () => {
    if (!document.body) { requestAnimationFrame(show); return; }
    const el = document.createElement("div");
    el.id = "finalapp-gate";
    el.style.cssText = "position:fixed;inset:0;z-index:2147483647;background:#000;color:#fff;" +
      "display:flex;flex-direction:column;align-items:center;justify-content:center;gap:18px;" +
      "font-family:system-ui,sans-serif;text-align:center;padding:24px";
    const title = night ? "Night mode" : overLimit ? "Daily limit reached" : "Pause";
    const sub = night
      ? "Social sites are locked 23:00–07:00. No override."
      : overLimit
        ? usedMin + " min today. Limit is " + limitMin + " min."
        : usedMin + " min of social media today. Do you actually want this?";
    el.innerHTML = "<div style='font-size:34px;font-weight:700'>" + title + "</div>" +
      "<div style='color:#aaa;font-size:16px'>" + sub + "</div>";
    const close = document.createElement("button");
    close.textContent = "Close this tab";
    close.style.cssText = "background:#fff;color:#000;border:0;border-radius:24px;padding:14px 28px;font-size:16px;line-height:1.2;font-weight:600;cursor:pointer";
    close.onclick = () => { location.href = "about:blank"; };
    el.appendChild(close);
    if (!night && !overLimit) {
      const cont = document.createElement("button");
      let left = 15;
      cont.textContent = "Continue anyway in " + left + "s";
      cont.disabled = true;
      cont.style.cssText = "background:none;color:#555;border:0;font-size:14px;line-height:1.4;cursor:default";
      const tick = setInterval(() => {
        left--;
        if (left <= 0) {
          clearInterval(tick);
          cont.textContent = "Continue anyway";
          cont.disabled = false;
          cont.style.color = "#aaa";
          cont.style.cursor = "pointer";
        } else cont.textContent = "Continue anyway in " + left + "s";
      }, 1000);
      cont.onclick = () => {
        sessionStorage.setItem("finalapp_passed_" + location.hostname, "1");
        el.remove();
      };
      el.appendChild(cont);
    }
    document.body.appendChild(el);
    document.body.style.overflow = "hidden";
  };
  show();
})();
