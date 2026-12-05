package com.focuslock.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.telecom.TelecomManager
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.text.TextUtils
import android.text.format.DateFormat
import java.util.Date
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import java.util.Locale

class LockAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        private var endTime: Long = 0L
        private var prefs: SharedPreferences? = null

        /**
         * Milliseconds timestamp when the lock ends. 0 = not locked.
         * Saved to storage on every change, so the lock survives a restart or the app being killed.
         */
        var lockEndTime: Long
            get() = endTime
            set(value) {
                endTime = value
                prefs?.edit()?.putLong("lockEnd", value)?.commit()
            }

        /** Must run before lockEndTime is read or written. Safe to call many times. */
        @Synchronized
        fun init(context: Context) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences("focuslock_state", Context.MODE_PRIVATE)
            prefs = p
            val saved = p.getLong("lockEnd", 0L)
            if (saved > endTime) endTime = saved
        }

        fun isLocked(): Boolean = lockEndTime > System.currentTimeMillis()

        @Volatile
        var kickRequested = false

        @Volatile
        private var instance: LockAccessibilityService? = null

        /** A routine just started a lock: send the person home so the lock takes hold at once. */
        fun requestKick() {
            kickRequested = true
            instance?.kickNow()
        }

        const val MAX_ALLOWED = 6

        /** Package names of apps the user may open while locked (max 6). Edited from the main screen before locking. */
        var allowedApps: List<String>
            get() = prefs?.getString("allowed", "")?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
            set(value) {
                prefs?.edit()?.putString("allowed", value.distinct().take(MAX_ALLOWED).joinToString(","))?.apply()
            }

        @Volatile
        private var allowedRaw: String = "\u0000"
        @Volatile
        private var allowedCache: Set<String> = emptySet()

        /** Same as allowedApps but cached, because it is read on every window event. */
        fun allowedSet(): Set<String> {
            val raw = prefs?.getString("allowed", "") ?: ""
            if (raw != allowedRaw) {
                allowedCache = raw.split(",").filter { it.isNotBlank() }.toSet()
                allowedRaw = raw
            }
            return allowedCache
        }

        /** System helper screens apps use for permissions, file pickers and share sheets. Never blocked. */
        private val HELPER_PACKAGES = setOf(
            "android", "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.documentsui", "com.google.android.documentsui", "com.android.intentresolver",
            "com.google.android.providers.media.module", "com.android.providers.media.module",
            "com.google.android.photopicker", "com.android.photopicker", "com.android.mtp"
        )

        /** System apps that are never tolerated as a side screen of an allowed app. */
        private val NEVER_CHAIN = setOf(
            "com.android.vending", "com.android.settings", "com.google.android.youtube",
            "com.android.chrome", "com.chrome.beta", "org.mozilla.firefox", "com.brave.browser",
            "com.microsoft.emmx", "com.opera.browser", "com.sec.android.app.sbrowser",
            "com.mi.globalbrowser", "com.android.browser", "com.heytap.browser", "com.google.android.apps.chromecast.app"
        )

        /** Phone / in-call screens. Always usable so calls can be answered and ended. */
        private val CALL_PACKAGES = setOf(
            "com.android.dialer", "com.google.android.dialer", "com.android.incallui",
            "com.android.server.telecom", "com.android.phone", "com.samsung.android.incallui",
            "com.samsung.android.dialer", "com.miui.voip", "com.oplus.incallui", "com.coloros.incallui"
        )

        /** System UI popups that must never be closed while locked (unlock screen, volume). */
        private val BENIGN_UI = listOf("keyguard", "bouncer", "lockscreen", "biometric", "fingerprint", "volume", "toast", "gesture", "edgeback", "backpanel", "navigationbar", "navbar", "taskbar", "handle", "inputmethod", "keyboard", "headsup")
        /** System UI windows worth closing even while an allowed app is open (notification shade, quick settings, recents). */
        private val RISKY_UI = listOf("notificationshade", "notificationpanel", "shadewindow", "quicksetting", "qspanel", "controlcenter", "recents", "overview")

        /** Debug aid: what the lock blocked last, shown on the main screen. */
        var lastBlocked: String
            get() = prefs?.getString("lastBlocked", "") ?: ""
            set(value) { prefs?.edit()?.putString("lastBlocked", value)?.apply() }

        private val POWER_CLASS = listOf("globalactions", "poweroff", "powermenu", "shutdown", "reboot", "restart")
        private val POWER_TEXT = listOf("power off", "restart", "reboot", "shut down", "switch off", "power menu")
    }

    private val handler = Handler(Looper.getMainLooper())

    // Routines: check every 15 seconds that a due routine has really started its lock.
    private val routineTick = object : Runnable {
        override fun run() {
            try {
                Routines.reconcile(this@LockAccessibilityService)
                applyKick()
            } catch (_: Throwable) {
            }
            handler.postDelayed(this, 15_000L)
        }
    }

    fun kickNow() {
        handler.post { applyKick() }
    }

    private fun applyKick() {
        if (!kickRequested) return
        kickRequested = false
        if (!isLocked()) return
        chainOk = false
        performGlobalAction(GLOBAL_ACTION_HOME)
        showOverlay()
    }
    private var overlay: View? = null
    private var countdown: TextView? = null
    private var unlockLabel: TextView? = null
    private var cachedRoot: LinearLayout? = null
    private var cachedSig: String? = null
    private var cachedSystemAllowed: Set<String> = emptySet()
    private var cachedAt = 0L
    private var launcherPackage: String? = null
    private var lastCloseAt = 0L

    override fun onCreate() {
        super.onCreate()
        init(this)
    }

    private val ticker = object : Runnable {
        override fun run() {
            val v = countdown ?: return
            if (overlay == null) return
            if (!isLocked()) {
                removeOverlay()
                return
            }
            val t = digitsText()
            if (v.text.toString() != t) v.text = t
            // wake up right when the next second starts, so the digits never skip or lag
            val ms = lockEndTime - System.currentTimeMillis()
            handler.postDelayed(this, (ms % 1000L) + 8L)
        }
    }

    override fun onServiceConnected() {
        init(this)
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            notificationTimeout = 0
        }
        launcherPackage = currentLauncherPackage()
        instance = this
        Routines.reconcile(this)
        Routines.reschedule(this)
        handler.removeCallbacks(routineTick)
        handler.postDelayed(routineTick, 15_000L)
        if (isLocked()) {
            // Android starts this service again after a restart, so the lock picks up where it was left.
            showOverlay()
            try {
                startForegroundService(Intent(this, LockService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    // Blocking is delayed a moment and cancelled when an allowed app shows up. Without this, the
    // noise from the launch animation (launcher, System UI, the old app) sent the user home again.
    private var enforce: Runnable? = null
    private var pendingLevel = -1
    private var graceUntil = 0L
    private var chainOk = false   // true while an allowed app (or something opened from it) is in front

    private fun cancelEnforce() {
        enforce?.let { handler.removeCallbacks(it) }
        enforce = null
        pendingLevel = -1
    }

    /** level: 0 = launcher, 1 = System UI popup, 2 = another app. A higher level replaces a lower one. */
    private fun scheduleEnforce(level: Int, action: () -> Unit) {
        if (enforce != null && pendingLevel >= level) return
        cancelEnforce()
        pendingLevel = level
        val wait = maxOf(450L, graceUntil - SystemClock.uptimeMillis())
        val r = Runnable {
            enforce = null
            pendingLevel = -1
            if (isLocked()) {
                try {
                    action()
                } catch (_: Throwable) {
                }
            }
        }
        enforce = r
        handler.postDelayed(r, wait)
    }

    // Any uncaught error inside an accessibility service makes Android switch it off, so every entry
    // point is wrapped: a problem on one event is skipped instead of killing the service.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            handleEvent(event)
        } catch (_: Throwable) {
        }
    }

    private fun handleEvent(event: AccessibilityEvent?) {
        if (!isLocked()) return
        if (kickRequested) applyKick()
        val pkg = event?.packageName?.toString() ?: return
        if (pkg == packageName) {
            cancelEnforce()
            chainOk = false
            return
        }
        // Someone is trying to uninstall FORTIS (or switch off its device admin) during a lock:
        // switch the screen off at once. This is checked before anything else, even for allowed apps.
        val uLevel = uninstallLevel(pkg, event)
        if (uLevel > 0) {
            lastBlocked = "$pkg (uninstall attempt)"
            blockUninstall(uLevel)
            return
        }

        // Keyboards and permission / picker screens must work inside allowed apps.
        if (pkg in HELPER_PACKAGES || pkg in inputMethodPackages() ||
            pkg.contains("inputmethod") || pkg.contains("keyboard")) return

        // An allowed app (or a call screen) is in front: cancel any pending block and show it.
        if (pkg in allowedSet() || pkg in callPackages()) {
            chainOk = true
            cancelEnforce()
            removeOverlay()
            return
        }

        val isLauncher = pkg == launcherPackage
        val isSysUi = pkg.contains("systemui")
        val cls = event.className?.toString()?.lowercase(Locale.ROOT) ?: ""

        // A built-in system app (camera, photo picker, gallery, Google app...) opened from inside an
        // allowed app, for example when you tap + or the mic in Gemini. Let it through. Browsers,
        // Play Store and Settings are never let through this way.
        if (chainOk && !isLauncher && !isSysUi && pkg !in NEVER_CHAIN && isSystemApp(pkg)) {
            cancelEnforce()
            return
        }

        // Right after an allowed app was launched, the launcher and System UI report window changes
        // as part of the animation. Ignore them.
        if (SystemClock.uptimeMillis() < graceUntil && (isLauncher || isSysUi)) return

        if (isLauncher) {
            chainOk = false
            // Home screen: show the lock screen, which lists the allowed apps.
            scheduleEnforce(0) { showOverlay() }
            return
        }
        if (isSysUi) {
            // While a call is ringing or active, leave System UI alone so the call can be answered.
            if (isCallActive()) return
            // The power menu must be closed at once.
            if (looksLikePowerMenu(cls, event)) {
                lastBlocked = "$pkg / $cls (power menu)"
                closeSystemPopup()
                return
            }
            if (BENIGN_UI.any { cls.contains(it) }) return
            // Typing, the keyboard and many in-app popups make System UI report windows too. Only close the
            // notification shade, quick settings and recents. Plain windows like android.view.View are ignored.
            if (RISKY_UI.none { cls.contains(it) }) return
            scheduleEnforce(1) {
                if (SystemClock.uptimeMillis() - lastCloseAt > 1500L) {
                    lastBlocked = "$pkg / $cls"
                    closeSystemPopup()
                }
            }
            return
        }
        // Some other app tried to come to the foreground: send the user back home
        // and cover the screen so nothing can be used.
        scheduleEnforce(2) {
            lastBlocked = "$pkg / $cls"
            chainOk = false
            performGlobalAction(GLOBAL_ACTION_HOME)
            performGlobalAction(GLOBAL_ACTION_BACK)
            showOverlay()
        }
    }

    private val systemAppCache = HashMap<String, Boolean>()

    private fun isSystemApp(pkg: String): Boolean = systemAppCache.getOrPut(pkg) {
        try {
            val f = packageManager.getApplicationInfo(pkg, 0).flags
            (f and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        } catch (_: Exception) {
            false
        }
    }

    private fun isCallActive(): Boolean {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val m = am.mode
        return m == AudioManager.MODE_RINGTONE || m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun callPackages(): Set<String> {
        refreshSystemCache()
        return cachedSystemAllowed
    }

    private var cachedIme: Set<String> = emptySet()

    private fun inputMethodPackages(): Set<String> {
        refreshSystemCache()
        return cachedIme
    }

    /** Looks up the default dialer and the installed keyboards. Cached for 30 seconds. */
    private fun refreshSystemCache() {
        val now = SystemClock.uptimeMillis()
        if (now - cachedAt < 30_000L && cachedSystemAllowed.isNotEmpty()) return
        cachedAt = now
        val calls = HashSet<String>(CALL_PACKAGES)
        try {
            (getSystemService(TELECOM_SERVICE) as TelecomManager).defaultDialerPackage?.let { calls.add(it) }
        } catch (_: Exception) {
        }
        cachedSystemAllowed = calls
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            cachedIme = (imm.enabledInputMethodList + imm.inputMethodList).map { it.packageName }.toSet()
        } catch (_: Exception) {
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        handler.removeCallbacks(routineTick)
        return super.onUnbind(intent)
    }

    // ---------------------------------------------------------------- uninstall protection

    private var lastUninstallBlockAt = 0L

    /** 2 = real uninstall / device-admin screen (switch the screen off), 1 = app info page (just go home), 0 = fine. */
    private fun uninstallLevel(pkg: String, event: AccessibilityEvent): Int {
        val cls = event.className?.toString()?.lowercase(Locale.ROOT) ?: ""
        val text = event.text.joinToString(" ").lowercase(Locale.ROOT)
        val appName = getString(R.string.app_name).lowercase(Locale.ROOT)

        // The system "Uninstall?" dialog / progress screen.
        if (pkg.contains("packageinstaller") && cls.contains("uninstall")) return 2
        // Settings: device admin list / details and uninstall screens.
        if (pkg == "com.android.settings" && (cls.contains("deviceadmin") || cls.contains("uninstall"))) return 2
        // Launcher or any other window that shows an "Uninstall FORTIS" prompt.
        if (text.contains("uninstall") && text.contains(appName)) return 2
        // App info page: the normal block already sends the person home.
        if (pkg == "com.android.settings" && cls.contains("installedappdetails")) return 1
        return 0
    }

    /** Sends the user home, then (for a real uninstall attempt) switches the screen off. */
    private fun blockUninstall(level: Int) {
        val now = SystemClock.uptimeMillis()
        if (now - lastUninstallBlockAt < 700L) return
        lastUninstallBlockAt = now
        cancelEnforce()
        chainOk = false
        performGlobalAction(GLOBAL_ACTION_BACK)
        performGlobalAction(GLOBAL_ACTION_HOME)
        showOverlay()
        if (level < 2) return
        handler.postDelayed({
            try {
                if (isLocked()) screenOff()
            } catch (_: Throwable) {
            }
        }, 80L)
        // Once more in case the person unlocked quickly and the dialog is still there.
        handler.postDelayed({
            try {
                if (isLocked()) {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    showOverlay()
                }
            } catch (_: Throwable) {
            }
        }, 900L)
    }

    private fun screenOff() {
        // Device admin first (works on every Android version), then the accessibility lock action.
        if (LockAdminReceiver.lockScreenNow(this)) return
        if (android.os.Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
    }

    private fun looksLikePowerMenu(cls: String, event: AccessibilityEvent): Boolean {
        if (POWER_CLASS.any { cls.contains(it) }) return true
        val text = event.text.joinToString(" ").lowercase(Locale.ROOT)
        return POWER_TEXT.any { text.contains(it) }
    }

    /** Presses Back and Home right away, then again a few times in case the popup was slow to appear. */
    private fun closeSystemPopup() {
        lastCloseAt = SystemClock.uptimeMillis()
        performGlobalAction(GLOBAL_ACTION_BACK)
        performGlobalAction(GLOBAL_ACTION_HOME)
        showOverlay()
        for (delay in longArrayOf(200L, 600L, 1200L)) {
            handler.postDelayed({
                if (isLocked()) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
            }, delay)
        }
    }

    private fun digitsText(): String {
        val ms = lockEndTime - System.currentTimeMillis()
        val t = maxOf(0L, (ms + 999L) / 1000L)
        val h = t / 3600L
        val m = (t % 3600L) / 60L
        val sec = t % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        } else {
            String.format(Locale.US, "%02d:%02d", m, sec)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /** The lock screen is built once and reused, so it appears instantly when you press Home. */
    private fun showOverlay() {
        if (overlay != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val sig = prefs?.getString("allowed", "") ?: ""
        var root = cachedRoot
        if (root == null || sig != cachedSig) {
            root = buildOverlay()
            cachedRoot = root
            cachedSig = sig
        }
        (root.parent as? ViewGroup)?.removeView(root)
        countdown?.text = digitsText()
        unlockLabel?.text = "Unlocks at " + DateFormat.getTimeFormat(this).format(Date(lockEndTime))
        root.animate().cancel()
        root.alpha = 0f
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        try {
            wm.addView(root, params)
            overlay = root
            root.animate().alpha(1f).setDuration(170L).start()
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        } catch (_: Exception) {
        }
    }

    private fun buildOverlay(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setBackgroundColor(Color.parseColor("#F703070A"))
        }
        val brand = ImageView(this).apply {
            setImageResource(R.drawable.logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(brand, LinearLayout.LayoutParams(dp(110), dp(110)))
        val tag = TextView(this).apply {
            text = "LOCKED"
            setTextColor(Color.parseColor("#3CD8EC"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.25f
            gravity = Gravity.CENTER
        }
        root.addView(tag)
        val digits = TextView(this).apply {
            text = digitsText()
            setTextColor(Color.parseColor("#E4F7FA"))
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = 58f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        countdown = digits
        root.addView(digits)
        val unlock = TextView(this).apply {
            setTextColor(Color.parseColor("#8FA9B3"))
            textSize = 14f
            gravity = Gravity.CENTER
        }
        unlockLabel = unlock
        root.addView(unlock)

        // Allowed apps (up to 6), shown as rounded tiles in a 3 x 2 grid. Tap one to open it.
        val apps = allowedApps.filter { packageManager.getLaunchIntentForPackage(it) != null }
        if (apps.isNotEmpty()) {
            val label = TextView(this).apply {
                text = "ALLOWED APPS"
                setTextColor(Color.parseColor("#8FA9B3"))
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.15f
                gravity = Gravity.CENTER
                setPadding(0, dp(36), 0, dp(14))
            }
            root.addView(label)
            for (row in apps.chunked(3)) {
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                for (pkg in row) r.addView(appCell(pkg))
                root.addView(r)
            }
        }
        return root
    }

    private fun appCell(pkg: String): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = withRipple(roundedDrawable(Color.TRANSPARENT, dp(20)), dp(20))
        }
        val icon = ImageView(this).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedDrawable(Color.parseColor("#14252F"), dp(20))
        }
        try {
            icon.setImageDrawable(packageManager.getApplicationIcon(pkg))
        } catch (_: Exception) {
        }
        cell.addView(icon, LinearLayout.LayoutParams(dp(68), dp(68)))
        val name = TextView(this).apply {
            text = try {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0))
            } catch (_: Exception) {
                pkg
            }
            setTextColor(Color.parseColor("#E4F7FA"))
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        }
        cell.addView(name, LinearLayout.LayoutParams(dp(88), ViewGroup.LayoutParams.WRAP_CONTENT))
        cell.pressable()
        cell.setOnClickListener { launchAllowed(pkg) }
        return cell
    }

    private fun launchAllowed(pkg: String) {
        val i = packageManager.getLaunchIntentForPackage(pkg) ?: return
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        graceUntil = SystemClock.uptimeMillis() + 2500L
        cancelEnforce()
        try {
            startActivity(i)
        } catch (_: Exception) {
            graceUntil = 0L
            return
        }
        // The overlay is removed as soon as the app reports its window. This is a fallback.
        handler.postDelayed({ if (isLocked() && SystemClock.uptimeMillis() >= graceUntil - 500L) removeOverlay() }, 2000L)
    }

    private fun removeOverlay() {
        overlay?.let {
            try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) {}
        }
        overlay = null
        handler.removeCallbacks(ticker)
    }

    private fun currentLauncherPackage(): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
    }
}
