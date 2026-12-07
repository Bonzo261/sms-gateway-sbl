package nl.smsgateway

import android.content.Context
import org.json.JSONArray

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    // --- Doorsturen ---
    var enabled: Boolean
        get() = sp.getBoolean("enabled", false)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    var rules: MutableList<Rule>
        get() {
            val arr = JSONArray(sp.getString("rules", "[]"))
            return (0 until arr.length()).map { Rule.fromJson(arr.getJSONObject(it)) }.toMutableList()
        }
        set(list) {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            sp.edit().putString("rules", arr.toString()).apply()
        }

    var lastStatus: String
        get() = sp.getString("status", "Nog niets doorgestuurd") ?: ""
        set(v) = sp.edit().putString("status", v).apply()

    // --- Sms versturen via een portaal (optioneel) ---
    var outEnabled: Boolean
        get() = sp.getBoolean("out_enabled", false)
        set(v) = sp.edit().putBoolean("out_enabled", v).apply()

    var outUrl: String
        get() = sp.getString("out_url", "") ?: ""
        set(v) = sp.edit().putString("out_url", v.trim()).apply()

    var outKey: String
        get() = sp.getString("out_key", "") ?: ""
        set(v) = sp.edit().putString("out_key", v.trim()).apply()

    var outStatus: String
        get() = sp.getString("out_status", "Nog niet gecontroleerd") ?: ""
        set(v) = sp.edit().putString("out_status", v).apply()

    /** Resultaat van de laatst verstuurde sms (blijft staan tot de volgende). */
    var outLast: String
        get() = sp.getString("out_last", "") ?: ""
        set(v) = sp.edit().putString("out_last", v).apply()

    /** Laatst verstuurde portaal-id's, zodat een herstart niet tot dubbele sms'jes leidt. */
    val outSeen: Set<Int>
        get() = (sp.getString("out_seen", "") ?: "").split(",").mapNotNull { it.toIntOrNull() }.toSet()

    fun addOutSeen(id: Int) {
        val list = (sp.getString("out_seen", "") ?: "").split(",").filter { it.isNotBlank() } + id.toString()
        sp.edit().putString("out_seen", list.takeLast(100).joinToString(",")).apply()
    }

    // --- Heartbeat ---
    var hbEnabled: Boolean
        get() = sp.getBoolean("hb_enabled", false)
        set(v) = sp.edit().putBoolean("hb_enabled", v).apply()

    var hbUrl: String
        get() = sp.getString("hb_url", "") ?: ""
        set(v) = sp.edit().putString("hb_url", v.trim()).apply()

    /** Interval in minuten (minimaal 1) */
    var hbInterval: Int
        get() = sp.getInt("hb_interval", 15)
        set(v) = sp.edit().putInt("hb_interval", v.coerceAtLeast(1)).apply()

    var hbHeaderName: String
        get() = sp.getString("hb_hn", "") ?: ""
        set(v) = sp.edit().putString("hb_hn", v.trim()).apply()

    var hbHeaderValue: String
        get() = sp.getString("hb_hv", "") ?: ""
        set(v) = sp.edit().putString("hb_hv", v.trim()).apply()

    var hbStatus: String
        get() = sp.getString("hb_status", "Nog geen heartbeat verstuurd") ?: ""
        set(v) = sp.edit().putString("hb_status", v).apply()
}
