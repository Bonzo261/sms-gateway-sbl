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
import android.telephony.SubscriptionManager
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

    private class Sent(val to: String, var left: Int, var error: String? = null)

    private val inflight = ConcurrentHashMap<Int, Sent>()
    /** Afgeronde sms: id + foutmelding (null = gelukt) */
    private val done = ConcurrentLinkedQueue<Pair<Int, String?>>()
    @Volatile private var running = false
    private var worker: Thread? = null

    private val sentReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val id = i.getIntExtra("id", -1)
            val s = inflight[id] ?: return
            synchronized(s) {
                if (resultCode != Activity.RESULT_OK && s.error == null) {
                    s.error = sendError(resultCode, i.getIntExtra("errorCode", -1))
                }
                s.left--
                if (s.left <= 0 && inflight.remove(id) != null) finish(id, s.to, s.error)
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
                    val (id, error) = done.peek() ?: break
                    val code = Http.postAuth("$base/$id", prefs.outKey, status(error))
                    if (code in 200..299) done.poll() else throw HttpError(code, "terugmelden")
                }
                // 2. nieuwe opdrachten ophalen
                val (code, body) = Http.getAuth(base, prefs.outKey)
                if (code !in 200..299) throw HttpError(code, "wachtrij ophalen")
                val arr = JSONObject(body).optJSONArray("berichten")
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    handle(prefs, base, o.getInt("id"), o.optString("aan"), o.optString("tekst"))
                }
                prefs.outStatus = "✅ ${Http.now()} – wachtrij gecontroleerd"
                wait = 8_000L
            } catch (e: InterruptedException) {
                return
            } catch (e: HttpError) {
                prefs.outStatus = "❌ ${Http.now()} – ${e.what}: ${httpReason(e.code)}"
                wait = 30_000L
            } catch (e: java.net.UnknownHostException) {
                prefs.outStatus = "❌ ${Http.now()} – server niet gevonden (klopt de URL? is er internet?)"
                wait = 30_000L
            } catch (e: java.net.SocketTimeoutException) {
                prefs.outStatus = "❌ ${Http.now()} – server reageert niet (time-out)"
                wait = 30_000L
            } catch (e: javax.net.ssl.SSLException) {
                prefs.outStatus = "❌ ${Http.now()} – beveiligde verbinding mislukt (certificaat?)"
                wait = 30_000L
            } catch (e: org.json.JSONException) {
                prefs.outStatus = "❌ ${Http.now()} – onverwacht antwoord van portaal (klopt de URL?)"
                wait = 30_000L
            } catch (e: Exception) {
                prefs.outStatus = "❌ ${Http.now()} – portaal niet bereikbaar (${e.javaClass.simpleName}: ${e.message ?: ""})"
                wait = 30_000L
            }
            try { Thread.sleep(wait) } catch (e: InterruptedException) { return }
        }
    }

    private fun status(error: String?): String {
        val o = JSONObject().put("status", if (error == null) "verstuurd" else "mislukt")
        if (error != null) o.put("fout", error)
        return o.toString()
    }

    /** Legt het resultaat vast: voor de terugmelding én voor het scherm. */
    private fun finish(id: Int, to: String, error: String?) {
        done.add(id to error)
        Prefs(this).outLast = if (error == null) "✅ ${Http.now()} – sms #$id naar $to verstuurd"
        else "❌ ${Http.now()} – sms #$id naar $to mislukt: $error"
    }

    private fun handle(prefs: Prefs, base: String, id: Int, to: String, text: String) {
        if (inflight.containsKey(id)) return
        // Al eerder verstuurd (bijv. vóór een herstart van de app): niet nog eens versturen, alleen terugmelden.
        if (prefs.outSeen.contains(id)) {
            done.add(id to null); return
        }
        val number = to.replace(Regex("[\\s\\-().]"), "")
        val problem = when {
            checkSelfPermission(android.Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED ->
                "geen toestemming om sms te versturen (App-info → Toestemmingen → Sms)"
            text.isBlank() -> "lege tekst"
            !Regex("\\+?\\d{6,15}").matches(number) -> "ongeldig telefoonnummer ‘$to’"
            else -> null
        }
        if (problem != null) {
            finish(id, to, problem); return
        }
        try {
            val sm = if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java)
            else @Suppress("DEPRECATION") SmsManager.getDefault()
            val parts = sm.divideMessage(text)
            inflight[id] = Sent(number, parts.size)
            prefs.addOutSeen(id)
            val intents = ArrayList<PendingIntent>()
            for (p in 0 until parts.size) {
                val i = Intent(ACTION_SENT).setPackage(packageName).putExtra("id", id)
                // MUTABLE zodat Android de foutcode ("errorCode") kan meegeven
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                intents.add(
                    PendingIntent.getBroadcast(this, id * 100 + p, i, flags or PendingIntent.FLAG_UPDATE_CURRENT)
                )
            }
            sm.sendMultipartTextMessage(number, null, parts, intents, null)
        } catch (e: SecurityException) {
            inflight.remove(id)
            finish(id, number, "geen toestemming om sms te versturen")
        } catch (e: Exception) {
            inflight.remove(id)
            finish(id, number, "versturen niet gestart: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
        }
    }

    private class HttpError(val code: Int, val what: String) : Exception("HTTP $code")

    private fun httpReason(code: Int) = when (code) {
        401, 403 -> "sleutel geweigerd (HTTP $code) – klopt de sleutel en staat ‘Sms versturen’ aan in het portaal?"
        404 -> "adres niet gevonden (HTTP 404) – klopt de URL?"
        405 -> "methode niet toegestaan (HTTP 405) – klopt de URL?"
        in 500..599 -> "fout op de server (HTTP $code)"
        else -> "HTTP $code"
    }

    private fun sendError(result: Int, errorCode: Int): String {
        val base = when (result) {
            SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "geweigerd door telefoon of provider (controleer SIM, tegoed en sms-dienst)"
            SmsManager.RESULT_ERROR_RADIO_OFF -> "mobiel netwerk uit (vliegtuigmodus?)"
            SmsManager.RESULT_ERROR_NULL_PDU -> "bericht kon niet worden opgebouwd"
            SmsManager.RESULT_ERROR_NO_SERVICE -> "geen bereik / geen netwerk"
            SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "sms-limiet van Android bereikt (te veel sms'jes kort na elkaar)"
            SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
            SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED -> "versturen naar dit (korte) nummer niet toegestaan"
            else -> "foutcode $result"
        }
        val noDefaultSim =
            SmsManager.getDefaultSmsSubscriptionId() == SubscriptionManager.INVALID_SUBSCRIPTION_ID
        val hint = if (noDefaultSim) " – let op: geen standaard-SIM voor sms ingesteld " +
            "(Instellingen → SIM-kaarten → Voorkeurs-SIM voor sms; niet ‘Altijd vragen’)" else ""
        return (if (errorCode > 0) "$base [code $errorCode]" else base) + hint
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
