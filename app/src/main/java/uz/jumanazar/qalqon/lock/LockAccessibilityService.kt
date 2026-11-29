package uz.jumanazar.qalqon.lock

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import uz.jumanazar.qalqon.MainActivity
import uz.jumanazar.qalqon.PinStore

/**
 * Watches which app comes to the foreground. When a protected app appears and is
 * not currently unlocked, it launches the full-screen PIN gate over it. Going to
 * the home screen re-locks it immediately; a short detour to another app (camera,
 * gallery, a link) keeps it unlocked for [LockState.GRACE_MS]. Overlays such as
 * the keyboard, system UI and permission dialogs are ignored entirely.
 */
class LockAccessibilityService : AccessibilityService() {

    private lateinit var protectedApps: ProtectedAppsStore
    private lateinit var pinStore: PinStore
    private var lastForeground: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        protectedApps = ProtectedAppsStore(this)
        pinStore = PinStore(this)
        LockState.clearAll()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        clearShields()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Split screen / pop-up view: any window change may expose a locked app
        // in a partial window that the full-screen gate cannot cover.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) scheduleWindowScan()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        val pkg = event.packageName?.toString() ?: return

        // Taps/typing/scrolling inside an unlocked app = user is still there:
        // keep it unlocked (stops a stale grace countdown). Never locks by itself.
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (LockState.isUnlocked(pkg)) LockState.markReturned(pkg)
            return
        }

        // Master pause: parent temporarily freed the phone — gate nothing.
        if (protectedApps.paused) return

        // Ignore our own windows (the PIN gate and the dashboard).
        if (pkg == packageName) return
        // Ignore overlays that sit on top of the current app without replacing it:
        // system UI, the keyboard (typing in a browser address bar fires these),
        // permission dialogs, the share/"open with" chooser.
        if (isTransientOverlay(pkg)) return
        // Popups/dialogs/overlays from another (unprotected) package are not a real
        // app switch: don't start the grace countdown for the app underneath.
        if (pkg != lastForeground && !protectedApps.requiresPin(pkg) &&
            !isActivity(pkg, event.className?.toString())
        ) return

        val previous = lastForeground
        if (previous != null && previous != pkg && protectedApps.requiresPin(previous)) {
            if (isHomeLauncher(pkg) || previous in ProtectedAppsStore.INSTALLER_PACKAGES) {
                // Went back to the home screen, or finished an uninstall -> lock right away.
                LockState.relock(previous)
            } else {
                // Short detour (camera, gallery, link to another app...) -> grace period.
                LockState.markLeft(previous)
            }
        }
        lastForeground = pkg

        if (protectedApps.requiresPin(pkg)) {
            if (LockState.isUnlocked(pkg)) {
                LockState.markReturned(pkg)
            } else {
                showLock(pkg)
            }
        }
    }

    // --- Multi-window shield -------------------------------------------------
    // A locked app opened in split screen or a pop-up (freeform) window stays
    // visible and usable next to / above the full-screen PIN gate (Home does not
    // close Samsung pop-ups). Cover each such window with an accessibility
    // overlay - drawn above every app window, pop-ups included - that swallows
    // all touches until the app is unlocked.

    private val handler = Handler(Looper.getMainLooper())
    private val shields = HashMap<Rect, View>()
    private val scanRunnable = Runnable { scanWindows() }
    private val lateScanRunnable = Runnable { scanWindows() }

    private fun scheduleWindowScan() {
        handler.removeCallbacks(scanRunnable)
        handler.removeCallbacks(lateScanRunnable)
        handler.post(scanRunnable)
        // Window animations (pop-up opening, split divider moving) settle later.
        handler.postDelayed(lateScanRunnable, 400)
    }

    private fun scanWindows() {
        if (!::protectedApps.isInitialized) return
        val wanted = HashSet<Rect>()
        if (!protectedApps.paused) {
            val screen = if (android.os.Build.VERSION.SDK_INT >= 30) {
                getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            } else {
                val p = android.graphics.Point()
                @Suppress("DEPRECATION")
                getSystemService(WindowManager::class.java).defaultDisplay.getRealSize(p)
                Rect(0, 0, p.x, p.y)
            }
            for (w in runCatching { windows }.getOrDefault(emptyList())) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val pkg = w.root?.packageName?.toString() ?: continue
                // Only real protected apps. The uninstaller's confirmation is a small
                // dialog window (not split/pop-up); it already gets the full-screen
                // PIN gate, and shielding it blocked every uninstall.
                if (pkg == packageName || !protectedApps.isProtected(pkg) ||
                    LockState.isUnlocked(pkg)
                ) continue
                val r = Rect().also { w.getBoundsInScreen(it) }
                if (r.isEmpty) continue
                val fullScreen = r.width() >= screen.width() * 0.95 &&
                    r.height() >= screen.height() * 0.85
                if (!fullScreen || w.isInPictureInPictureMode) wanted += r
            }
        }
        if (wanted == shields.keys) return
        val wm = getSystemService(WindowManager::class.java)
        for ((r, v) in shields.toMap()) if (r !in wanted) {
            runCatching { wm.removeViewImmediate(v) }
            shields.remove(r)
        }
        for (r in wanted) if (r !in shields) {
            val v = shieldView()
            val lp = WindowManager.LayoutParams(
                r.width(), r.height(),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.OPAQUE
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = r.left
                y = r.top
            }
            if (runCatching { wm.addView(v, lp) }.isSuccess) shields[r] = v
        }
    }

    private fun shieldView(): View = TextView(this).apply {
        text = "\uD83D\uDD12" // lock emoji only: no app name / branding
        textSize = 48f
        gravity = Gravity.CENTER
        setBackgroundColor(0xFF202124.toInt())
        isClickable = true // swallow every touch
    }

    private fun clearShields() {
        val wm = getSystemService(WindowManager::class.java)
        shields.values.forEach { runCatching { wm.removeViewImmediate(it) } }
        shields.clear()
    }

    private fun isTransientOverlay(pkg: String): Boolean {
        if (pkg in TRANSIENT_PACKAGES) return true
        return pkg in inputMethodPackages()
    }

    private val activityCache = HashMap<String, Boolean>()

    private fun isActivity(pkg: String, cls: String?): Boolean {
        if (cls.isNullOrEmpty()) return false
        return activityCache.getOrPut("$pkg/$cls") {
            runCatching {
                packageManager.getActivityInfo(android.content.ComponentName(pkg, cls), 0); true
            }.getOrDefault(false)
        }
    }

    private fun inputMethodPackages(): Set<String> = runCatching {
        val imm = getSystemService(InputMethodManager::class.java)
        imm.enabledInputMethodList.map { it.packageName }.toSet()
    }.getOrDefault(emptySet())

    private fun isHomeLauncher(pkg: String): Boolean = runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        packageManager.queryIntentActivities(home, PackageManager.MATCH_DEFAULT_ONLY)
            .any { it.activityInfo.packageName == pkg && pkg != "com.android.settings" } // skip Settings' FallbackHome
    }.getOrDefault(false)

    private fun showLock(pkg: String) {
        val intent = Intent(this, LockActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            putExtra(LockActivity.EXTRA_PACKAGE, pkg)
        }
        startActivity(intent)
    }

    // --- Secret reopen combo: Volume Up pressed 5x within 3 seconds ---
    private val volumeUpTimes = ArrayDeque<Long>()

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event != null &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
        ) {
            val now = System.currentTimeMillis()
            volumeUpTimes.addLast(now)
            while (volumeUpTimes.isNotEmpty() && now - volumeUpTimes.first() > WINDOW_MS) {
                volumeUpTimes.removeFirst()
            }
            if (volumeUpTimes.size >= REQUIRED_PRESSES) {
                volumeUpTimes.clear()
                openDashboard()
            }
        }
        return super.onKeyEvent(event) // never consume; volume keeps working
    }

    private fun openDashboard() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    override fun onInterrupt() { /* no-op */ }

    companion object {
        @Volatile private var instance: LockAccessibilityService? = null

        /** System Home press (also exits split screen). False if the service isn't running. */
        fun pressHome(): Boolean =
            instance?.performGlobalAction(GLOBAL_ACTION_HOME) ?: false

        /** Re-check split/pop-up windows (e.g. right after an unlock). */
        fun refresh() {
            instance?.let { it.handler.post { it.scheduleWindowScan() } }
        }

        private const val REQUIRED_PRESSES = 5
        private const val WINDOW_MS = 3000L

        private val TRANSIENT_PACKAGES = setOf(
            "com.android.systemui",
            "android", // system chooser / dialogs
            "com.android.intentresolver",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
        )
    }
}
