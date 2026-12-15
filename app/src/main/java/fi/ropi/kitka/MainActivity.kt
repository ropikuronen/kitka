package fi.ropi.kitka

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.PorterDuff
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.LocalDate
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {

    companion object {
        const val APK_URL = "https://github.com/ropikuronen/kitka/releases/latest/download/finalapp-store.apk"
        const val TODAY = 0; const val HISTORY = 1; const val SCIENCE = 2; const val RULES = 3
        const val URGE = 4; const val CREATOR = 5; const val LEAGUE = 6
        val TAB_PAGES = intArrayOf(0, 1, 2, 3)
    }

    private lateinit var scroll: ScrollView
    private lateinit var col: LinearLayout
    private lateinit var overlayLayer: FrameLayout
    private val tabViews = ArrayList<Pair<ImageView, TextView>>()
    private val handler = Handler(Looper.getMainLooper())

    private var page = TODAY
    private var stats: Stats? = null
    private var board: League.Board? = null
    private var leagueBusy = false
    private var newPot = 5
    private var latestBuild: Int? = null
    private var tourStep = -1
    private val tourTargets = HashMap<String, View>()

    // Urge timer
    private var urgeState = 0 // 0 idle, 1 running, 2 done
    private var urgeLeft = 90

    // Rules: show all apps
    private var showAllApps = false
    private var appQuery = ""
    private var allApps: List<Pair<String, String>>? = null

    private val dayAbbr = DateTimeFormatter.ofPattern("EEE", EN)
    private val dayNum = DateTimeFormatter.ofPattern("d.M.", EN)
    private val headDate = DateTimeFormatter.ofPattern("EEE d MMM", EN)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        paintWindow()
        if (!Store.onboarded(this)) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }
        page = savedInstanceState?.getInt("page") ?: TODAY
        handleIntent(intent)

        val root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        val main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(32))
        }
        scroll = ScrollView(this).apply { addView(col) }
        main.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        main.addView(divider())
        main.addView(bottomNav())
        root.addView(main, FrameLayout.LayoutParams(MATCH, MATCH))
        overlayLayer = FrameLayout(this)
        root.addView(overlayLayer, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(root)
        if (!Store.tourDone(this)) tourStep = 0
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIntent(intent)
        if (::col.isInitialized) render()
    }

    private var brickWriteMode = false

    private fun handleIntent(i: Intent?) {
        when (i?.getStringExtra("open")) {
            "urge" -> page = URGE
            "proof" -> page = TODAY
        }
        if (i != null && (i.action == android.nfc.NfcAdapter.ACTION_NDEF_DISCOVERED ||
                i.action == android.nfc.NfcAdapter.ACTION_TECH_DISCOVERED ||
                i.action == android.nfc.NfcAdapter.ACTION_TAG_DISCOVERED)) {
            onNfcTag(i)
        }
    }

    /** A tag tap: pair it, write it, or toggle Brick mode. Only the paired tag counts. */
    private fun onNfcTag(i: Intent) {
        @Suppress("DEPRECATION")
        val tag = i.getParcelableExtra<android.nfc.Tag>(android.nfc.NfcAdapter.EXTRA_TAG) ?: return
        val uid = tag.id.joinToString("") { "%02x".format(it) }
        if (brickWriteMode) {
            brickWriteMode = false
            val ok = try {
                val record = android.nfc.NdefRecord.createUri("finalapp://brick")
                val msg = android.nfc.NdefMessage(arrayOf(record))
                val ndef = android.nfc.tech.Ndef.get(tag)
                if (ndef != null) {
                    ndef.connect(); ndef.writeNdefMessage(msg); ndef.close(); true
                } else {
                    val format = android.nfc.tech.NdefFormatable.get(tag)
                    if (format != null) { format.connect(); format.format(msg); format.close(); true } else false
                }
            } catch (e: Exception) { false }
            if (ok) {
                Store.setBrickTag(this, uid)
                toast("Tag paired. Tap it to lock, tap again to unlock.")
            } else toast("Could not write that tag. Try another one.")
            page = RULES; render(); return
        }
        val paired = Store.brickTag(this)
        if (paired.isEmpty()) {
            Store.setBrickTag(this, uid)
            toast("Tag paired. Tap it to lock, tap again to unlock.")
        } else if (uid != paired) {
            toast("That is not your paired tag.")
        } else {
            val on = !Store.brickOn(this)
            Store.setBrick(this, on)
            toast(if (on) "Brick mode on. Your apps are locked." else "Brick mode off. Unlocked.")
        }
        page = RULES
        if (::col.isInitialized) render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("page", page)
    }

    override fun onPause() {
        super.onPause()
        try { android.nfc.NfcAdapter.getDefaultAdapter(this)?.disableForegroundDispatch(this) } catch (e: Exception) { }
    }

    override fun onResume() {
        super.onResume()
        if (brickWriteMode) {
            try {
                val pi = android.app.PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    android.app.PendingIntent.FLAG_MUTABLE)
                android.nfc.NfcAdapter.getDefaultAdapter(this)?.enableForegroundDispatch(this, pi, null, null)
            } catch (e: Exception) { }
        }
        if (!::col.isInitialized) return
        Proof.schedule(this)
        Thread { Backup.daily(this) }.start()
        render()
        if (allApps == null) Thread {
            val a = Perms.installedApps(this)
            runOnUiThread { if (!isFinishing) { allApps = a; if (page == RULES && showAllApps) render() } }
        }.start()
        Thread {
            val s = Stats.compute(this)
            runOnUiThread { if (!isFinishing) { stats = s; render() } }
            val b = League.sync(this)
            runOnUiThread { if (!isFinishing) { board = b; if (page == TODAY || page == LEAGUE) render() } }
        }.start()
        checkUpdate()
    }

    // ---------- navigation ----------

    private fun bottomNav(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Pal.BG)
            setPadding(0, dp(8), 0, dp(10))
        }
        val items = listOf(R.drawable.tab_today to "Today", R.drawable.tab_history to "History",
            R.drawable.tab_science to "Science", R.drawable.tab_rules to "Rules")
        tabViews.clear()
        for ((i, item) in items.withIndex()) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(4))
                isClickable = true
                setOnClickListener { endTour(); open(TAB_PAGES[i]) }
            }
            val icon = ImageView(this).apply { setImageResource(item.first) }
            cell.addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
            val label = tv(item.second, 12f, Pal.DIM, Fonts.MED).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0) }
            cell.addView(label)
            bar.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
            tabViews.add(icon to label)
            tourTargets["tab${TAB_PAGES[i]}"] = cell
        }
        return bar
    }

    private fun open(p: Int) {
        page = p
        render()
        scroll.scrollTo(0, 0)
    }

    private fun render() {
        for ((i, t) in tabViews.withIndex()) {
            val c = if (TAB_PAGES[i] == page) Pal.INK else Pal.DIM
            t.first.setColorFilter(c, PorterDuff.Mode.SRC_IN)
            t.second.setTextColor(c)
        }
        col.removeAllViews()
        tourTargets.keys.removeAll { !it.startsWith("tab") }
        val s = stats
        when (page) {
            TODAY -> if (s != null) renderToday(s) else header()
            HISTORY -> if (s != null) renderHistory(s) else header()
            SCIENCE -> if (s != null) renderScience(s) else header()
            RULES -> renderRules()
            URGE -> renderUrge()
            CREATOR -> renderCreator()
            LEAGUE -> renderLeague()
        }
        renderTour()
    }

    private fun header() {
        val h = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, 0) }
        h.addView(caps("FinalApp", Pal.INK).apply { letterSpacing = 0.25f }, LinearLayout.LayoutParams(0, WRAP, 1f))
        h.addView(tv(LocalDate.now().format(headDate), 12f, Pal.MUTED))
        col.addView(h)
    }

    private fun pageTitle(t: String) = col.addView(big(t).apply { setPadding(0, dp(16), 0, 0) })

    private fun backTo(target: Int, label: String) {
        col.addView(tv("‹  $label", 15f, Pal.MUTED).apply {
            setPadding(0, dp(14), dp(20), dp(6))
            isClickable = true
            setOnClickListener { open(target) }
        }, LinearLayout.LayoutParams(WRAP, WRAP))
    }

    // ---------- Today ----------

    private fun renderToday(s: Stats) {
        header()
        setupCard()
        latestBuild?.let { updateCard(it) }

        val t = s.today
        val a = card(top = 16)
        a.addView(tv("Today", 13f, Pal.MUTED, Fonts.MED))
        if (Perms.usage(this)) {
            a.addView(big(fmtMin(t.totalMin), 54f))
            a.addView(bar(t.totalMin.toFloat() / s.limit, 6).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12) })
            val over = t.totalMin - s.limit
            a.addView(tv(if (over > 0) "$over min over your ${s.limit} min limit." else "${-over} min left of your ${s.limit} min limit.", 14f, Pal.SOFT).apply { setPadding(0, dp(8), 0, 0) })
            if (s.phoneTodayMin >= 0) {
                a.addView(divider())
                a.addView(kv("Whole phone today", fmtMin(s.phoneTodayMin)))
                a.addView(kv("Your chosen apps", fmtMin(t.totalMin)))
                a.addView(kv("Everything else", fmtMin((s.phoneTodayMin - t.totalMin).coerceAtLeast(0))))
                a.addView(small("If \"everything else\" grows while your apps shrink, the scrolling moved, it didn't stop."))
            }
        } else a.addView(body("Allow usage access to see your minutes."))
        a.addView(divider().apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(14) })
        a.addView(row(metric("${t.count(Ev.SCROLL)}", "videos today"), metric("${t.count(Ev.CLOSE)} / ${t.gates}", "pauses closed")).apply { setPadding(0, dp(12), 0, 0) })
        a.addView(small("Counted from swipes. In Reels, TikTok and Shorts one swipe is one video."))
        col.addView(a); tourTargets["A"] = a

        // Urge entry
        val u = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(Pal.INK, dpf(18f))
            isClickable = true
            setOnClickListener { endTour(); open(URGE) }
        }
        val circle = FrameLayout(this).apply { background = rounded(Pal.BG, dpf(22f)) }
        circle.addView(ImageView(this).apply { setImageResource(R.drawable.ic_wave) }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        u.addView(circle, LinearLayout.LayoutParams(dp(44), dp(44)))
        val ut = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0) }
        ut.addView(tv("Want to scroll right now?", 18f, Pal.BG, Fonts.BOLD))
        ut.addView(tv("Tap here when the urge hits.", 14f, Color.rgb(68, 68, 68)))
        u.addView(ut, LinearLayout.LayoutParams(0, WRAP, 1f))
        u.addView(tv("›", 26f, Pal.BG, Fonts.BOLD))
        col.addView(u, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        tourTargets["U"] = u

        // From the creator
        val c = card().apply { background = rounded(Pal.CARD, dpf(18f), Color.rgb(51, 51, 51), dp(1)); isClickable = true; setOnClickListener { endTour(); open(CREATOR) } }
        c.addView(caps("From the creator"))
        c.addView(tv("It's okay to feel uncomfortable. It's just a feeling. It will not harm you. Unmask it.", 18f, Pal.INK, Fonts.MED).apply { setPadding(0, dp(6), 0, 0) })
        c.addView(tv("Read all advice", 14f, Pal.SOFT).apply { paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG; setPadding(0, dp(8), 0, 0) })
        col.addView(c); tourTargets["C"] = c

        // Hourglass
        if (s.avg7 >= 1f) {
            val h = card()
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            r.addView(Hourglass(this), LinearLayout.LayoutParams(dp(58), dp(88)))
            val ht = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), 0, 0, 0) }
            ht.addView(big(String.format(EN, "%.1f years", s.yearsBy80), 36f))
            ht.addView(tv("of waking life over 80 years, at your current pace.", 14f, Pal.SOFT).apply { setPadding(0, dp(4), 0, 0) })
            ht.addView(tv(String.format(EN, "Based on %d min a day, your average over the last %d days.", Math.round(if (s.paceDays > 0) s.pace else s.avg7), if (s.paceDays > 0) s.paceDays else 7), 12f, Pal.MUTED).apply { setPadding(0, dp(6), 0, 0) })
            r.addView(ht, LinearLayout.LayoutParams(0, WRAP, 1f))
            h.addView(r)
            col.addView(h); tourTargets["B"] = h
        }

        // This week
        val w = card()
        w.addView(tv("This week", 13f, Pal.MUTED, Fonts.MED))
        val won = s.wonBackMin
        val wonText = when { won == null -> "–"; won >= 0 -> "+${fmtMin(won)}"; else -> "−${fmtMin(-won)}" }
        val rate = if (s.weekGates > 0) "${s.weekClosed * 100 / s.weekGates} %" else "–"
        w.addView(row(metric(wonText, "won back"), metric(rate, "pauses closed")).apply { setPadding(0, dp(8), 0, 0) })
        if (won == null) w.addView(small("Shown after your first full day with FinalApp."))
        col.addView(w); tourTargets["W"] = w

        // Bank mode: bank apps block sideloaded apps that have Accessibility on.
        val bankIntent = packageManager.getLaunchIntentForPackage("com.danskebank.mobilebank3.fi")
        if (bankIntent != null && Perms.accessibility(this)) {
            val bc = card()
            bc.addView(tv("Your bank", 13f, Pal.MUTED, Fonts.MED))
            if (BankAuto.hasGrant(this)) {
                bc.addView(small("Danske Bank will not open while FinalApp's Accessibility is on. This turns the pause off and opens your bank. The pause turns itself back on about 15 seconds after you leave the bank app."))
            } else {
                bc.addView(small("Danske Bank will not open while FinalApp's Accessibility is on. This turns the pause off and opens your bank. Turn the pause back on here afterwards.\n\nAutomatic return is off. Grant it once from a computer:\n" + BankAuto.ADB_COMMAND))
                bc.addView(button("Copy the adb command", primary = false) {
                    Perms.copy(this, BankAuto.ADB_COMMAND)
                    toast("Copied.")
                })
            }
            bc.addView(button("Turn off pause and open Danske Bank", primary = false) {
                if (BankAuto.hasGrant(this)) BankWatchService.start(this)
                KitkaService.disableForBank()
                window.decorView.postDelayed({
                    try { startActivity(bankIntent) } catch (e: Exception) { toast("Could not open Danske Bank.") }
                }, 900)
            })
            col.addView(bc)
        }

        // Daily Proof
        val pc = card()
        pc.addView(caps("Daily Proof · 21:00"))
        pc.addView(tv(Proof.message(this, s), 15f, Pal.INK).apply {
            setLineSpacing(0f, 1.35f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(Pal.BG, dpf(12f))
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        val phone = Store.friendPhone(this)
        pc.addView(kv("Sent to", if (phone.isEmpty()) "You only" else "You + $phone"))
        if (phone.isNotEmpty()) pc.addView(kv("Stake", "${Store.stake(this)} €"))
        Store.proofPending(this)?.let { pend ->
            val parts = ArrayList<String>()
            if (pend.first != phone) parts.add(if (pend.first.isEmpty()) "remove friend" else "friend → ${pend.first}")
            if (pend.second != Store.stake(this)) parts.add("stake → ${pend.second} €")
            if (parts.isNotEmpty()) pc.addView(small("Waiting change: ${parts.joinToString(", ")}, in ${fmtLeft(pend.third)}."))
            pc.addView(underlineLink("Cancel the change") { Store.cancelProofPending(this); render() })
        }
        pc.addView(small(if (phone.isEmpty()) "At 21:00 you get it as a notification." else "At 21:00 you get a notification. Tap it and the message opens to your friend, ready. You press Send."))
        pc.addView(button(if (phone.isEmpty()) "Share it now" else "Send it to them now", primary = phone.isNotEmpty()) {
            try { startActivity(Proof.sendIntent(this, Proof.message(this, s))) } catch (e: Exception) { toast("No app to send it with.") }
        })
        pc.addView(underlineLink(if (phone.isEmpty()) "Add one friend" else "Edit friend or stake") { editProof() })
        col.addView(pc); tourTargets["P"] = pc

        val lc = card().apply { isClickable = true; setOnClickListener { endTour(); open(LEAGUE) } }
        val lr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val lt = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lt.addView(tv("League", 17f, Pal.INK, Fonts.BOLD))
        lt.addView(tv(if (League.code(this).isEmpty()) "Compete with friends. Least scrolling wins." else "See this month's leaderboard.", 14f, Pal.MUTED).apply { setPadding(0, dp(4), 0, 0) })
        lr.addView(lt, LinearLayout.LayoutParams(0, WRAP, 1f))
        lr.addView(tv("›", 26f, Pal.SOFT))
        lc.addView(lr)
        col.addView(lc)


        // By app
        val apps = (t.minutes.filterValues { it >= 60_000 }.keys + t.counts.keys).distinct().sortedByDescending { t.minutes[it] ?: 0L }
        if (apps.isNotEmpty()) {
            val b = card()
            b.addView(tv("By app", 13f, Pal.MUTED, Fonts.MED))
            val maxMs = apps.maxOf { t.minutes[it] ?: 0L }.coerceAtLeast(1L)
            for (p in apps) {
                val ms = t.minutes[p] ?: 0L
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, dp(8)) }
                r.addView(tv(s.labels[p] ?: p, 15f), LinearLayout.LayoutParams(0, WRAP, 1f))
                r.addView(tv(fmtMin(ms / 60_000), 15f, Pal.MUTED))
                b.addView(r)
                b.addView(bar(ms.toFloat() / maxMs))
            }
            col.addView(b)
        }
    }

    private fun setupCard() {
        val missing = ArrayList<Pair<String, () -> Unit>>()
        if (!Perms.accessibility(this)) missing.add("Turn on the pause (Accessibility)" to { Perms.openAccessibility(this) })
        if (!Perms.usage(this)) missing.add("Allow usage access" to { Perms.openUsage(this) })
        if (missing.isEmpty()) return
        val c = card(top = 16).apply { background = rounded(Pal.CARD, dpf(18f), Pal.INK, dp(1)) }
        c.addView(tv("The pause is not running", 17f, Pal.INK, Fonts.BOLD))
        c.addView(small("If it was switched off, your Daily Proof shows it."))
        for ((label, act) in missing) c.addView(button(label, primary = true) { act() })
        c.addView(underlineLink("Says \"Restricted setting\"? Open App info") { Perms.openAppInfo(this) })
        col.addView(c)
    }

    private fun updateCard(latest: Int) {
        val c = card(top = 16)
        c.addView(tv("New update available", 17f, Pal.INK, Fonts.BOLD))
        c.addView(button("Update", primary = true) { Perms.openUrl(this, APK_URL) })
        col.addView(c)
    }

    // ---------- History ----------

    private fun renderHistory(s: Stats) {
        header()
        pageTitle("History")
        val t = s.today
        col.addView(card(top = 16).apply {
            addView(row(metric("${t.count(Ev.ATTEMPT)}", "Opens today"), metric("${t.count(Ev.CLOSE)}", "Closed"), metric("${t.count(Ev.SCROLL)}", "Videos")))
        })

        col.addView(label("Minutes per day"))
        val week = s.days.take(7).reversed()
        col.addView(card(top = 0).apply {
            addView(BarChart(this@MainActivity).apply {
                values = week.map { it.totalMin.toFloat() }
                labelsTop = week.map { it.date.format(dayAbbr) }
                labelsBottom = week.map { it.date.format(dayNum) }
                highlight = week.size - 1
                average = s.avg7
                averageLabel = "avg ${Math.round(s.avg7)}"
            })
        })

        // Whole phone: its own category, apart from the chosen apps above.
        val todayDate = LocalDate.now()
        fun dayChart(hist: Map<LocalDate, Long>, n: Int): BarChart {
            val days = (n - 1 downTo 0).map { todayDate.minusDays(it.toLong()) }
            val complete = days.dropLast(1).mapNotNull { hist[it] }
            val avg = if (complete.isNotEmpty()) complete.sum() / complete.size.toFloat() else null
            fun compact(min: Long) = if (min < 60) "$min min" else "${min / 60}h ${min % 60}m"
            return BarChart(this).apply {
                values = days.map { (hist[it] ?: 0L).toFloat() }
                labelsTop = days.mapIndexed { i, d -> if (n <= 14 && i % 2 == 1) d.format(dayAbbr) else "" }
                labelsBottom = days.mapIndexed { i, d ->
                    when {
                        n <= 14 && i % 2 == 1 -> d.format(dayNum)
                        n > 14 && i % 7 == 6 -> d.format(dayNum)  // weekly, ending today
                        else -> ""
                    }
                }
                missing = days.indices.filter { hist[days[it]] == null }.toSet()
                highlight = n - 1
                showValues = false
                average = avg
                averageLabel = if (avg != null) "avg ${compact(Math.round(avg).toLong())}" else ""
                valueText = { compact(Math.round(it).toLong()) }
            }
        }
        if (s.phoneHistory.isNotEmpty()) {
            col.addView(label("Whole phone per day"))
            col.addView(card(top = 0).apply {
                addView(dayChart(s.phoneHistory, 14))
                addView(small("Every app on the phone, saved day by day. Its own category, apart from your chosen apps."))
            })
            col.addView(label("Everything else per day"))
            col.addView(card(top = 0).apply {
                addView(dayChart(s.otherHistory, 14))
                if (s.otherTop7.isNotEmpty()) {
                    addView(divider().apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) })
                    addView(tv("Where the rest goes (last 7 days)", 13f, Pal.MUTED).apply { setPadding(0, dp(10), 0, dp(2)) })
                    val maxOther = s.otherTop7.maxOf { it.second }.coerceAtLeast(1L)
                    for ((p, v) in s.otherTop7.take(6)) {
                        val r = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, dp(8)) }
                        r.addView(tv(Stats.labelOf(this@MainActivity, p) ?: p, 15f), LinearLayout.LayoutParams(0, WRAP, 1f))
                        r.addView(tv(fmtMin(v), 15f, Pal.MUTED))
                        addView(r)
                        addView(bar(v.toFloat() / maxOther))
                    }
                }
                addView(small("Whole phone minus your chosen apps. If this grows while your apps shrink, the scrolling moved, it didn't stop."))
            })
        }

        if (s.history.size >= 8) {
            col.addView(label("Your chosen apps, 28 days"))
            col.addView(card(top = 0).apply {
                addView(dayChart(s.history, 28))
                addView(small("Minutes per day in your chosen apps. The dashed line is the average."))
            })
        }

        // Pauses closed, week by week.
        val counts28 = Db.get(this).counts(todayDate.minusDays(27))
        val closeWeeks = (3 downTo 0).map { w ->
            val from = todayDate.minusDays((w * 7 + 6).toLong())
            var close = 0; var cont = 0
            for (i in 0..6) {
                val c = counts28[from.plusDays(i.toLong()).toString()] ?: continue
                for ((_, types) in c) { close += types[Ev.CLOSE] ?: 0; cont += types[Ev.CONTINUE] ?: 0 }
            }
            from to if (close + cont > 0) close * 100f / (close + cont) else null
        }
        if (closeWeeks.any { it.second != null }) {
            col.addView(label("Pauses closed"))
            col.addView(card(top = 0).apply {
                addView(BarChart(this@MainActivity).apply {
                    values = closeWeeks.map { it.second ?: 0f }
                    labelsTop = closeWeeks.map { "" }
                    labelsBottom = closeWeeks.map { it.first.format(weekFmt) }
                    missing = closeWeeks.indices.filter { closeWeeks[it].second == null }.toSet()
                    highlight = closeWeeks.size - 1
                    fixedMax = 100f
                    valueText = { "${Math.round(it)} %" }
                })
                addView(small("How often you closed the pause instead of opening anyway, week by week."))
            })
        }

        col.addView(label("Videos per day"))
        col.addView(card(top = 0).apply {
            addView(BarChart(this@MainActivity).apply {
                values = week.map { it.count(Ev.SCROLL).toFloat() }
                labelsTop = week.map { it.date.format(dayAbbr) }
                labelsBottom = week.map { it.date.format(dayNum) }
                highlight = week.size - 1
            })
            val byApp = t.counts.mapValues { it.value[Ev.SCROLL] ?: 0 }.filterValues { it > 0 }.toList().sortedByDescending { it.second }
            if (byApp.isNotEmpty()) {
                addView(divider().apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) })
                for ((p, n) in byApp) addView(kv(s.labels[p] ?: p, "$n videos today"))
            }
            addView(small("Counted from swipes while you scroll. Only after Open anyway."))
        })

        col.addView(label("When you scroll (last 7 days)"))
        val hc = card(top = 0)
        val maxH = (s.hours.maxOrNull() ?: 0L).coerceAtLeast(1L)
        val hours = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        for (h in 0 until 24) {
            val v = s.hours[h]
            val cell = FrameLayout(this)
            val barV = View(this).apply { background = rounded(if (v * 4 >= maxH * 3) Pal.INK else Pal.DIM, dpf(2f)) }
            cell.addView(barV, FrameLayout.LayoutParams(MATCH, (dp(80) * v / maxH).toInt().coerceAtLeast(dp(3)), Gravity.BOTTOM))
            hours.addView(cell, LinearLayout.LayoutParams(0, dp(80), 1f).apply { leftMargin = dp(1); rightMargin = dp(1) })
        }
        hc.addView(hours)
        hc.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for (l in listOf("00", "06", "12", "18", "24")) addView(tv(l, 11f, Pal.MUTED).apply { gravity = if (l == "24") Gravity.END else Gravity.START }, LinearLayout.LayoutParams(0, WRAP, 1f))
            setPadding(0, dp(6), 0, 0)
        })
        val worst = (0 until 24).maxByOrNull { s.hours[it] } ?: 0
        if (s.hours[worst] > 0) hc.addView(small("Your worst hour: ${String.format(EN, "%02d", worst)} to ${String.format(EN, "%02d", (worst + 1) % 24)}."))
        col.addView(hc)

        val wk = weeks(s).takeLast(8)
        if (wk.size >= 2) {
            col.addView(label("Weeks"))
            col.addView(card(top = 0).apply {
                addView(BarChart(this@MainActivity).apply {
                    values = wk.map { it.second }
                    labelsTop = wk.map { "" }
                    labelsBottom = wk.map { it.first.format(weekFmt) }
                    highlight = wk.size - 1
                })
                addView(small("Average minutes per day, week by week."))
            })
        }

        val apps = Db.get(this).appsByDay()
        if (apps.isNotEmpty()) {
            val today = LocalDate.now()
            val perWeek = java.util.TreeMap<LocalDate, HashMap<String, Long>>()
            for ((d, m) in apps) {
                val day = runCatching { LocalDate.parse(d) }.getOrNull() ?: continue
                val w = perWeek.getOrPut(day.with(java.time.DayOfWeek.MONDAY)) { HashMap() }
                for ((p, v) in m) w[p] = (w[p] ?: 0L) + v
            }
            col.addView(label("Apps, week by week"))
            col.addView(card(top = 0).apply {
                for ((i, e) in perWeek.entries.reversed().take(6).withIndex()) {
                    if (i > 0) addView(divider())
                    addView(tv("Week of ${e.key.format(weekFmt)}" + if (e.key == today.with(java.time.DayOfWeek.MONDAY)) " (now)" else "", 13f, Pal.MUTED).apply { setPadding(0, dp(10), 0, dp(2)) })
                    for ((p, v) in e.value.toList().sortedByDescending { it.second }.take(3)) addView(kv(s.labels[p] ?: Stats.labelOf(this@MainActivity, p) ?: p, fmtMin(v)))
                }
            })
        }
        val months = History.monthTotals(this).toSortedMap()
        if (months.isNotEmpty()) {
            col.addView(label("Months"))
            col.addView(card(top = 0).apply {
                for ((i, e) in months.entries.reversed().withIndex()) {
                    if (i > 0) addView(divider())
                    val days = if (e.key.month == LocalDate.now().month && e.key.year == LocalDate.now().year) LocalDate.now().dayOfMonth else e.key.lengthOfMonth()
                    addView(kv(e.key.format(DateTimeFormatter.ofPattern("MMMM yyyy", EN)), "${fmtMin(e.value)} · ${e.value / days.coerceAtLeast(1)} min/day"))
                }
                addView(small("From Android's monthly totals for your chosen apps."))
            })
        }
        if (History.oldest(this).isNotEmpty()) col.addView(small("Day by day from ${History.oldest(this)}. Older weeks and months come from Android's totals. Every new day is saved for good."))

        val now = LocalDate.now()
        col.addView(label(now.month.getDisplayName(java.time.format.TextStyle.FULL, EN)))
        val cal = card(top = 0, pad = 14)
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (d in listOf("M", "T", "W", "T", "F", "S", "S")) head.addView(tv(d, 11f, Pal.DIM).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, WRAP, 1f))
        cal.addView(head)
        val first = now.withDayOfMonth(1)
        val offset = first.dayOfWeek.value - 1
        val days = now.lengthOfMonth()
        val info = small("Lighter = more scrolling. Tap a day.")
        var cell = 0
        var r: LinearLayout? = null
        val total = ((offset + days + 6) / 7) * 7
        while (cell < total) {
            if (cell % 7 == 0) { r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, 0) }; cal.addView(r) }
            val dayN = cell - offset + 1
            val v: View = if (dayN in 1..days) {
                val date = first.withDayOfMonth(dayN)
                val m = s.history[date]
                val bg = when { date.isAfter(now) || m == null -> Color.rgb(17, 17, 17); m < 40 -> Color.rgb(31, 31, 31); m < 90 -> Pal.DIM; m < 140 -> Pal.MUTED; else -> Pal.INK }
                tv("$dayN", 12f, if (m != null && m >= 140) Pal.BG else if (date.isAfter(now)) Pal.DIM else Pal.SOFT).apply {
                    gravity = Gravity.CENTER
                    background = if (date == now) rounded(bg, dpf(6f), Pal.INK, dp(2)) else rounded(bg, dpf(6f))
                    isClickable = true
                    setOnClickListener { info.text = "${date.format(DateTimeFormatter.ofPattern("EEE d MMM", EN))}: " + (if (m != null) fmtMin(m) else "no data") }
                }
            } else View(this)
            r!!.addView(v, LinearLayout.LayoutParams(0, dp(36), 1f).apply { leftMargin = dp(3); rightMargin = dp(3) })
            cell++
        }
        cal.addView(info)
        col.addView(cal)
    }


    /**
     * Weeks, newest last: (start, avg min/day, days with daily data; 0 = from Android's weekly total).
     * Daily data is exact. Older weeks come from Android's weekly totals, which start on Android's own day.
     */
    private fun weeks(s: Stats): List<Triple<LocalDate, Float, Int>> {
        val today = LocalDate.now()
        val byWeek = java.util.TreeMap<LocalDate, MutableList<Long>>()
        for ((d, m) in s.history) {
            if (!d.isBefore(today)) continue
            byWeek.getOrPut(d.with(java.time.DayOfWeek.MONDAY)) { ArrayList() }.add(m)
        }
        val out = java.util.TreeMap<LocalDate, Triple<LocalDate, Float, Int>>()
        for ((k, v) in byWeek) out[k] = Triple(k, v.sum() / v.size.toFloat(), v.size)
        val firstDaily = s.history.keys.minOrNull()
        for ((start, total) in History.weekTotals(this)) {
            // Only weeks that end before the daily data starts, so nothing is counted twice.
            if (firstDaily != null && !start.plusDays(6).isBefore(firstDaily)) continue
            out[start] = Triple(start, total / 7f, 0)
        }
        return out.values.toList()
    }

    private val weekFmt = DateTimeFormatter.ofPattern("d MMM", EN)

    // ---------- Science ----------

    private fun renderScience(s: Stats, inRules: Boolean = false) {
        if (inRules) col.addView(big("The science").apply { setPadding(0, dp(36), 0, 0) })
        else { header(); pageTitle("Science") }
        val e = card(top = 16)
        e.addView(tv("Your 7-day test", 13f, Pal.MUTED, Fonts.MED))
        val b = s.beforeAvg; val a = s.afterAvg
        if (b != null && a != null && b > 0f) {
            val change = Math.round((a - b) / b * 100)
            e.addView(big(if (change <= 0) "−${-change} %" else "+$change %", 54f))
            e.addView(tv("${Math.round(b)} → ${Math.round(a)} min a day", 14f, Pal.SOFT))
        } else {
            e.addView(big("Collecting", 34f))
            e.addView(tv(if (b != null) "Before: ${Math.round(b)} min a day" else "Your before number is saved on day 1.", 14f, Pal.SOFT))
        }
        val days = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(14), 0, 0) }
        for (i in 0 until 7) days.addView(View(this).apply { background = rounded(if (i < s.afterDays) Pal.INK else Pal.LINE, dpf(3f)) },
            LinearLayout.LayoutParams(0, dp(6), 1f).apply { if (i > 0) leftMargin = dp(4) })
        e.addView(days)
        e.addView(small(if (s.afterDays >= 7) "${s.afterDays} days with FinalApp. A test on one person: it tells you about you." else "Day ${s.afterDays} of 7."))
        col.addView(e)

        val wk = weeks(s)
        if (wk.isNotEmpty()) {
            col.addView(label("Week by week"))
            val wc = card(top = 0)
            val first = wk.first().second
            val sinceDay = if (s.since > 0) java.time.Instant.ofEpochMilli(s.since).atZone(java.time.ZoneId.systemDefault()).toLocalDate() else null
            for ((i, w) in wk.reversed().withIndex()) {
                if (i > 0) wc.addView(divider())
                val (mon, avg, n) = w
                val before = sinceDay != null && mon.plusDays(6).isBefore(sinceDay)
                val change = if (first > 0f && w != wk.first()) Math.round((avg - first) / first * 100) else null
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, dp(10)) }
                val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                t.addView(tv("Week of ${mon.format(weekFmt)}", 15f, Pal.INK, Fonts.MED))
                t.addView(tv((if (before) "Before FinalApp" else "With FinalApp") + when { n == 0 -> " · Android weekly total"; n < 7 -> " · $n days"; else -> "" }, 12f, Pal.MUTED))
                r.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
                val v = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
                v.addView(tv("${Math.round(avg)} min/day", 15f, Pal.INK, Fonts.MED))
                if (change != null) v.addView(tv(if (change <= 0) "−${-change} %" else "+$change %", 12f, Pal.SOFT))
                r.addView(v)
                wc.addView(r)
            }
            wc.addView(small("Compared with your first saved week."))
            col.addView(wc)
        }

        val p = card().apply { background = rounded(Pal.INK, dpf(18f)) }
        p.addView(caps("Our promise", Pal.BG))
        p.addView(tv("Do exactly what FinalApp says for 7 days. If your scrolling doesn't drop, delete it and call the science useless.", 17f, Pal.BG, Fonts.MED).apply { setPadding(0, dp(8), 0, 0) })
        col.addView(p)

        col.addView(label("Why every rule is here"))
        col.addView(studyList(Content.WHY_IT_WORKS))
    }

    private fun studyList(list: List<Content.Study>): LinearLayout {
        val c = card(top = 0, pad = 0)
        for ((i, st) in list.withIndex()) {
            if (i > 0) c.addView(divider())
            c.addView(expandable(st.title, st.number, st.text, st.cite, st.url) { Perms.openUrl(this, it) })
        }
        return c
    }

    // ---------- Rules ----------

    /**
     * Brick mode: a physical NFC tag is the key. Tap to lock the chosen apps
     * with no way through, tap again to unlock. Device admin stops the app
     * being uninstalled on impulse. A lost tag can be bypassed only after a
     * one-hour delay.
     */
    private fun brickCard() {
        col.addView(label("Brick mode"))
        val c = card(top = 0)
        val on = Store.brickOn(this)
        val paired = Store.brickTag(this).isNotEmpty()
        val nfc = android.nfc.NfcAdapter.getDefaultAdapter(this)
        c.addView(tv(when {
            nfc == null -> "This phone has no NFC."
            on -> "Brick mode is ON. Your apps are locked."
            paired -> "Brick mode is off. Tap your tag to lock."
            else -> "Pair an NFC tag to use Brick mode."
        }, 17f, Pal.INK, Fonts.BOLD))
        c.addView(tv("Tap the tag to lock your chosen apps completely. There is no Continue button. Only tapping the same tag again unlocks them, so leave the tag somewhere you have to walk to.",
            14f, Pal.MUTED).apply { setPadding(0, dp(8), 0, 0) })
        if (nfc != null && !nfc.isEnabled) {
            c.addView(tv("NFC is turned off in Settings. Turn it on to use the tag.", 14f, Pal.MUTED).apply { setPadding(0, dp(8), 0, 0) })
        }
        if (nfc != null) {
            c.addView(button(if (brickWriteMode) "Now tap the tag to your phone…" else if (paired) "Pair a different tag" else "Pair a tag", primary = !paired) {
                brickWriteMode = true
                toast("Tap the tag to the back of your phone.")
                render()
                // Foreground dispatch is armed in onResume; re-arm right away too.
                try {
                    val pi = android.app.PendingIntent.getActivity(
                        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        android.app.PendingIntent.FLAG_MUTABLE)
                    nfc.enableForegroundDispatch(this, pi, null, null)
                } catch (e: Exception) { }
            }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(16) })
        }
        if (on) {
            val unlockAt = Store.brickUnlockAt(this)
            if (unlockAt > System.currentTimeMillis()) {
                val mins = ((unlockAt - System.currentTimeMillis()) / 60_000).toInt() + 1
                c.addView(tv("Emergency unlock in about $mins min.", 14f, Pal.MUTED).apply { setPadding(0, dp(16), 0, 0) })
            } else {
                c.addView(button("Tag lost? Emergency unlock in 1 hour", primary = false) {
                    Store.requestBrickUnlock(this, 60 * 60_000L)
                    toast("Emergency unlock starts in 1 hour.")
                    render()
                }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12) })
            }
        }
        col.addView(c)
    }

    /**
     * Night mode: during the night window only calls, messages, WhatsApp and
     * the alarm clock work. Everything else is locked, browsers and Settings
     * included. While it is locking, the settings cannot be changed here;
     * an emergency unlock takes effect after one hour.
     */
    private fun nightCard() {
        col.addView(label("Night mode"))
        val c = card(top = 0)
        val enabled = Store.nightEnabled(this)
        val active = Store.nightActive(this)
        val start = Store.nightStartMin(this); val end = Store.nightEndMin(this)
        fun hhmm(m: Int) = String.format(EN, "%02d:%02d", m / 60, m % 60)
        c.addView(tv(when {
            active -> "Night mode is ON until ${hhmm(end)}."
            enabled -> "Night mode ${hhmm(start)} to ${hhmm(end)}."
            else -> "Night mode is off."
        }, 17f, Pal.INK, Fonts.BOLD))
        c.addView(tv("At night only calls, messages, WhatsApp and the alarm clock work. Everything else is locked, browsers and Settings included. There is no Continue button.",
            14f, Pal.MUTED).apply { setPadding(0, dp(8), 0, 0) })
        if (active) {
            val unlockAt = Store.nightUnlockAt(this)
            if (unlockAt > System.currentTimeMillis()) {
                val mins = ((unlockAt - System.currentTimeMillis()) / 60_000).toInt() + 1
                c.addView(tv("Emergency unlock in about $mins min.", 14f, Pal.MUTED).apply { setPadding(0, dp(16), 0, 0) })
            } else {
                c.addView(button("Emergency unlock in 1 hour", primary = false) {
                    Store.requestNightUnlock(this, 60 * 60_000L)
                    toast("Emergency unlock starts in 1 hour.")
                    render()
                }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(16) })
            }
            c.addView(tv("Times and on/off can be changed in the daytime.", 14f, Pal.MUTED).apply { setPadding(0, dp(12), 0, 0) })
        } else {
            c.addView(button(if (enabled) "Turn off night mode" else "Turn on night mode", primary = !enabled) {
                Store.setNightEnabled(this, !enabled)
                render()
            }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(16) })
            c.addView(button("Starts ${hhmm(start)}", primary = false) {
                android.app.TimePickerDialog(this, android.R.style.Theme_DeviceDefault_Dialog_Alert,
                    { _, h, m -> Store.setNightTimes(this, h * 60 + m, end); render() },
                    start / 60, start % 60, true).show()
            }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12) })
            c.addView(button("Ends ${hhmm(end)}", primary = false) {
                android.app.TimePickerDialog(this, android.R.style.Theme_DeviceDefault_Dialog_Alert,
                    { _, h, m -> Store.setNightTimes(this, start, h * 60 + m); render() },
                    end / 60, end % 60, true).show()
            }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12) })
        }
        col.addView(c)
    }

    /**
     * Uninstall protection: device admin with no policies. Android will not
     * uninstall FinalApp while it is active, the uninstall confirmation is
     * blocked, and the always-on Settings guard blocks the screens that
     * could deactivate it, turn off Accessibility or uninstall FinalApp.
     * At night Settings itself is locked by night mode.
     */
    private fun uninstallCard() {
        col.addView(label("Uninstall protection"))
        val c = card(top = 0)
        val dpm = getSystemService(android.app.admin.DevicePolicyManager::class.java)
        val admin = android.content.ComponentName(this, AdminReceiver::class.java)
        val adminOn = dpm?.isAdminActive(admin) == true
        c.addView(tv(if (adminOn) "Uninstall protection is on."
            else "Uninstall protection is off.", 17f, Pal.INK, Fonts.BOLD))
        c.addView(tv(if (adminOn) "FinalApp cannot be deleted while it is active. The Settings guard is always on: the screens that could deactivate this, turn off Accessibility or uninstall FinalApp are blocked, day and night."
            else "Turning it on stops FinalApp being deleted in a weak moment. The Settings guard then blocks the screens that could undo it, day and night. It gets no other powers.",
            14f, Pal.MUTED).apply { setPadding(0, dp(8), 0, 0) })
        if (!adminOn) {
            c.addView(button("Turn on uninstall protection", primary = true) {
                try {
                    startActivity(Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                        .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                        .putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                            "Stops FinalApp being uninstalled on impulse. It gets no other powers."))
                } catch (e: Exception) { toast("Could not open that setting.") }
            }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(16) })
        }
        col.addView(c)
    }

    private fun renderRules() {
        header()
        pageTitle("Rules")
        col.addView(tv("Stricter right away. Easier only after 24 hours.", 15f, Pal.MUTED).apply { setPadding(0, dp(4), 0, 0) })

        nightCard()
        brickCard()
        uninstallCard()

        col.addView(label("Apps"))
        val list = card(top = 0, pad = 0).apply { setPadding(dp(16), 0, dp(16), 0) }
        if (showAllApps) {
            val search = EditText(this).apply {
                hint = "Search apps"; setHintTextColor(Pal.DIM); setTextColor(Pal.INK); textSize = 16f; setSingleLine()
                setText(appQuery); setSelection(appQuery.length)
                background = rounded(Pal.BG, dpf(12f), Color.rgb(51, 51, 51), dp(1))
                setPadding(dp(14), dp(12), dp(14), dp(12))
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) { appQuery = s?.toString() ?: ""; appRows(list) }
                })
            }
            col.addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) })
        }
        col.addView(list)
        appRows(list)

        col.addView(label("Websites"))
        val sl = card(top = 0, pad = 0).apply { setPadding(dp(16), 0, dp(16), 0) }
        col.addView(sl)
        siteRows(sl)
        col.addView(small("Blocked in Chrome, Samsung Internet, Google, Firefox and other browsers. Adding works at once, removing takes 24 hours."))

        col.addView(label("How it holds you"))
        val rc = card(top = 0, pad = 0).apply { setPadding(dp(16), 0, dp(16), 0) }
        for ((i, r) in Rules.ALL.withIndex()) {
            if (i > 0) rc.addView(divider())
            val cur = Rules.get(this, r)
            val pend = Rules.pending(this, r)
            val rowV = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, dp(14))
                isClickable = true
                setOnClickListener { editRule(r) }
            }
            val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            t.addView(tv(r.name, 16f))
            t.addView(tv(r.sub, 13f, Pal.MUTED))
            if (pend != null) t.addView(tv("Changes to ${Rules.format(r, pend.first)} in ${fmtLeft(pend.second)}. Tap to cancel.", 13f, Pal.SOFT))
            rowV.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
            rowV.addView(tv(Rules.format(r, cur), 15f, Pal.INK, android.graphics.Typeface.MONOSPACE).apply { setPadding(dp(12), 0, 0, 0) })
            rc.addView(rowV)
        }
        rc.addView(divider())
        rc.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, dp(14))
            val t = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            t.addView(tv("Grayscale", 16f))
            t.addView(tv(Grayscale.HOW, 13f, Pal.MUTED))
            addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
                    })
        rc.addView(divider())
        rc.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, dp(14))
            val t = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            t.addView(tv("Daily Proof", 16f))
            val ph = Store.friendPhone(this@MainActivity)
            t.addView(tv(if (ph.isEmpty()) "Every evening. Sent to: you. Tap to add a friend." else "Every evening. Sent to: you and $ph. Stake ${Store.stake(this@MainActivity)} €.", 13f, Pal.MUTED))
            Store.proofPending(this@MainActivity)?.let { t.addView(tv("Changes in ${fmtLeft(it.third)}. Tap to cancel.", 13f, Pal.SOFT)) }
            isClickable = true
            setOnClickListener { if (Store.proofPending(this@MainActivity) != null) { Store.cancelProofPending(this@MainActivity); render() } else editProof() }
            addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(tv("21:00", 15f, Pal.INK, android.graphics.Typeface.MONOSPACE))
        })
        col.addView(rc)
        col.addView(underlineLink("Send a test Daily Proof now") {
            if (!Perms.notifications(this)) { if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 8); return@underlineLink }
            Thread { Proof.notify(this) }.start()
        })

        col.addView(small("100% free. Forever. Your minutes are shared only with your league. We never sell, share or use your data for anything else.").apply { setPadding(0, dp(18), 0, 0) })
        val sup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = rounded(Color.TRANSPARENT, dpf(18f), Color.rgb(51, 51, 51), dp(1))
            isClickable = true
            setOnClickListener { Perms.openUrl(this@MainActivity, Content.SUPPORT_URL) }
        }
        sup.addView(ImageView(this).apply { setImageResource(R.drawable.ic_coffee) }, LinearLayout.LayoutParams(dp(24), dp(24)))
        val st = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0) }
        st.addView(tv("Support the creator", 16f, Pal.INK, Fonts.MED))
        st.addView(tv("FinalApp stays free. If it helps you, buy me a coffee.", 13f, Pal.MUTED))
        sup.addView(st, LinearLayout.LayoutParams(0, WRAP, 1f))
        sup.addView(tv("↗", 18f, Pal.MUTED))
        col.addView(sup, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        col.addView(small("Your data is backed up every day to Documents/FinalApp on this phone. It stays there even if you delete FinalApp." + (if (Backup.lastDay(this).isNotEmpty()) " Last backup: ${Backup.lastDay(this)}." else "")))
        col.addView(underlineLink("Videos counted wrong? Copy a report") {
            val f = java.io.File(filesDir, "scroll-log.txt")
            val text = if (f.exists()) f.readLines().takeLast(120).joinToString("\n") else "No scroll events yet."
            Perms.copy(this, text); toast("Copied. Paste it to the creator.")
        })
        col.addView(small("Build ${currentBuild()}"))
    }

    private fun appRows(list: LinearLayout) {
        list.removeAllViews()
        val targets = Targets.active(this)
        val pending = Targets.pendingRemovals(this)
        val apps = allApps ?: targets.map { pkg ->
            pkg to (runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)) }
        val q = appQuery.trim().lowercase(EN)
        val shown = if (showAllApps) apps.filter { q.isEmpty() || it.second.lowercase(EN).contains(q) }.sortedBy { it.first !in targets }
                    else apps.filter { it.first in targets }
        for ((pkg, name) in shown) {
            val on = pkg in targets
            val pend = pending[pkg]
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, dp(14))
                isClickable = true
                setOnClickListener {
                    when {
                        !on -> Targets.add(this@MainActivity, pkg)
                        pend != null -> Targets.cancelRemove(this@MainActivity, pkg)
                        else -> Targets.requestRemove(this@MainActivity, pkg)
                    }
                    appRows(list)
                }
            }
            val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            t.addView(tv(name, 16f, if (on) Pal.INK else Pal.MUTED))
            if (pend != null) t.addView(tv("Leaves in ${fmtLeft(pend)}. Tap to cancel.", 13f, Pal.MUTED))
            r.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
            r.addView(dot(on, leaving = pend != null))
            list.addView(r)
            list.addView(divider())
        }
        list.addView(tv(if (showAllApps) "Show selected only" else "More…", 16f, Pal.SOFT).apply {
            setPadding(0, dp(15), 0, dp(15))
            isClickable = true
            setOnClickListener { showAllApps = !showAllApps; appQuery = ""; render() }
        })
    }

    private fun siteRows(list: LinearLayout) {
        list.removeAllViews()
        val active = Sites.active(this)
        val pending = Sites.pending(this)
        val all = (Sites.PRESET + active.sorted()).distinct()
        for (site in all) {
            val on = site in active
            val pend = pending[site]
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14), 0, dp(14)); isClickable = true
                setOnClickListener {
                    when {
                        !on -> Sites.add(this@MainActivity, site)
                        pend != null -> Sites.cancelRemove(this@MainActivity, site)
                        else -> Sites.requestRemove(this@MainActivity, site)
                    }
                    siteRows(list)
                }
            }
            val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            t.addView(tv(site, 16f, if (on) Pal.INK else Pal.MUTED))
            if (pend != null) t.addView(tv("Leaves in ${fmtLeft(pend)}. Tap to cancel.", 13f, Pal.MUTED))
            r.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
            r.addView(dot(on, leaving = pend != null))
            list.addView(r); list.addView(divider())
        }
        val add = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
        val input = EditText(this).apply { hint = "Add a site, e.g. 9gag.com"; setHintTextColor(Pal.DIM); setTextColor(Pal.INK); textSize = 16f; setSingleLine()
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI }
        add.addView(input, LinearLayout.LayoutParams(0, WRAP, 1f))
        add.addView(tv("Add", 16f, Pal.INK, Fonts.MED).apply {
            setPadding(dp(16), dp(12), 0, dp(12)); isClickable = true
            setOnClickListener {
                val s = Sites.clean(input.text.toString())
                if (s == null) toast("Write a site like 9gag.com") else { Sites.add(this@MainActivity, s); siteRows(list) }
            }
        })
        list.addView(add)
    }

    private fun editRule(r: Rules.Rule) {
        val pend = Rules.pending(this, r)
        if (pend != null) { Rules.cancelPending(this, r); render(); return }
        val labels = r.options.map { Rules.format(r, it) }.toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(r.name)
            .setItems(labels) { _, which ->
                val applied = Rules.set(this, r, r.options[which])
                if (!applied) AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage("Easier rules wait 24 hours. It changes then, unless you cancel it.")
                    .setPositiveButton("OK", null).show()
                render()
            }
            .show()
    }

    private fun editProof() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        box.addView(tv("One friend. Phone number, e.g. +358401234567. Empty = only you.", 13f, Pal.MUTED))
        val phone = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(Store.friendPhone(this@MainActivity)); setTextColor(Pal.INK); hint = "+358 40 123 4567"; setHintTextColor(Pal.DIM)
        }
        box.addView(phone)
        box.addView(tv("Stake in euros. 0 = no stake.", 13f, Pal.MUTED).apply { setPadding(0, dp(12), 0, 0) })
        val stake = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("${Store.stake(this@MainActivity)}"); setTextColor(Pal.INK)
        }
        box.addView(stake)
        box.addView(small("Adding a friend or raising the stake works now. Removing or lowering waits 24 hours."))
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Daily Proof friend")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val p = phone.text.toString().trim()
                val st = stake.text.toString().toIntOrNull()?.coerceIn(0, 1000) ?: 0
                val note = Store.setProof(this, p, st)
                toast(note)
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show()

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    // ---------- League ----------

    private fun leagueAction(work: () -> Unit) {
        if (leagueBusy) return
        leagueBusy = true; render()
        Thread {
            val err = try { work(); null } catch (e: Exception) { e.message ?: "Something went wrong." }
            val b = if (err == null) League.fetch(this) else board
            runOnUiThread { leagueBusy = false; board = b; if (err != null) toast(err); render() }
        }.start()
    }

    private fun howLeague() {
        col.addView(label("How it works"))
        val h = card(top = 0)
        val steps = listOf(
            "Start a league and pick a pot, or join a friend's league with their code.",
            "Invite friends. They need FinalApp on Android.",
            "FinalApp counts your scrolling minutes on its own. Nothing to type in.",
            "The leaderboard ranks everyone by average minutes per day this month. Lowest is first.",
            "At the end of the month, the one at the top wins. Everyone else pays them the pot, for example with MobilePay.",
            "A new month starts from zero.")
        for ((i, t) in steps.withIndex()) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(if (i == 0) 0 else 10), 0, 0) }
            r.addView(tv("${i + 1}", 15f, Pal.INK, Fonts.BOLD), LinearLayout.LayoutParams(dp(26), WRAP))
            r.addView(tv(t, 15f, Pal.SOFT), LinearLayout.LayoutParams(0, WRAP, 1f))
            h.addView(r)
        }
        col.addView(h)
    }

    private fun renderLeague() {
        backTo(TODAY, "Today")
        col.addView(big("League"))
        col.addView(tv("Least scrolling this month wins. Counted as average minutes per day, so joining late is fair.", 15f, Pal.MUTED).apply { setPadding(0, dp(4), 0, 0) })
        if (leagueBusy) col.addView(small("Working…"))
        val code = League.code(this)
        if (code.isEmpty()) {
            val c = card(top = 16)
            c.addView(tv("Your name in the league", 13f, Pal.MUTED))
            val nameIn = EditText(this).apply { setText(League.name(this@MainActivity)); setTextColor(Pal.INK); hint = "e.g. Ropi"; setHintTextColor(Pal.DIM); setSingleLine() }
            c.addView(nameIn)
            c.addView(label("Start a league"))
            c.addView(tv("Pot: each loser pays the winner", 13f, Pal.MUTED))
            val g = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
            for ((i, e) in listOf(0, 5, 10, 20).withIndex()) {
                val on = newPot == e
                g.addView(tv(if (e == 0) "None" else "$e €", 15f, if (on) Pal.BG else Pal.INK, Fonts.MED).apply {
                    gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(12))
                    background = if (on) rounded(Pal.INK, dpf(14f)) else rounded(Color.TRANSPARENT, dpf(14f), Color.rgb(51, 51, 51), dp(1))
                    isClickable = true; setOnClickListener { newPot = e; render() }
                }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) leftMargin = dp(8) })
            }
            c.addView(g)
            c.addView(button("Create league", primary = true) {
                val n = nameIn.text.toString().trim()
                if (n.isEmpty()) { toast("Write your name first."); return@button }
                leagueAction { League.create(this, n, newPot) }
            })
            c.addView(label("Or join with a code"))
            val codeIn = EditText(this).apply { setTextColor(Pal.INK); hint = "6-letter code"; setHintTextColor(Pal.DIM); setSingleLine(); inputType = android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS }
            c.addView(codeIn)
            c.addView(button("Join league", primary = false) {
                val n = nameIn.text.toString().trim()
                if (n.isEmpty()) { toast("Write your name first."); return@button }
                leagueAction { League.join(this, codeIn.text.toString(), n) }
            })
            col.addView(c)
            howLeague()
            col.addView(small("Your league sees your name and your minutes per day. Nothing else. We never sell, share or use it for anything else."))
            return
        }

        val c = card(top = 16)
        c.addView(tv("League code", 13f, Pal.MUTED))
        c.addView(tv(code, 34f, Pal.INK, android.graphics.Typeface.MONOSPACE).apply { letterSpacing = 0.1f })
        c.addView(button("Invite a friend", primary = true) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,
                "Join my FinalApp league. Least scrolling this month wins.\nCode: $code\nGet FinalApp (Android): $APK_URL")
            startActivity(Intent.createChooser(send, "Invite"))
        })
        col.addView(c)

        val b = board
        if (b == null) { col.addView(small("Loading…")); return }
        if (b.error != null) {
            col.addView(small("Could not load the league: ${b.error}"))
            col.addView(underlineLink("Try again") { leagueAction { } })
            return
        }
        val month = LocalDate.now().toString().substring(0, 7)
        val ranked = b.members.filter { it.avg(month) != null }.sortedBy { it.avg(month) }
        col.addView(label("Leaderboard · this month"))
        val lb = card(top = 0)
        if (ranked.isEmpty()) lb.addView(body("No minutes yet. They appear after the first sync.", Pal.MUTED))
        for ((i, m) in ranked.withIndex()) {
            if (i > 0) lb.addView(divider())
            val me = m.uid == League.uid(this)
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, dp(12)) }
            r.addView(tv("${i + 1}", 18f, if (i == 0) Pal.INK else Pal.MUTED, Fonts.BOLD), LinearLayout.LayoutParams(dp(30), WRAP))
            val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            t.addView(tv(m.name + if (me) " (you)" else "", 16f, Pal.INK, if (me) Fonts.BOLD else Fonts.REG))
            t.addView(tv("${m.monthDays(month).size} days · ${fmtMin(m.total(month).toLong())} total", 13f, Pal.MUTED))
            r.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
            r.addView(tv("${Math.round(m.avg(month) ?: 0f)} min/day", 15f, Pal.INK, Fonts.MED))
            lb.addView(r)
        }
        col.addView(lb)
        if (b.pot > 0 && ranked.size >= 2) {
            val won = b.pot * (ranked.size - 1)
            col.addView(small("Pot: ${b.pot} € from each. If the month ended now, ${ranked[0].name} would get $won €. Pay with MobilePay at the end of the month."))
        } else if (b.pot > 0) col.addView(small("Pot: ${b.pot} € from each. Invite at least one friend."))

        val last = LocalDate.now().minusMonths(1).toString().substring(0, 7)
        val lastRanked = b.members.filter { it.avg(last) != null }.sortedBy { it.avg(last) }
        if (lastRanked.size >= 2) {
            col.addView(label("Last month"))
            col.addView(card(top = 0).apply {
                addView(tv("${lastRanked[0].name} won with ${Math.round(lastRanked[0].avg(last) ?: 0f)} min/day.", 16f, Pal.INK, Fonts.MED))
                if (b.pot > 0) addView(small("Everyone else owes ${lastRanked[0].name} ${b.pot} €."))
            })
        }
        howLeague()
        col.addView(small("Your league sees your name and your minutes per day. Nothing else."))
        col.addView(underlineLink("Leave league") {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setMessage("Leave the league? Your minutes stop updating there.")
                .setPositiveButton("Leave") { _, _ -> League.leave(this); board = null; render() }
                .setNegativeButton("Cancel", null).show()
        })
    }

    // ---------- Urge ----------

    private val urgeTick = object : Runnable {
        override fun run() {
            if (urgeState != 1) return
            urgeLeft--
            if (urgeLeft <= 0) { urgeState = 2; urgeLeft = 0 }
            if (page == URGE) render()
            if (urgeState == 1) handler.postDelayed(this, 1000)
        }
    }

    private fun renderUrge() {
        backTo(TODAY, "Today")
        col.addView(big("Urge"))
        val steps = listOf("Start the timer. Put the phone down.", "Don't fight the urge. Notice where you feel it.", "Watch it rise, peak and pass.")
        for ((i, st) in steps.withIndex()) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
            r.addView(tv("${i + 1}", 16f, Pal.MUTED, Fonts.BOLD), LinearLayout.LayoutParams(dp(24), WRAP))
            r.addView(tv(st, 16f), LinearLayout.LayoutParams(0, WRAP, 1f))
            col.addView(r)
        }
        when (urgeState) {
            0 -> col.addView(tv("Start 90 seconds", 24f, Pal.BG, Fonts.BOLD).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(40), 0, dp(40))
                background = rounded(Pal.INK, dpf(18f))
                isClickable = true
                setOnClickListener { urgeState = 1; urgeLeft = 90; handler.removeCallbacks(urgeTick); handler.postDelayed(urgeTick, 1000); render() }
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(18) })
            1 -> col.addView(card(top = 18).apply {
                addView(big("${urgeLeft / 60}:${String.format(EN, "%02d", urgeLeft % 60)}", 64f))
                addView(bar((90 - urgeLeft) / 90f).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10) })
                addView(body("Don't fight it. Notice where you feel it. Watch it rise, peak and pass.", Pal.INK, 17f).apply { setPadding(0, dp(16), 0, 0) })
            })
            else -> col.addView(card(top = 18).apply {
                background = rounded(Pal.INK, dpf(18f))
                addView(tv("It passed.", 28f, Pal.BG, Fonts.BOLD))
                addView(tv("90 seconds, and you didn't open anything.", 16f, Pal.BG).apply { setPadding(0, dp(6), 0, 0) })
                addView(tv("Done", 15f, Pal.INK, Fonts.MED).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(22), dp(12), dp(22), dp(12))
                    background = rounded(Pal.BG, dpf(22f))
                    isClickable = true
                    setOnClickListener { urgeState = 0; urgeLeft = 90; render() }
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(14) })
            })
        }
        col.addView(small("Urge surfing. Smokers who learned it smoked less over the next week. Not tested on phones yet."))
        col.addView(underlineLink("Bowen & Marlatt 2009") { Perms.openUrl(this, "https://doi.org/10.1037/a0017127") })

        col.addView(label("Why you reach for it"))
        col.addView(studyList(Content.WHY_YOU_REACH))
        col.addView(label("What you get back"))
        col.addView(studyList(Content.WHAT_YOU_GET))
    }

    // ---------- From the creator ----------

    private fun renderCreator() {
        backTo(TODAY, "Today")
        col.addView(big("From the creator"))
        val c = card(top = 16, pad = 20)
        c.addView(tv(Content.CREATOR_HEAD, 22f, Pal.INK, Fonts.BOLD).apply { setLineSpacing(0f, 1.3f) })
        for (l in Content.CREATOR_MORE) c.addView(tv(l, 19f, Pal.SOFT).apply { setPadding(0, dp(12), 0, 0); setLineSpacing(0f, 1.4f) })
        c.addView(tv(Content.CREATOR_LAST, 19f, Pal.INK, Fonts.BOLD).apply { setPadding(0, dp(12), 0, 0) })
        c.addView(small("Not a study. What worked for me."))
        col.addView(c)
        for (t in Content.TIPS) {
            val k = card()
            k.addView(tv(t.title, 20f, Pal.INK, Fonts.BOLD).apply { setLineSpacing(0f, 1.25f) })
            t.sub?.let { k.addView(body(it, Pal.SOFT, 15f).apply { setPadding(0, dp(6), 0, 0) }) }
            col.addView(k)
        }
        val last = card().apply { background = rounded(Pal.INK, dpf(18f)) }
        last.addView(tv(Content.TIP_LAST_HEAD, 20f, Pal.BG, Fonts.BOLD))
        last.addView(tv(Content.TIP_LAST_SUB, 15f, Pal.BG).apply { setPadding(0, dp(6), 0, 0) })
        col.addView(last)
    }

    // ---------- tour ----------

    private val tour = listOf(
        "A" to "This is today: your minutes against your daily limit.",
        "U" to "Want to scroll? Tap this instead. It's for the weak moments.",
        "B" to "Your pace. The only way to make this number smaller is to scroll less. Sorry, not sorry.",
        "W" to "Time you won back. Counted per week, so one bad day doesn't reset it.",
        "P" to "Your Daily Proof. This exact message goes out at 21:00.",
        "tab1" to "History: every day, hour and app. Nothing hidden.",
        "tab2" to "Science: your 7-day test, and the study behind every rule.",
        "tab3" to "Rules: stricter right away, easier only after 24 hours.",
    )

    private fun endTour() {
        if (tourStep >= 0) { tourStep = -1; Store.setTourDone(this); renderTour() }
    }

    private fun renderTour() {
        overlayLayer.removeAllViews()
        for (i in 0 until col.childCount) col.getChildAt(i).alpha = 1f
        for ((k, v) in tourTargets) if (k.startsWith("tab")) v.background = null
        if (tourStep < 0 || page != TODAY || stats == null) return
        var step = tourStep
        while (step < tour.size && tourTargets[tour[step].first] == null) step++
        if (step >= tour.size) { endTour(); return }
        tourStep = step
        val (key, text) = tour[step]
        val target = tourTargets[key]!!
        for (i in 0 until col.childCount) { val v = col.getChildAt(i); v.alpha = if (v === target) 1f else 0.2f }
        if (key.startsWith("tab")) target.background = rounded(Color.TRANSPARENT, dpf(14f), Pal.INK, dp(2))
        else scroll.post { scroll.smoothScrollTo(0, (target.top - dp(40)).coerceAtLeast(0)) }

        val tip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(12))
            background = rounded(Pal.INK, dpf(18f))
            elevation = dpf(8f)
        }
        tip.addView(tv("${step + 1} / ${tour.size}", 12f, Color.rgb(102, 102, 102), Fonts.BOLD))
        tip.addView(tv(text, 17f, Pal.BG, Fonts.MED).apply { setPadding(0, dp(6), 0, 0) })
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
        btns.addView(tv("Skip", 15f, Color.rgb(102, 102, 102)).apply { setPadding(0, dp(10), dp(10), dp(10)); isClickable = true; setOnClickListener { endTour() } },
            LinearLayout.LayoutParams(0, WRAP, 1f))
        btns.addView(tv(if (step == tour.size - 1) "Got it" else "Next", 15f, Pal.INK, Fonts.MED).apply {
            setPadding(dp(22), dp(11), dp(22), dp(11))
            background = rounded(Pal.BG, dpf(22f))
            isClickable = true
            setOnClickListener { tourStep++; if (tourStep >= tour.size) endTour() else render() }
        })
        tip.addView(btns)
        overlayLayer.addView(tip, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply { setMargins(dp(14), 0, dp(14), dp(92)) })
    }

    // ---------- update ----------

    private fun checkUpdate() {
        Thread {
            val latest = try {
                val c = java.net.URL("https://api.github.com/repos/ropikuronen/kitka/releases/latest").openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 6000; c.readTimeout = 6000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                val body = c.inputStream.bufferedReader().use { it.readText() }
                org.json.JSONObject(body).optString("name").removePrefix("Build ").trim().toIntOrNull()
            } catch (e: Exception) { null }
            if (latest != null && latest > currentBuild()) runOnUiThread {
                if (!isFinishing) { latestBuild = latest; if (page == TODAY) render() }
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun currentBuild(): Int = packageManager.getPackageInfo(packageName, 0).versionCode

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
