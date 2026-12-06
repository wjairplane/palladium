package app.palladium.browser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class Bookmark(val url: String, val title: String)
class Visit(val url: String, val title: String, val time: Long)

/** Simple persistent storage for settings, bookmarks, history and open tabs. */
class Store(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("palladium", Context.MODE_PRIVATE)

    var homePage: String get() = prefs.getString("home", "about:home")!!; set(v) = prefs.edit().putString("home", v).apply()
    var searchEngine: String get() = prefs.getString("search", "https://html.duckduckgo.com/html/?q=%s")!!; set(v) = prefs.edit().putString("search", v).apply()
    var javascript: Boolean get() = prefs.getBoolean("js", false); set(v) = prefs.edit().putBoolean("js", v).apply()
    var darkMode: Boolean get() = prefs.getBoolean("dark", false); set(v) = prefs.edit().putBoolean("dark", v).apply()
    /** Profile slow page loads into the diagnostics log (on by default: the CI builds are for testing). */
    var profiler: Boolean get() = prefs.getBoolean("profiler", true); set(v) = prefs.edit().putBoolean("profiler", v).apply()
    var desktopMode: Boolean get() = prefs.getBoolean("desktop", false); set(v) = prefs.edit().putBoolean("desktop", v).apply()

    fun bookmarks(): List<Bookmark> = arr("bookmarks").map { Bookmark(it.getString("u"), it.optString("t")) }
    fun addBookmark(url: String, title: String) { val l = bookmarks().filter { it.url != url } + Bookmark(url, title); save("bookmarks", l.map { JSONObject().put("u", it.url).put("t", it.title) }) }
    fun removeBookmark(url: String) = save("bookmarks", bookmarks().filter { it.url != url }.map { JSONObject().put("u", it.url).put("t", it.title) })
    fun isBookmarked(url: String) = bookmarks().any { it.url == url }

    fun history(): List<Visit> = arr("history").map { Visit(it.getString("u"), it.optString("t"), it.optLong("w")) }
    fun addVisit(url: String, title: String) {
        if (url.startsWith("about:") || url.startsWith("data:")) return
        val l = (listOf(Visit(url, title, System.currentTimeMillis())) + history().filter { it.url != url }).take(500)
        save("history", l.map { JSONObject().put("u", it.url).put("t", it.title).put("w", it.time) })
    }
    fun clearHistory() = prefs.edit().remove("history").apply()

    fun savedTabs(): List<String> = prefs.getString("tabs", null)?.let { s -> JSONArray(s).let { a -> (0 until a.length()).map { a.getString(it) } } } ?: emptyList()
    fun saveTabs(urls: List<String>) = prefs.edit().putString("tabs", JSONArray(urls).toString()).apply()

    /** Android download-manager ids of the files this app downloaded (newest last), for the Downloads screen. */
    fun downloadIds(): List<Long> = (prefs.getString("downloads", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }
    fun addDownload(id: Long) = prefs.edit().putString("downloads", (downloadIds() + id).takeLast(200).joinToString(",")).apply()

    fun cookies(): String? = prefs.getString("cookies", null)
    fun saveCookies(json: String) = prefs.edit().putString("cookies", json).apply()

    private fun arr(k: String): List<JSONObject> = prefs.getString(k, null)?.let { s -> JSONArray(s).let { a -> (0 until a.length()).map { a.getJSONObject(it) } } } ?: emptyList()
    private fun save(k: String, l: List<JSONObject>) = prefs.edit().putString(k, JSONArray(l).toString()).apply()
}
