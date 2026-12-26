package dev.aditya.tamper_guard

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Rules, watches and what to do when the admin is asked to deactivate: held
 * in memory for the service and in preferences for the next process, so the
 * guard works before any Flutter engine has started.
 */
internal object GuardStore {
    private const val PREFS = "tamper_guard"
    private const val RULES = "rules"
    private const val WATCHES = "watches"
    private const val BROWSERS = "browsers"
    private const val NEVER = -1L
    private const val SHOWS_ADDRESS = "shows_address:"
    private const val WARNING = "admin_warning"
    private const val DISABLE_ACTION = "admin_disable_action"
    private const val DISABLE_SHIELD = "admin_disable_shield"

    @Volatile private var rules: List<GuardRule>? = null
    @Volatile private var watches: List<TextWatch>? = null
    @Volatile private var browsers: Set<String>? = null

    fun rules(context: Context): List<GuardRule> = rules ?: load(context, RULES) {
        GuardRule.fromJson(it)
    }.also { rules = it }

    // The service reads these on its own thread while Dart replaces them.
    @Synchronized
    fun watches(context: Context): List<TextWatch> = watches ?: load(context, WATCHES) {
        TextWatch.fromJson(it)
    }.also { watches = it }

    /** The packages whose address is streamed. */
    @Synchronized
    fun browsers(context: Context): Set<String> =
        browsers ?: prefs(context).getStringSet(BROWSERS, null).orEmpty().also { browsers = it }

    fun saveRules(context: Context, value: List<GuardRule>) {
        rules = value
        prefs(context).edit().putString(RULES, JSONArray(value.map { it.toJson() }).toString()).apply()
    }

    @Synchronized
    fun saveWatches(context: Context, value: List<TextWatch>) {
        watches = value
        prefs(context).edit().putString(WATCHES, JSONArray(value.map { it.toJson() }).toString()).apply()
    }

    @Synchronized
    fun saveBrowsers(context: Context, value: Set<String>) {
        browsers = value
        prefs(context).edit().putStringSet(BROWSERS, value).apply()
    }

    /** Whether an address has been read in this version of a browser. */
    fun showsAddress(context: Context, packageName: String): Boolean =
        prefs(context).getLong(SHOWS_ADDRESS + packageName, NEVER) == updatedAt(context, packageName)

    fun saveShowsAddress(context: Context, packageName: String) {
        prefs(context).edit()
            .putLong(SHOWS_ADDRESS + packageName, updatedAt(context, packageName))
            .apply()
    }

    // An update can redesign the toolbar and take the address away.
    private fun updatedAt(context: Context, packageName: String): Long = try {
        context.packageManager.getPackageInfo(packageName, 0).lastUpdateTime
    } catch (_: PackageManager.NameNotFoundException) {
        0
    }

    fun warning(context: Context): String? = prefs(context).getString(WARNING, null)

    fun saveWarning(context: Context, value: String?) {
        prefs(context).edit().putString(WARNING, value).apply()
    }

    fun disableAction(context: Context): GuardAction =
        GuardAction.valueOf(prefs(context).getString(DISABLE_ACTION, GuardAction.NONE.name)!!)

    fun disableShieldMillis(context: Context): Long = prefs(context).getLong(DISABLE_SHIELD, 0)

    fun saveDisableAction(context: Context, action: GuardAction, shieldMillis: Long) {
        prefs(context).edit()
            .putString(DISABLE_ACTION, action.name)
            .putLong(DISABLE_SHIELD, shieldMillis)
            .apply()
    }

    private fun <T> load(context: Context, key: String, parse: (JSONObject) -> T): List<T> {
        val array = JSONArray(prefs(context).getString(key, "[]"))
        return (0 until array.length()).map { parse(array.getJSONObject(it)) }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
