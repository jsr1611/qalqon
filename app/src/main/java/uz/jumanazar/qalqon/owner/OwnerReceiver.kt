package uz.jumanazar.qalqon.owner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Re-applies the device-owner policy after a reboot or when an install window ends. */
class OwnerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            OwnerPolicy.ACTION_ENFORCE -> {
                OwnerPolicy.enforce(context)
                // After a reboot an alarm is gone; re-arm it if a window is still open.
                val until = OwnerPolicy.windowUntil(context)
                if (until > System.currentTimeMillis()) OwnerPolicy.scheduleEnforce(context, until)
            }
        }
    }
}
