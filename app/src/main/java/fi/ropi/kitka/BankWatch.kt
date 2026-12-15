package fi.ropi.kitka

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.widget.Toast

/**
 * Bank mode, automatic return.
 *
 * Bank apps refuse to run while a sideloaded app has Accessibility on, so
 * bank mode turns FinalApp's Accessibility off. Normally Android does not
 * let an app turn Accessibility back on. With the WRITE_SECURE_SETTINGS
 * permission, granted once over adb, FinalApp can restore its own service
 * after the bank app is left — no third-party app needed.
 *
 * Grant once from a computer:
 *   adb shell pm grant fi.ropi.kitka android.permission.WRITE_SECURE_SETTINGS
 */
object BankAuto {
    const val BANK_PKG = "com.danskebank.mobilebank3.fi"
    const val ADB_COMMAND =
        "adb shell pm grant fi.ropi.kitka android.permission.WRITE_SECURE_SETTINGS"

    fun hasGrant(ctx: Context): Boolean =
        ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
            PackageManager.PERMISSION_GRANTED

    /** Put FinalApp back into the enabled Accessibility services. */
    fun reEnable(ctx: Context): Boolean {
        if (!hasGrant(ctx)) return false
        return try {
            val me = ComponentName(ctx, KitkaService::class.java).flattenToString()
            val current = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val parts = current.split(':').filter { it.isNotEmpty() }.toMutableList()
            if (parts.none { ComponentName.unflattenFromString(it) == ComponentName(ctx, KitkaService::class.java) }) {
                parts.add(me)
            }
            Settings.Secure.putString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                parts.joinToString(":")
            )
            Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            true
        } catch (e: Exception) { false }
    }
}

/**
 * Watches (via usage stats, which FinalApp already has) for the bank app
 * leaving the foreground, waits 15 seconds, then turns the pause back on.
 * Runs only during a bank session.
 */
class BankWatchService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    private var seenBank = false
    private var leftAt = 0L

    private val poll = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val fg = foregroundPkg(now)
            if (fg == BankAuto.BANK_PKG) {
                seenBank = true
                leftAt = 0L
            } else if (seenBank && fg != null && fg != packageName) {
                if (leftAt == 0L) leftAt = now
                if (now - leftAt >= 15_000L) { finish(); return }
            }
            // Safety cap: never leave the pause off for more than 2 hours.
            if (now - startedAt > 2 * 60 * 60 * 1000L) { finish(); return }
            // Bank never opened within 5 minutes: restore and stop.
            if (!seenBank && now - startedAt > 5 * 60 * 1000L) { finish(); return }
            handler.postDelayed(this, 2000)
        }
    }

    private fun foregroundPkg(now: Long): String? {
        if (!Usage.hasPermission(this)) return null
        val usm = getSystemService(UsageStatsManager::class.java) ?: return null
        val events = try { usm.queryEvents(now - 10 * 60 * 1000L, now) } catch (e: Exception) { null }
            ?: return null
        val ev = UsageEvents.Event()
        var latest: String? = null
        var latestAt = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED && ev.timeStamp >= latestAt) {
                latestAt = ev.timeStamp
                latest = ev.packageName
            }
        }
        return latest
    }

    private fun finish() {
        handler.removeCallbacks(poll)
        val ok = BankAuto.reEnable(this)
        Toast.makeText(
            this,
            if (ok) "FinalApp pause is back on." else "Could not turn the pause back on. Open FinalApp.",
            Toast.LENGTH_LONG
        ).show()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startedAt = System.currentTimeMillis()
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Bank mode", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Bank mode")
            .setContentText("The pause turns itself back on after you leave Danske Bank.")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(77, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(77, n)
        }
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 3000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "bank_mode"

        fun start(ctx: Context) {
            val i = Intent(ctx, BankWatchService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }
}
