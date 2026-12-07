package nl.smsgateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Start de sms-wachtrij na het opstarten van de telefoon, als die optie aan staat. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs(context).outEnabled) {
            runCatching { OutboxService.sync(context) }
        }
    }
}
