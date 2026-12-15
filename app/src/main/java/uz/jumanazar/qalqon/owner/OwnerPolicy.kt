package uz.jumanazar.qalqon.owner

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.UserManager
import uz.jumanazar.qalqon.admin.QalqonAdminReceiver

/**
 * Device-owner powers: hide apps completely, block installs/uninstalls, block Safe Mode
 * and factory reset. Everything here is a no-op unless Qalqon was provisioned as device
 * owner (see README: `adb shell dpm set-device-owner`), so the same APK still works on
 * ordinary phones.
 *
 * State lives in SharedPreferences and [enforce] is idempotent: it re-applies the saved
 * state from scratch. It runs on boot, when the install window expires, and whenever the
 * dashboard opens, so a missed alarm can never leave the phone unprotected.
 */
object OwnerPolicy {

    private const val PREFS = "qalqon_owner"
    private const val KEY_HIDDEN = "hidden"            // Set<"pkg|label">
    private const val KEY_BLOCK_INSTALLS = "block_installs"
    private const val KEY_WINDOW_UNTIL = "window_until"
    const val ACTION_ENFORCE = "uz.jumanazar.qalqon.OWNER_ENFORCE"

    /** Store apps that are un-hidden during a parent install window (if the parent hid them). */
    private val STORE_PACKAGES = setOf(
        "com.android.vending",
        "com.sec.android.app.samsungapps",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.samsung.android.packageinstaller",
    )

    fun isOwner(ctx: Context): Boolean = dpm(ctx).isDeviceOwnerApp(ctx.packageName)

    // ---- state -------------------------------------------------------------------

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Packages the parent chose to hide, as package -> label. */
    fun hidden(ctx: Context): Map<String, String> =
        prefs(ctx).getStringSet(KEY_HIDDEN, emptySet())!!.associate {
            val i = it.indexOf('|')
            if (i < 0) it to it else it.substring(0, i) to it.substring(i + 1)
        }

    fun blockInstalls(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_BLOCK_INSTALLS, true)

    fun windowUntil(ctx: Context): Long = prefs(ctx).getLong(KEY_WINDOW_UNTIL, 0L)

    fun windowOpen(ctx: Context): Boolean = System.currentTimeMillis() < windowUntil(ctx)

    // ---- actions (parent-only; the dashboard is behind the PIN) --------------------

    fun setHidden(ctx: Context, pkg: String, label: String, hide: Boolean) {
        val next = prefs(ctx).getStringSet(KEY_HIDDEN, emptySet())!!
            .filterNot { it == pkg || it.startsWith("$pkg|") }.toMutableSet()
        if (hide) next.add("$pkg|$label") else unhide(ctx, pkg)
        prefs(ctx).edit().putStringSet(KEY_HIDDEN, next).apply()
        enforce(ctx)
    }

    fun setBlockInstalls(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_BLOCK_INSTALLS, on).apply()
        enforce(ctx)
    }

    /** Opens a time-limited window: installs allowed, store apps visible. Auto-closes. */
    fun openWindow(ctx: Context, minutes: Int) {
        val until = System.currentTimeMillis() + minutes * 60_000L
        prefs(ctx).edit().putLong(KEY_WINDOW_UNTIL, until).apply()
        scheduleEnforce(ctx, until)
        enforce(ctx)
    }

    fun closeWindow(ctx: Context) {
        prefs(ctx).edit().putLong(KEY_WINDOW_UNTIL, 0L).apply()
        enforce(ctx)
    }

    // ---- enforcement -------------------------------------------------------------

    /** Re-applies the saved state. Safe to call any time, any number of times. */
    fun enforce(ctx: Context) {
        if (!isOwner(ctx)) return
        val dpm = dpm(ctx)
        val admin = QalqonAdminReceiver.component(ctx)
        val windowOpen = windowOpen(ctx)
        if (!windowOpen && windowUntil(ctx) != 0L) {
            prefs(ctx).edit().putLong(KEY_WINDOW_UNTIL, 0L).apply()
        }

        // Always on: the escape hatches a kid could use to remove the protection.
        dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_UNINSTALL_APPS)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
        // Keep Qalqon itself un-removable even if every restriction is lifted.
        dpm.setUninstallBlocked(admin, ctx.packageName, true)

        // Installs: blocked unless the parent turned the feature off or a window is open.
        val installsBlocked = blockInstalls(ctx) && !windowOpen
        for (r in listOf(
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
        )) {
            if (installsBlocked) dpm.addUserRestriction(admin, r) else dpm.clearUserRestriction(admin, r)
        }

        // Hidden apps: hidden unless this is a store app during an open window.
        for (pkg in hidden(ctx).keys) {
            val show = windowOpen && pkg in STORE_PACKAGES
            runCatching { dpm.setApplicationHidden(admin, pkg, !show) }
        }
    }

    /**
     * Gives up the device-owner role (so e.g. Family Link can become the supervisor).
     * First undoes everything this class did — un-hides apps, lifts every restriction,
     * allows uninstalling Qalqon — then calls clearDeviceOwnerApp, so the phone is left
     * in a normal state. Returns false if Qalqon wasn't the owner.
     */
    fun release(ctx: Context): Boolean {
        if (!isOwner(ctx)) return false
        val dpm = dpm(ctx)
        val admin = QalqonAdminReceiver.component(ctx)
        for (pkg in hidden(ctx).keys) runCatching { dpm.setApplicationHidden(admin, pkg, false) }
        for (r in listOf(
            UserManager.DISALLOW_SAFE_BOOT, UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_UNINSTALL_APPS, UserManager.DISALLOW_ADD_USER,
            UserManager.DISALLOW_INSTALL_APPS, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
        )) runCatching { dpm.clearUserRestriction(admin, r) }
        runCatching { dpm.setUninstallBlocked(admin, ctx.packageName, false) }
        prefs(ctx).edit().clear().apply()
        dpm.clearDeviceOwnerApp(ctx.packageName)
        return true
    }

    /** Un-hides an app the parent no longer wants hidden (called from [setHidden]). */
    private fun unhide(ctx: Context, pkg: String) {
        if (!isOwner(ctx)) return
        runCatching {
            dpm(ctx).setApplicationHidden(QalqonAdminReceiver.component(ctx), pkg, false)
        }
    }

    // ---- scheduling --------------------------------------------------------------

    fun scheduleEnforce(ctx: Context, atMillis: Long) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            ctx, 0,
            Intent(ctx, OwnerReceiver::class.java).setAction(ACTION_ENFORCE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Inexact-but-doze-safe: needs no exact-alarm permission. A minute of slack is fine.
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
    }

    private fun dpm(ctx: Context) =
        ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
}
