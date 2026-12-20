package fi.ropi.kitka

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The pause. When a selected app comes to the front:
 *  1. Pause screen: Close works at once, Open anyway unlocks after the pause.
 *  2. Open anyway gives you 2 minutes.
 *  3. The app runs with a timer on top.
 *  4. Time is up: back to the home screen, the app is locked for a while.
 */
class KitkaService : AccessibilityService() {

    companion object {
        const val SCROLL_GAP_MS = 800L

        @Volatile
        private var instance: KitkaService? = null

        fun since(ctx: Context): Long =
            ctx.getSharedPreferences("kitka", Context.MODE_PRIVATE).getLong("since", 0L)

        /**
         * Bank apps refuse to run while a sideloaded app has Accessibility on.
         * Turning it off is the only way in; Android does not let the app turn
         * it back on, so the user re-enables it in Settings afterwards.
         */
        fun disableForBank(): Boolean {
            val s = instance ?: return false
            return try { s.disableSelf(); true } catch (e: Exception) { false }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var overlay: View? = null
    private var overlayPkg: String? = null
    private var overlayIsGate = false

    // Pre-created blank shield. The real block screen takes a few
    // milliseconds to build (and the gate used to query usage stats
    // first); that gap was enough to tap Uninstall before the overlay
    // landed. The shield goes up first, in the same event, so touches
    // hit it instead of the screen underneath, and the real screen
    // then swaps in for it. It expires on its own if anything goes
    // wrong, so it can never trap the user.
    private var shieldView: View? = null
    private val shieldExpire = Runnable {
        if (overlay != null && overlay === shieldView) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
    }

    private fun showShield(pkg: String?, gate: Boolean) {
        if (overlay != null) return
        if (!screenUsable()) return
        val manager = wm ?: return
        val shield = shieldView ?: FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
            .also { shieldView = it }
        try {
            manager.addView(shield, overlayParams())
        } catch (e: Exception) { return }
        overlay = shield; overlayPkg = pkg; overlayIsGate = gate
        handler.removeCallbacks(shieldExpire)
        handler.postDelayed(shieldExpire, 15_000)
    }

    /** If the shield is up and the screen turned out safe, take it down. */
    private fun hideShield() {
        if (overlay != null && overlay === shieldView) hideOverlay()
    }
    private var timerView: View? = null
    private var timerText: TextView? = null
    private var timerBar: LinearLayout? = null
    private var currentPkg: String? = null

    // An overlay must never survive the screen turning off or the lock
    // screen appearing: over the keyguard its buttons cannot be reached,
    // which once trapped the user until a forced restart.
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_USER_PRESENT -> {
                    hideOverlay(); hideTimer()
                }
            }
        }
    }
    private var screenReceiverOn = false

    private fun screenUsable(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isInteractive == false) return false
        val km = getSystemService(KeyguardManager::class.java)
        if (km?.isKeyguardLocked == true) return false
        return true
    }

    private var sessionPkg: String? = null
    private var sessionStart = 0L
    private var sessionEnd = 0L
    private var sessionSwipes = 0
    private var lastScrollAt = 0L
    private val ignored = HashSet<String>()
    private val hhmm = DateTimeFormatter.ofPattern("HH:mm")

    private val tick = object : Runnable {
        override fun run() {
            val pkg = sessionPkg ?: return
            val left = sessionEnd - System.currentTimeMillis()
            if (left <= 0) { timeUp(pkg); return }
            if (currentPkg == pkg) updateTimer(left)
            handler.postDelayed(this, 1000)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connectedAt = System.currentTimeMillis()
        // No grace period on (re)start: protection already on means guard on.
        lastAdminActive = uninstallProtectionOn()
        wm = getSystemService(WindowManager::class.java)
        val p = getSharedPreferences("kitka", Context.MODE_PRIVATE)
        if (!p.contains("since")) p.edit().putLong("since", System.currentTimeMillis()).apply()
        Store.markServiceOn(this)
        Proof.schedule(this)
        ignored.addAll(listOf(packageName, "android", "com.android.systemui",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller"))
        try {
            getSystemService(InputMethodManager::class.java)?.enabledInputMethodList?.forEach { ignored.add(it.packageName) }
        } catch (e: Exception) { }
        if (!screenReceiverOn) {
            try {
                registerReceiver(screenReceiver, IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                })
                screenReceiverOn = true
            } catch (e: Exception) { }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString() ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                onWindow(pkg, e.className?.toString() ?: "")
                if (pkg in BROWSERS) checkBrowser(pkg, true)
                if (pkg in SETTINGS_PKGS) checkSettingsGuard(pkg, e.className?.toString() ?: "", force = true, eventTexts = e.text.map { it.toString().lowercase() })
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> onScroll(pkg, e)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (pkg in BROWSERS) checkBrowser(pkg, false)
                if (pkg in SETTINGS_PKGS) checkSettingsGuard(pkg, e.className?.toString() ?: "", force = false, eventTexts = e.text.map { it.toString().lowercase() })
            }
        }
    }

    // ---------- browsers ----------

    private val BROWSERS = mapOf(
        "com.android.chrome" to listOf("com.android.chrome:id/url_bar"),
        "com.chrome.beta" to listOf("com.chrome.beta:id/url_bar"),
        "com.sec.android.app.sbrowser" to listOf("com.sec.android.app.sbrowser:id/location_bar_edit_text", "com.sec.android.app.sbrowser:id/custom_tab_toolbar_url_bar_text"),
        "com.google.android.googlequicksearchbox" to listOf("com.google.android.googlequicksearchbox:id/url", "com.google.android.googlequicksearchbox:id/search_box", "com.google.android.googlequicksearchbox:id/googleapp_omnibox_text"),
        "org.mozilla.firefox" to listOf("org.mozilla.firefox:id/mozac_browser_toolbar_url_view"),
        "com.brave.browser" to listOf("com.brave.browser:id/url_bar"),
        "com.microsoft.emmx" to listOf("com.microsoft.emmx:id/url_bar"),
        "com.opera.browser" to listOf("com.opera.browser:id/url_field"),
        "com.duckduckgo.mobile.android" to listOf("com.duckduckgo.mobile.android:id/omnibarTextInput"),
    )

    private var lastBrowserCheck = 0L

    /**
     * Reads only the address bar of a browser, to see if a blocked site is open.
     * Nothing else on the screen is read, and nothing is saved or sent.
     */
    private fun checkBrowser(pkg: String, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastBrowserCheck < 250) return
        lastBrowserCheck = now
        if (overlay != null) return
        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return
        var url: String? = null
        for (id in BROWSERS[pkg] ?: emptyList()) {
            val n = try { root.findAccessibilityNodeInfosByViewId(id) } catch (e: Exception) { null }
            val t = n?.firstOrNull()?.text?.toString()
            if (!t.isNullOrBlank()) { url = t; break }
        }
        val u = url?.lowercase()?.trim() ?: return
        val host = Sites.clean(u) ?: return
        Sites.match(this, host)?.let { showBrowserBlock(pkg, it) }
    }

    private fun showBrowserBlock(browser: String, site: String) {
        showShield(browser, gate = false)
        val (root, col) = frame()
        col.addView(tv("$site is blocked in the browser.", 32f, Pal.INK, Fonts.BOLD))
        col.addView(tv("It is on your Websites list. Removing it takes 24 hours.", 18f, Pal.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        col.addView(button("Close", primary = true) { leaveSite(browser) }
            .apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(36) })
        addOverlay(root, browser, gate = false)
    }

    /**
     * Moves the browser off the blocked site so it can be used again: opens a plain Google
     * page in the same browser. The blocked tab stays behind and is blocked again if opened.
     */
    private fun leaveSite(browser: String) {
        hideOverlay()
        lastBrowserCheck = System.currentTimeMillis() + 1500   // let the new page load before checking again
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com"))
                .setPackage(browser)
                .putExtra("com.android.browser.application_id", packageName)
                .putExtra("create_new_tab", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
    }

    /** The only apps that work in night mode: calls, messages, WhatsApp, alarm. */
    private val NIGHT_ALLOWED = setOf(
        // dialer / in-call
        "com.samsung.android.dialer", "com.google.android.dialer", "com.android.dialer",
        "com.samsung.android.incallui", "com.android.incallui", "com.samsung.android.app.telephonyui",
        // messages
        "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms",
        // WhatsApp
        "com.whatsapp",
        // alarm clock
        "com.sec.android.app.clockpackage", "com.google.android.deskclock", "com.android.deskclock"
    )

    private var homePkg: String? = null

    private fun isHome(pkg: String): Boolean {
        if (homePkg == null) {
            try {
                homePkg = packageManager.resolveActivity(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
            } catch (e: Exception) { }
        }
        return pkg == homePkg
    }

    private fun uninstallProtectionOn(): Boolean = try {
        val dpm = getSystemService(android.app.admin.DevicePolicyManager::class.java)
        dpm?.isAdminActive(android.content.ComponentName(this, AdminReceiver::class.java)) == true
    } catch (e: Exception) { false }

    // ---------- always-on Settings guard ----------

    private val SETTINGS_PKGS = setOf("com.android.settings", "com.samsung.android.settings")

    private var connectedAt = 0L
    private var lastAdminActive = false
    private var adminActivatedAt = 0L
    private var lastGuardCheck = 0L

    /**
     * While uninstall protection (device admin) is on, the Settings screens
     * that could undo FinalApp are blocked at all times, not only at night:
     * device admin deactivation, FinalApp's app-info screen (uninstall /
     * force stop) and the accessibility screen where this service could be
     * turned off. Every other Settings screen works normally.
     *
     * Detection is text-based: the screen must mention FinalApp AND carry a
     * danger phrase (English or Finnish). Single-word labels like
     * "Uninstall" / "Poista" only count as a whole node text, so sentences
     * merely mentioning uninstalling (e.g. the activation explanation) do
     * not trigger it. Only Settings windows are scanned, throttled, with a
     * capped node walk; nothing is saved or sent.
     *
     * Bank mode still works: it turns Accessibility off from inside the
     * app, and while the service is off this guard does not run at all, so
     * re-enabling Accessibility in Settings afterwards is unguarded. A
     * short grace period after the service connects (just re-enabled) and
     * after protection is first activated keeps the guard from firing on
     * the very screen the user just used to turn things on.
     */
    private var lastGuardCls = ""
    private var lastSafeGuardCls = ""
    private var lastSafeGuardAt = 0L
    private var guardFinalAppSeenUntil = 0L

    // Strong danger phrases (English + Finnish, incl. Samsung's wording:
    // "Laitteen hallintasovellus", "Poista aktivointi ja asennus"). A hit
    // in the event's own texts means this screen is likely dangerous, so
    // the shield goes up before the node walk. "Sovelluksen tiedot" is
    // deliberately not here: it is the title of every app's info screen,
    // so it only counts in the verdict, together with FinalApp.
    private val GUARD_STRONG_PHRASES = listOf(
        "poista aktivointi", "aktivointi ja asennus",
        "laitteen hallintasovellus", "hallintasovellus on aktiivinen",
        "poista asennus", "deactivate", "poista käytöstä",
        "device admin", "laitevalvoja", "force stop",
        "pakota lopetus", "pakota pysäytys", "pakota lopettamaan"
    )

    private fun checkSettingsGuard(pkg: String, cls: String, force: Boolean, eventTexts: List<String>) {
        if (overlay != null) return
        val now = System.currentTimeMillis()
        val adminOn = uninstallProtectionOn()
        if (adminOn && !lastAdminActive) adminActivatedAt = now
        lastAdminActive = adminOn
        if (!adminOn) return
        // Short grace only for the activation screen itself settling.
        // The old blanket 15 s was a usable window to reach Uninstall
        // right after turning protection on.
        if (now - adminActivatedAt < 3_000) return

        val clsLower = cls.lowercase()
        val strongHint = eventTexts.any { t ->
            t == "uninstall" || t == "poista" || GUARD_STRONG_PHRASES.any { t.contains(it) }
        }
        val weakHint = eventTexts.any { it.contains("finalapp") }
        val clsDanger = clsLower.contains("installedappdetails") || clsLower.contains("appinfo") ||
            clsLower.contains("deviceadmin") || clsLower.contains("accessibility")
        val navigated = cls != lastGuardCls

        if (!force) {
            // Content-changed events flood in while scrolling/animating.
            // A screen just judged safe is not re-scanned for 3 s, and
            // other content changes are throttled to 2/s, unless the
            // event itself carries a danger phrase. Navigation (window
            // state changed, incl. Back and dialogs) always scans at
            // once: that is the race that matters.
            if (cls == lastSafeGuardCls && now - lastSafeGuardAt < 3_000 && !strongHint) return
            if (now - lastGuardCheck < 500 && !strongHint && !navigated) return
        }
        lastGuardCheck = now
        lastGuardCls = cls

        // Shield ONLY on likely-danger screens: danger class, danger
        // phrase in the event, or navigation right after a screen that
        // mentioned FinalApp (app-info -> its uninstall dialog, Back
        // returning to app-info). Shielding every Settings scan made
        // the blank shield flicker on/off up to 10x/s on safe screens
        // (Wi-Fi etc.) and lagged the whole Settings app. Safe screens
        // are scanned shield-less; the scan is synchronous and capped,
        // and known danger entry points still get the shield first.
        val likelyDanger = clsDanger || strongHint ||
            (force && (weakHint || now < guardFinalAppSeenUntil))
        if (likelyDanger) showShield(pkg, gate = false)

        val root = try { rootInActiveWindow } catch (e: Exception) { null }
        if (root == null || root.packageName?.toString() !in SETTINGS_PKGS) { hideShield(); return }

        val texts = ArrayList<String>()
        guardSawFinalApp = false; guardSawDanger = false
        collectTexts(root, texts, intArrayOf(300))
        if (texts.none { it.contains("finalapp") }) {
            hideShield(); lastSafeGuardCls = cls; lastSafeGuardAt = now; return
        }
        guardFinalAppSeenUntil = now + 10_000

        val joined = texts.joinToString("\n")
        // The activation screen itself must stay usable; it says
        // "Aktivoi laitteen hallintasovellus" without "Poista aktivointi".
        val activationScreen = (joined.contains("aktivoi laitteen") ||
            joined.contains("activate this device") ||
            joined.contains("activate device admin")) &&
            !joined.contains("poista aktivointi")
        val adminScreen = joined.contains("poista aktivointi") ||
            joined.contains("aktivointi ja asennus") ||
            joined.contains("laitteen hallintasovellus") ||
            joined.contains("hallintasovellus on aktiivinen") ||
            joined.contains("deactivate") || joined.contains("poista käytöstä") ||
            joined.contains("device admin") || joined.contains("laitevalvoja") ||
            clsLower.contains("deviceadmin")
        val appInfoScreen = texts.any { it == "uninstall" || it == "poista" } ||
            joined.contains("poista asennus") || joined.contains("sovelluksen tiedot") ||
            joined.contains("force stop") || joined.contains("pakota lopetus") ||
            joined.contains("pakota pysäytys") || joined.contains("pakota lopettamaan") ||
            clsLower.contains("installedappdetails") || clsLower.contains("appinfo")
        // Grace right after connecting: the user just turned Accessibility
        // back on (e.g. after bank mode) and is still on that screen.
        val accessibilityScreen = now - connectedAt >= 10_000 && (
            joined.contains("accessibility") || joined.contains("esteettömyys") ||
            joined.contains("helppokäyttö") || joined.contains("use finalapp") ||
            joined.contains("käytä finalapp") || joined.contains("allow finalapp") ||
            joined.contains("salli finalapp") || clsLower.contains("accessibility"))

        if (!activationScreen && (adminScreen || appInfoScreen || accessibilityScreen)) {
            showProtectedBlocked(pkg)
        } else {
            hideShield(); lastSafeGuardCls = cls; lastSafeGuardAt = now
        }
    }

    /**
     * Collects visible texts and content descriptions, lowercased,
     * capped at 300 nodes, breadth-first so titles and buttons (shallow
     * in the tree) are seen before deep list rows. Stops as soon as
     * FinalApp plus a hard danger signal have both been seen: the
     * verdict cannot change after that.
     */
    private fun collectTexts(root: android.view.accessibility.AccessibilityNodeInfo, out: MutableList<String>, budget: IntArray) {
        val queue = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(root)
        var head = 0
        while (head < queue.size && budget[0] > 0) {
            val node = queue[head++]
            budget[0]--
            node.text?.toString()?.trim()?.lowercase()?.let { if (it.isNotEmpty()) { out.add(it); noteGuardText(it) } }
            node.contentDescription?.toString()?.trim()?.lowercase()?.let { if (it.isNotEmpty()) { out.add(it); noteGuardText(it) } }
            if (guardSawFinalApp && guardSawDanger) return
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (e: Exception) { null } ?: continue
                queue.add(child)
            }
        }
    }

    private var guardSawFinalApp = false
    private var guardSawDanger = false

    private fun noteGuardText(t: String) {
        if (t.contains("finalapp")) guardSawFinalApp = true
        if (t == "uninstall" || t == "poista" || t.contains("sovelluksen tiedot") ||
            GUARD_STRONG_PHRASES.any { t.contains(it) }) guardSawDanger = true
    }

    private fun onWindow(pkg: String, cls: String = "") {
        if (!screenUsable()) {
            hideOverlay(); hideTimer()
            return
        }
        if (pkg in ignored) {
            // System UI (lock screen, shade) must always clear the overlay.
            if (pkg == "com.android.systemui") hideOverlay()
            return
        }

        if (overlay != null && pkg != overlayPkg) {
            if (overlayIsGate) overlayPkg?.let { Db.get(this).log(it, Ev.CLOSE) }
            hideOverlay()
        }
        currentPkg = pkg

        val now = System.currentTimeMillis()
        val inSession = sessionPkg == pkg && sessionEnd > now
        if (!inSession) hideTimer()
        if (overlay != null) return

        // Uninstall guard: while uninstall protection (device admin) is on, the
        // system uninstall confirmation is blocked. Installing/updating apps
        // (including FinalApp itself) is not touched. Bank mode is unaffected:
        // it turns Accessibility off, so this service is not running then.
        if (pkg in PACKAGE_INSTALLERS && cls.contains("Uninstall", ignoreCase = true) && uninstallProtectionOn()) {
            showUninstallBlocked(pkg)
            return
        }

        // Night mode: whitelist lock. Everything except calls, messages,
        // WhatsApp and the alarm is locked — browsers and Settings included,
        // so device admin cannot be deactivated at night either.
        if (Store.nightActive(this)) {
            if (pkg in NIGHT_ALLOWED || pkg == packageName || isHome(pkg)) return
            hideTimer()
            showNightLocked(pkg)
            return
        }

        if (pkg !in Targets.active(this)) return
        when {
            Store.brickOn(this) -> showBrickLocked(pkg)
            Store.lockedUntil(this, pkg) > now -> showLocked(pkg)
            inSession -> showTimer()
            else -> showGate(pkg)
        }
    }

    private val PACKAGE_INSTALLERS = setOf(
        "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller"
    )

    private var lastSingle = -1
    private var lastSingleCls = ""
    private var burstY = 0
    private var burstAt = 0L

    /**
     * A video feed (Reels, TikTok, Shorts, Spotlight) shows one item at a time: when it settles,
     * the first and last visible item are the same. A chat or a normal list shows many at once.
     * So one video = the single visible item changes. If an app gives no item numbers, one
     * fast swipe of at least about 60 % of the screen counts instead. Lists that do give item
     * numbers and show several items never count, so scrolling a chat is not a video.
     */
    private fun onScroll(pkg: String, e: AccessibilityEvent) {
        if (overlay != null || pkg != sessionPkg) return
        val cls = e.className?.toString() ?: ""
        val from = e.fromIndex; val to = e.toIndex
        log(pkg, cls, from, to, e.itemCount, e.scrollDeltaY)
        var moved = false
        if (from >= 0 && to >= 0) {
            if (from == to) {
                if (cls == lastSingleCls && lastSingle >= 0 && from != lastSingle) moved = true
                lastSingle = from; lastSingleCls = cls
            }
        } else {
            val dy = e.scrollDeltaY
            if (dy != -1 && dy != 0) {
                val now = System.currentTimeMillis()
                if (now - burstAt > 600) burstY = 0
                burstAt = now
                burstY += Math.abs(dy)
                if (burstY >= resources.displayMetrics.heightPixels * 6 / 10) { moved = true; burstY = 0 }
            }
        }
        if (!moved) return
        val now = System.currentTimeMillis()
        if (now - lastScrollAt < SCROLL_GAP_MS) return
        lastScrollAt = now
        Db.get(this).log(pkg, Ev.SCROLL); sessionSwipes++
        updateTimer(sessionEnd - System.currentTimeMillis())
    }

    /** Last scroll events, kept only on the phone, so a wrong count can be fixed per app. */
    private fun log(pkg: String, cls: String, from: Int, to: Int, count: Int, dy: Int) {
        try {
            val f = java.io.File(filesDir, "scroll-log.txt")
            if (f.length() > 60_000) f.writeText(f.readLines().takeLast(200).joinToString("\n") + "\n")
            f.appendText("${System.currentTimeMillis() % 100_000_000} $pkg ${cls.substringAfterLast('.')} from=$from to=$to n=$count dy=$dy\n")
        } catch (e: Exception) { }
    }

    // ---------- screens ----------

    private fun frame(): Pair<FrameLayout, LinearLayout> {
        val root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(56), dp(28), dp(40))
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(col, FrameLayout.LayoutParams(MATCH, WRAP)) }
        root.addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))
        return root to col
    }

    private fun pauseSeconds(): Int {
        val base = Rules.get(this, Rules.PAUSE)
        val night = Rules.get(this, Rules.NIGHT)
        val h = LocalTime.now().hour
        return if (night > 0 && (h >= 23 || h < 7)) maxOf(base, night) else base
    }

    private fun showGate(pkg: String) {
        // Shield first, stats after the overlay is up: the usage-stats
        // query used to run while the app underneath was still tappable.
        showShield(pkg, gate = true)
        val db = Db.get(this)
        val name = appLabel(pkg)

        val (root, col) = frame()
        col.addView(tv(name, 40f, Pal.INK, Fonts.BOLD))
        val opensView = tv("", 18f, Pal.MUTED).apply { setPadding(0, dp(10), 0, 0) }
        col.addView(opensView)
        val minutesView = tv("", 18f, Pal.MUTED).apply { visibility = View.GONE }
        col.addView(minutesView)

        val note = card(top = 28).apply { background = rounded(Color.rgb(17, 17, 17), dpf(16f)) }
        note.addView(caps("From the creator"))
        note.addView(tv(Content.PAUSE_HEAD, 23f, Pal.INK, Fonts.BOLD).apply { setPadding(0, dp(8), 0, 0) })
        val more = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        for (line in Content.PAUSE_MORE) more.addView(body(line, Pal.SOFT, 16f).apply { setPadding(0, dp(10), 0, 0) })
        note.addView(more)
        val toggle = underlineLink("Read more") {}
        toggle.setOnClickListener {
            val show = more.visibility != View.VISIBLE
            more.visibility = if (show) View.VISIBLE else View.GONE
            toggle.text = if (show) "Show less" else "Read more"
        }
        note.addView(toggle)
        col.addView(note)
        col.addView(space(24))

        col.addView(button("Close", primary = true) {
            db.log(pkg, Ev.CLOSE)
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        })
        val secs = pauseSeconds()
        val cont = button("Open anyway in $secs", primary = false) {}
        cont.isEnabled = false
        cont.alpha = 0.4f
        cont.setOnClickListener { if (cont.isEnabled) startSession(pkg, 2) }
        col.addView(cont)

        if (!addOverlay(root, pkg, gate = true)) return
        db.log(pkg, Ev.ATTEMPT)
        opensView.text = "${ordinal(db.countToday(pkg, Ev.ATTEMPT))} open today."
        val (s, e) = Usage.dayBounds(LocalDate.now())
        val minutes = if (Usage.hasPermission(this)) (Usage.foregroundMs(this, s, e, setOf(pkg))[pkg] ?: 0L) / 60_000 else -1L
        if (minutes >= 0) { minutesView.text = "${fmtMin(minutes)} so far today."; minutesView.visibility = View.VISIBLE }
        var left = secs
        val r = object : Runnable {
            override fun run() {
                if (overlay !== root) return
                left--
                if (left <= 0) { cont.isEnabled = true; cont.alpha = 1f; cont.text = "Open anyway for 2 min" }
                else { cont.text = "Open anyway in $left"; handler.postDelayed(this, 1000) }
            }
        }
        handler.postDelayed(r, 1000)
    }

    private fun showChoose(pkg: String, name: String) {
        hideOverlay()
        val (root, col) = frame()
        col.addView(tv("How long?", 40f, Pal.INK, Fonts.BOLD))
        col.addView(body("$name closes when the time is up, then stays locked for ${Rules.get(this, Rules.LOCK)} minutes.", Pal.MUTED, 18f).apply { setPadding(0, dp(10), 0, dp(28)) })
        val grid = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((i, m) in listOf(2, 5, 10).withIndex()) {
            val b = tv("$m min", 20f, Pal.INK, Fonts.MED).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(22), 0, dp(22))
                background = rounded(Color.TRANSPARENT, dpf(16f), Pal.DIM, dp(1))
                isClickable = true
                setOnClickListener { startSession(pkg, m) }
            }
            grid.addView(b, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) leftMargin = dp(10) })
        }
        col.addView(grid)
        col.addView(button("Close instead", primary = true) {
            Db.get(this).log(pkg, Ev.CLOSE)
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(24) })
        addOverlay(root, pkg, gate = true)
    }

    private fun startSession(pkg: String, minutes: Int) {
        Db.get(this).log(pkg, Ev.CONTINUE)
        hideOverlay()
        sessionPkg = pkg; lastSingle = -1; lastSingleCls = ""; burstY = 0
        sessionStart = System.currentTimeMillis()
        sessionEnd = sessionStart + minutes * 60_000L
        sessionSwipes = 0
        currentPkg = pkg
        showTimer()
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    private fun timeUp(pkg: String) {
        handler.removeCallbacks(tick)
        val lockMin = Rules.get(this, Rules.LOCK)
        val until = System.currentTimeMillis() + lockMin * 60_000L
        Store.lock(this, pkg, until)
        val usedMin = ((sessionEnd - sessionStart) / 60_000).toInt()
        val swipes = sessionSwipes
        sessionPkg = null
        hideTimer()
        performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

        val name = appLabel(pkg)
        val (s, e) = Usage.dayBounds(LocalDate.now())
        val todayMin = if (Usage.hasPermission(this)) (Usage.foregroundMs(this, s, e, setOf(pkg))[pkg] ?: 0L) / 60_000 else -1L
        val (root, col) = frame()
        col.addView(tv("Time is up.", 40f, Pal.INK, Fonts.BOLD))
        col.addView(tv("Your $usedMin minutes in $name are over.", 18f, Pal.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        col.addView(tv("It is locked until ${fmtTime(until)}.", 18f, Pal.MUTED))
        val c = card(top = 32)
        c.addView(row(metric("$swipes", "Videos this session"), metric(if (todayMin >= 0) fmtMin(todayMin) else "-", "Today in $name")))
        col.addView(c)
        col.addView(button("OK", primary = true) { hideOverlay() }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(32) })
        addOverlay(root, null, gate = false)
    }

    /** Brick mode: no way through. Only the physical tag unlocks. */
    private fun showBrickLocked(pkg: String) {
        showShield(pkg, gate = false)
        Db.get(this).log(pkg, Ev.ATTEMPT)
        val name = appLabel(pkg)
        val (root, col) = frame()
        col.addView(tv("$name is locked.", 36f, Pal.INK, Fonts.BOLD))
        col.addView(tv("Brick mode is on. Tap your tag to unlock.", 18f, Pal.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        col.addView(button("Close", primary = true) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(36) })
        col.addView(button("Ride out the urge", primary = false) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("open", "urge"))
        })
        addOverlay(root, pkg, gate = false)
    }

    /** Night mode: no way through until morning. Only the whitelist works. */
    private fun showNightLocked(pkg: String) {
        showShield(pkg, gate = false)
        Db.get(this).log(pkg, Ev.ATTEMPT)
        val endMin = Store.nightEndMin(this)
        val until = String.format(EN, "%02d:%02d", endMin / 60, endMin % 60)
        val (root, col) = frame()
        col.addView(tv("Night mode.", 36f, Pal.INK, Fonts.BOLD))
        col.addView(tv("Only calls, messages, WhatsApp and alarm until $until.", 18f, Pal.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        col.addView(button("Close", primary = true) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(36) })
        col.addView(button("Ride out the urge", primary = false) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("open", "urge"))
        })
        addOverlay(root, pkg, gate = false)
    }

    /** Uninstall protection is on: the uninstall confirmation does not get through. */
    private fun showUninstallBlocked(pkg: String) {
        showShield(pkg, gate = false)
        val (root, col) = frame()
        col.addView(tv("Uninstall protection is on.", 36f, Pal.INK, Fonts.BOLD))
        col.addView(tv("FinalApp cannot be deleted while it is active. That was the deal you made with yourself.", 18f, Pal.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        col.addView(button("Close", primary = true) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(36) })
        addOverlay(root, pkg, gate = false)
    }

    /** Settings guard: the screens that could undo FinalApp do not get through. */
    private fun showProtectedBlocked(pkg: String) {
        showShield(pkg, gate = false)
        val (root, col) = frame()
        col.addView(tv("FinalApp is protected.", 36f, Pal.INK, Fonts.BOLD))
        col.addView(tv("Uninstall protection is on. This screen stays closed — that was the deal you made with yourself.", 18f, Pal.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        col.addView(button("Close", primary = true) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(36) })
        col.addView(button("Ride out the urge", primary = false) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("open", "urge"))
        })
        addOverlay(root, pkg, gate = false)
    }

    private fun showLocked(pkg: String) {
        showShield(pkg, gate = false)
        val name = appLabel(pkg)
        val until = Store.lockedUntil(this, pkg)
        val (root, col) = frame()
        col.addView(tv("$name is locked.", 36f, Pal.INK, Fonts.BOLD))
        col.addView(tv("Until ${fmtTime(until)}. Your time was up.", 18f, Pal.MUTED).apply { setPadding(0, dp(10), 0, 0) })
        col.addView(button("Close", primary = true) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(36) })
        col.addView(button("Ride out the urge", primary = false) {
            hideOverlay()
            performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("open", "urge"))
        })
        addOverlay(root, pkg, gate = false)
    }

    // ---------- timer pill ----------

    private fun showTimer() {
        if (timerView != null) return
        val manager = wm ?: return
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = rounded(Color.argb(200, 0, 0, 0), dpf(10f))
        }
        val t = tv("", 11f, Pal.INK, Fonts.MED).apply { gravity = Gravity.CENTER }
        pill.addView(t)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Sits in the status bar, over the phone's clock, so it never covers the app itself.
            gravity = Gravity.TOP or Gravity.START; x = dp(10)
            y = ((statusBarPx() - dp(18)) / 2).coerceAtLeast(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        try { manager.addView(pill, lp) } catch (e: Exception) { return }
        timerView = pill; timerText = t; timerBar = null
        updateTimer(sessionEnd - System.currentTimeMillis())
    }

    private fun updateTimer(leftMs: Long) {
        val t = timerText ?: return
        val secs = (leftMs / 1000).coerceAtLeast(0)
        t.text = "${secs / 60}:${String.format(EN, "%02d", secs % 60)} · $sessionSwipes videos"
        val total = (sessionEnd - sessionStart).coerceAtLeast(1)
        val f = (leftMs.toFloat() / total).coerceIn(0f, 1f)
        val b = timerBar ?: return
        (b.getChildAt(0).layoutParams as LinearLayout.LayoutParams).weight = f.coerceAtLeast(0.001f)
        (b.getChildAt(1).layoutParams as LinearLayout.LayoutParams).weight = (1f - f).coerceAtLeast(0.001f)
        b.requestLayout()
    }

    private fun statusBarPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    private var focus: android.media.AudioFocusRequest? = null

    /** Pauses the video playing behind the pause screen. */
    private fun muteBehind() {
        try {
            val am = getSystemService(android.media.AudioManager::class.java) ?: return
            val r = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build())
                .setOnAudioFocusChangeListener { }.build()
            am.requestAudioFocus(r); focus = r
        } catch (e: Exception) { }
    }

    private fun unmute() {
        try { focus?.let { getSystemService(android.media.AudioManager::class.java)?.abandonAudioFocusRequest(it) } } catch (e: Exception) { }
        focus = null
    }

    private fun hideTimer() {
        timerView?.let { try { wm?.removeView(it) } catch (e: Exception) { } }
        timerView = null; timerText = null; timerBar = null
    }

    // ---------- helpers ----------

    private fun overlayParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.OPAQUE
    ).apply {
        // Cover the whole screen, also behind the status bar and the camera hole.
        layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= 30)
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun addOverlay(root: View, pkg: String?, gate: Boolean): Boolean {
        if (!screenUsable()) { hideShield(); return false }
        val manager = wm ?: run { hideShield(); return false }
        root.setPadding(root.paddingLeft, root.paddingTop + statusBarPx(), root.paddingRight, root.paddingBottom)
        return try {
            // Swap in for the shield (or any previous overlay) in the same
            // main-thread turn: no input is dispatched in between.
            handler.removeCallbacks(shieldExpire)
            overlay?.let { old -> try { manager.removeView(old) } catch (e: Exception) { } }
            overlay = null
            manager.addView(root, overlayParams())
            overlay = root; overlayPkg = pkg; overlayIsGate = gate
            muteBehind()
            if (!gate) {
                // A locked screen is a signpost, not a room: it clears itself
                // so it can never become the thing trapping the user.
                handler.postDelayed({
                    if (overlay === root) {
                        hideOverlay()
                        performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    }
                }, 90_000)
            }
            true
        } catch (e: Exception) { false }
    }

    private fun hideOverlay() {
        handler.removeCallbacks(shieldExpire)
        overlay?.let { try { wm?.removeView(it) } catch (e: Exception) { } }
        overlay = null; overlayPkg = null; overlayIsGate = false
        unmute()
    }

    private fun fmtTime(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(hhmm)

    private fun appLabel(pkg: String): String = Stats.labelOf(this, pkg) ?: pkg

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        Store.markServiceOff(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (screenReceiverOn) {
            try { unregisterReceiver(screenReceiver) } catch (e: Exception) { }
            screenReceiverOn = false
        }
        if (instance === this) instance = null
        Store.markServiceOff(this)
        hideOverlay(); hideTimer()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
