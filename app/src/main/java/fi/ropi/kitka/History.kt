package fi.ropi.kitka

import android.app.usage.UsageStatsManager
import android.content.Context
import java.time.LocalDate

/**
 * Keeps every day forever. Android only keeps its own usage data for a while,
 * so once a day FinalApp copies everything Android still has (minutes per app and
 * per hour) into its own database, going back as far as Android allows.
 */
object History {
    private const val MAX_BACK = 400

    fun oldest(ctx: Context): String = ctx.getSharedPreferences("kitka", Context.MODE_PRIVATE).getString("oldest_day", "") ?: ""

    fun sync(ctx: Context) {
        if (!Usage.hasPermission(ctx)) return
        val pr = ctx.getSharedPreferences("kitka", Context.MODE_PRIVATE)
        val today = LocalDate.now()
        if (pr.getString("history_sync_day", "") == today.toString() && pr.contains("week_totals") && pr.contains("phone_sync_v2")) return
        val pkgs = Targets.active(ctx)
        if (pkgs.isEmpty()) return
        val db = Db.get(ctx)
        val saved = db.savedDays()
        val phoneSaved = db.phoneSavedDays()
        val skip = Usage.skipPkgs(ctx)
        val totals = HashMap<String, Long>()
        var oldest = pr.getString("oldest_day", "") ?: ""
        var emptyRun = 0
        for (i in 1..MAX_BACK) {
            val d = today.minusDays(i.toLong())
            val key = d.toString()
            // Re-read the last two days in case they were partial; older saved days stay as they are.
            // phone_sync_v2: whole-phone totals used to sum overlapping apps;
            // re-read the last two weeks once with merged intervals.
            val refreshPhone = !pr.contains("phone_sync_v2") && i <= 14
            if (key in saved && key in phoneSaved && i > 2 && !refreshPhone) { emptyRun = 0; continue }
            val (s, e) = Usage.dayBounds(d)
            // One read of every app: the chosen apps are one category,
            // the whole phone is its own category, kept apart from them.
            val all = Usage.foregroundMs(ctx, s, e, Usage.ALL)
            val phoneApps = all.filterKeys { it !in skip }
            var apps = all.filterKeys { it in pkgs }
            var hours = Usage.byHour(ctx, s, e, pkgs).map { it * 60_000 }.toLongArray()
            if (apps.isEmpty()) {
                // Older days: Android may still have daily totals even when the detailed events are gone.
                apps = daily(ctx, s, e, pkgs)
                hours = LongArray(24)
            }
            if (apps.isEmpty() && phoneApps.isEmpty() && i > 7) {
                if (key !in phoneSaved) db.savePhoneDay(key, -1, -1, emptyMap())
                if (++emptyRun >= 30) break   // a month empty in a row: Android has nothing older
                continue
            }
            emptyRun = 0
            if (key !in saved || i <= 2) {
                db.saveDay(key, apps, hours)
                totals[key] = apps.values.sum() / 60_000
            }
            if (key !in phoneSaved || i <= 2 || refreshPhone) {
                if (phoneApps.isEmpty()) {
                    if (i > 2) db.savePhoneDay(key, -1, -1, emptyMap())
                } else {
                    val total = Usage.phoneMs(ctx, s, e)
                    val chosen = phoneApps.filterKeys { it in pkgs }.values.sum()
                    val other = phoneApps.filterKeys { it !in pkgs && it !in skip }
                        .filterValues { it >= 60_000 }
                        .entries.sortedByDescending { it.value }.take(15)
                        .associate { it.key to it.value }
                    db.savePhoneDay(key, total, (total - chosen).coerceAtLeast(0), other)
                }
            }
            if (oldest.isEmpty() || key < oldest) oldest = key
        }
        // A saved total wins over a later partial read only when missing; recent days are refreshed.
        Store.saveDayTotals(ctx, totals)
        pr.edit().putString("history_sync_day", today.toString()).putString("oldest_day", oldest).putBoolean("phone_sync_v1", true).putBoolean("phone_sync_v2", true).apply()
        try { saveBuckets(ctx, pkgs) } catch (e: Exception) { }
    }

    /**
     * Android also keeps weekly totals (about 4 weeks back) and monthly totals (about 6 months back).
     * They have no per-day split, but they reach further than the daily data. Saved for good too.
     */
    private fun saveBuckets(ctx: Context, pkgs: Set<String>) {
        val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return
        val now = System.currentTimeMillis()
        val z = java.time.ZoneId.systemDefault()
        fun collect(interval: Int, back: Long): Map<LocalDate, Long> {
            val out = HashMap<LocalDate, Long>()
            for (u in usm.queryUsageStats(interval, now - back, now)) {
                if (u.packageName !in pkgs || u.totalTimeInForeground <= 0) continue
                val d = java.time.Instant.ofEpochMilli(u.firstTimeStamp).atZone(z).toLocalDate()
                out[d] = (out[d] ?: 0L) + u.totalTimeInForeground / 60_000
            }
            return out
        }
        val pr = ctx.getSharedPreferences("kitka", Context.MODE_PRIVATE)
        fun merge(key: String, add: Map<LocalDate, Long>) {
            val cur = (pr.getStringSet(key, emptySet()) ?: emptySet()).associate { it.substringBefore('|') to it.substringAfter('|') }.toMutableMap()
            for ((d, m) in add) cur[d.toString()] = m.toString()   // newest read wins: buckets still open grow
            pr.edit().putStringSet(key, cur.map { "${it.key}|${it.value}" }.toHashSet()).apply()
        }
        merge("week_totals", collect(UsageStatsManager.INTERVAL_WEEKLY, 70L * 86_400_000))
        merge("month_totals", collect(UsageStatsManager.INTERVAL_MONTHLY, 400L * 86_400_000))
    }

    private fun buckets(ctx: Context, key: String): Map<LocalDate, Long> =
        (ctx.getSharedPreferences("kitka", Context.MODE_PRIVATE).getStringSet(key, emptySet()) ?: emptySet())
            .mapNotNull { runCatching { LocalDate.parse(it.substringBefore('|')) to it.substringAfter('|').toLong() }.getOrNull() }.toMap()

    /** Android weekly totals: week start -> total minutes. */
    fun weekTotals(ctx: Context) = buckets(ctx, "week_totals")
    /** Android monthly totals: month start -> total minutes. */
    fun monthTotals(ctx: Context) = buckets(ctx, "month_totals")

    private fun daily(ctx: Context, start: Long, end: Long, pkgs: Set<String>): Map<String, Long> {
        val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return emptyMap()
        val out = HashMap<String, Long>()
        try {
            for (u in usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end - 1)) {
                if (u.packageName !in pkgs) continue
                // Only buckets that start inside this day, so days are not counted twice.
                if (u.firstTimeStamp < start - 3 * 3600_000L || u.firstTimeStamp >= end) continue
                if (u.totalTimeInForeground > 0) out[u.packageName] = (out[u.packageName] ?: 0L) + u.totalTimeInForeground
            }
        } catch (e: Exception) { }
        return out
    }

    /** Average minutes per day over the last [n] complete days that exist, and how many days that was. */
    fun average(history: Map<LocalDate, Long>, n: Int): Pair<Float, Int> {
        val today = LocalDate.now()
        val v = (1..n).mapNotNull { history[today.minusDays(it.toLong())] }
        return if (v.isEmpty()) 0f to 0 else v.sum() / v.size.toFloat() to v.size
    }
}
