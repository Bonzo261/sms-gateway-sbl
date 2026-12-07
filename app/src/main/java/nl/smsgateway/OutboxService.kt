package nl.smsgateway

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Optioneel: haalt sms'jes op uit de wachtrij van een portaal (bijv. SBL Logistiek Portaal),
 * verstuurt ze via de telefoon en meldt het resultaat terug. Draait als voorgrondservice met een
 * vaste melding, zodat Android hem niet stopt.
 */
class OutboxService : Service() {

    private class Sent(var left: Int, var failed: Boolean = false)

    private val inflight = ConcurrentHashMap<Int, Sent>()
    private val done = ConcurrentLinkedQueue<Pair<Int, Boolean>>()
    @Volatile private var running = false
    private var worker: Thread? = null

    private val sentReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val id = i.getIntExtra("id", -1)
            val s = inflight[id] ?: return
            synchronized(s) {
                if (resultCode != Activity.RESULT_OK) s.failed = true
                s.left--
                if (s.left <= 0 && inflight.remove(id) != null) done.add(id to !s.failed)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this, sentReceiver, IntentFilter(ACTION_SENT), ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Prefs(this).outEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground()
        if (!running) {
            running = true
            worker = Thread({ loop() }, "outbox").also { it.isDaemon = true; it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        runCatching { unregisterReceiver(sentReceiver) }
        super.onDestroy()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Sms versturen", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("SMS Gateway")
            .setContentText("Wacht op sms'jes om te versturen")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun loop() {
        val prefs = Prefs(this)
        var wait = 8_000L
        while (running) {
            try {
                val prefsOn = prefs.outEnabled && prefs.outUrl.isNotBlank() && prefs.outKey.isNotBlank()
                if (!prefsOn) {
                    Thread.sleep(10_000); continue
                }
                val base = prefs.outUrl.trim().trimEnd('/')
                // 1. afgeronde sms'jes terugmelden
                while (true) {
                    val (id, ok) = done.peek() ?: break
                    val code = Http.postAuth("$base/$id", prefs.outKey, status(ok))
                    if (code in 200..299) done.poll() else throw RuntimeException("HTTP $code")
                }
                // 2. nieuwe opdrachten ophalen
                val (code, body) = Http.getAuth(base, prefs.outKey)
                if (code !in 200..299) throw RuntimeException("HTTP $code")
                val arr = JSONObject(body).optJSONArray("berichten")
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    handle(prefs, base, o.getInt("id"), o.optString("aan"), o.optString("tekst"))
                }
                prefs.outStatus = "✅ ${Http.now()} – wachtrij gecontroleerd"
                wait = 8_000L
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                prefs.outStatus = "❌ ${Http.now()} – portaal niet bereikbaar (${e.javaClass.simpleName})"
                wait = 30_000L
            }
            try { Thread.sleep(wait) } catch (e: InterruptedException) { return }
        }
    }

    private fun status(ok: Boolean) =
        JSONObject().put("status", if (ok) "verstuurd" else "mislukt").toString()

    private fun handle(prefs: Prefs, base: String, id: Int, to: String, text: String) {
        if (inflight.containsKey(id)) return
        // Al eerder verstuurd (bijv. vóór een herstart van de app): niet nog eens versturen, alleen terugmelden.
        if (prefs.outSeen.contains(id)) {
            done.add(id to true); return
        }
        val number = to.replace(Regex("[\\s\\-().]"), "")
        if (!Regex("\\+?\\d{6,15}").matches(number) || text.isBlank() ||
            checkSelfPermission(android.Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED
        ) {
            done.add(id to false); return
        }
        try {
            val sm = if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java)
            else @Suppress("DEPRECATION") SmsManager.getDefault()
            val parts = sm.divideMessage(text)
            inflight[id] = Sent(parts.size)
            prefs.addOutSeen(id)
            val intents = ArrayList<PendingIntent>()
            for (p in 0 until parts.size) {
                val i = Intent(ACTION_SENT).setPackage(packageName).putExtra("id", id)
                intents.add(
                    PendingIntent.getBroadcast(
                        this, id * 100 + p, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            }
            sm.sendMultipartTextMessage(number, null, parts, intents, null)
        } catch (e: Exception) {
            inflight.remove(id)
            done.add(id to false)
        }
    }

    companion object {
        private const val CHANNEL = "outbox"
        private const val NOTIF_ID = 42
        const val ACTION_SENT = "nl.smsgateway.OUTBOX_SENT"

        /** Start of stopt de service volgens de instelling. */
        fun sync(ctx: Context) {
            val i = Intent(ctx, OutboxService::class.java)
            if (Prefs(ctx).outEnabled) ContextCompat.startForegroundService(ctx, i) else ctx.stopService(i)
        }
    }
}
