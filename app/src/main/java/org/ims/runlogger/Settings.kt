package org.ims.runlogger

import android.content.Context
import android.content.SharedPreferences
import org.ims.runlogger.core.SmsField
import org.ims.runlogger.core.Units

/** All settings live on the phone only (SharedPreferences). The IMS PIN is stored here and sent only to the IMS server. */
class Settings(ctx: Context) {
    private val p: SharedPreferences = ctx.applicationContext.getSharedPreferences("ims", Context.MODE_PRIVATE)

    var h10Mac: String? get() = p.getString("h10Mac", null); set(v) = p.edit().putString("h10Mac", v).apply()
    var h10Name: String? get() = p.getString("h10Name", null); set(v) = p.edit().putString("h10Name", v).apply()
    var strydMac: String? get() = p.getString("strydMac", null); set(v) = p.edit().putString("strydMac", v).apply()
    var strydName: String? get() = p.getString("strydName", null); set(v) = p.edit().putString("strydName", v).apply()

    /** Second Stryd (optional): the first is the LEFT foot, this one the RIGHT foot. */
    var stryd2Mac: String? get() = p.getString("stryd2Mac", null); set(v) = p.edit().putString("stryd2Mac", v).apply()
    var stryd2Name: String? get() = p.getString("stryd2Name", null); set(v) = p.edit().putString("stryd2Name", v).apply()
    var stryd2Battery: Int get() = p.getInt("stryd2Battery", -1); set(v) = p.edit().putInt("stryd2Battery", v).apply()

    var units: Units get() = if (p.getString("units", "mi") == "km") Units.KM else Units.MILES
        set(v) = p.edit().putString("units", if (v == Units.KM) "km" else "mi").apply()
    var gps: Boolean get() = p.getBoolean("gps", false); set(v) = p.edit().putBoolean("gps", v).apply()
    var autoPause: Boolean get() = p.getBoolean("autoPause", false); set(v) = p.edit().putBoolean("autoPause", v).apply()

    var server: String get() = p.getString("server", "192.168.1.190:8765")!!; set(v) = p.edit().putString("server", v.trim()).apply()
    var pin: String get() = p.getString("pin", "")!!; set(v) = p.edit().putString("pin", v.trim()).apply()
    var keepDays: Int get() = p.getInt("keepDays", 30); set(v) = p.edit().putInt("keepDays", v).apply()
    var cookie: String? get() = p.getString("cookie", null); set(v) = p.edit().putString("cookie", v).apply()
    var lastSync: Long get() = p.getLong("lastSync", 0L); set(v) = p.edit().putLong("lastSync", v).apply()
    var lastSyncMessage: String get() = p.getString("lastSyncMessage", "") ?: ""; set(v) = p.edit().putString("lastSyncMessage", v).apply()
    var lastRecovered: String? get() = p.getString("lastRecovered", null); set(v) = p.edit().putString("lastRecovered", v).apply()
    var helpShown: Boolean get() = p.getBoolean("helpShown", false); set(v) = p.edit().putBoolean("helpShown", v).apply()

    // ---- split texts
    var smsOn: Boolean get() = p.getBoolean("smsOn", false); set(v) = p.edit().putBoolean("smsOn", v).apply()
    var smsRecipients: List<String> get() = (p.getString("smsRecipients", "") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = p.edit().putString("smsRecipients", v.take(5).joinToString(",")).apply()
    var splitByDistance: Boolean get() = p.getBoolean("splitByDistance", true); set(v) = p.edit().putBoolean("splitByDistance", v).apply()
    /** Split length in the chosen units (1 = every mile / km, 2.5 = every 2.5). */
    var splitLength: Double get() = java.lang.Double.longBitsToDouble(p.getLong("splitLength", java.lang.Double.doubleToLongBits(1.0)))
        set(v) = p.edit().putLong("splitLength", java.lang.Double.doubleToLongBits(v)).apply()
    var splitMinutes: Int get() = p.getInt("splitMinutes", 10); set(v) = p.edit().putInt("splitMinutes", v).apply()
    var smsFields: List<SmsField> get() {
            val s = p.getString("smsFields", null) ?: return listOf(SmsField.SPLIT_NUMBER, SmsField.ELAPSED, SmsField.SPLIT_TIME, SmsField.HR, SmsField.SPLIT_POWER, SmsField.PHONE_BATTERY)
            return s.split(',').mapNotNull { n -> SmsField.values().firstOrNull { it.name == n } }
        }
        set(v) = p.edit().putString("smsFields", v.joinToString(",") { it.name }).apply()
    /** Race mode: no syncing while the phone is out, texting only. The radios themselves are switched in the phone's own settings. */
    /** Last battery readings (percent, -1 = never seen), kept so the home screen can show them between runs. */
    var h10Battery: Int get() = p.getInt("h10Battery", -1); set(v) = p.edit().putInt("h10Battery", v).apply()
    var strydBattery: Int get() = p.getInt("strydBattery", -1); set(v) = p.edit().putInt("strydBattery", v).apply()
    var batteryTime: Long get() = p.getLong("batteryTime", 0L); set(v) = p.edit().putLong("batteryTime", v).apply()
    var autoUpdate: Boolean get() = p.getBoolean("autoUpdate", true); set(v) = p.edit().putBoolean("autoUpdate", v).apply()
    var raceMode: Boolean get() = p.getBoolean("raceMode", false); set(v) = p.edit().putBoolean("raceMode", v).apply()
}
