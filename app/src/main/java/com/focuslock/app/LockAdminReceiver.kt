package com.focuslock.app

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * Device admin used for two things:
 *  1. While it is active, Android refuses a normal uninstall of the app.
 *  2. It lets the app switch the screen off (lockNow) the moment someone tries to remove it during a lock.
 */
class LockAdminReceiver : DeviceAdminReceiver() {

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        // Someone tapped "Deactivate" in Device admin apps. During a lock: switch the screen off.
        LockAccessibilityService.init(context)
        if (LockAccessibilityService.isLocked()) {
            lockScreenNow(context)
        }
        return "FORTIS cannot be removed while the phone is locked."
    }

    companion object {
        fun component(context: Context) = ComponentName(context, LockAdminReceiver::class.java)

        fun isActive(context: Context): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            return dpm.isAdminActive(component(context))
        }

        /** Switches the screen off. Returns false when the admin is not active. */
        fun lockScreenNow(context: Context): Boolean {
            if (!isActive(context)) return false
            return try {
                (context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).lockNow()
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
