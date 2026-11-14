package app.palladium.engine.net

/**
 * `localStorage` or `sessionStorage` of one origin: strings by string, in memory only, at most [QUOTA] characters of keys and values
 * together (browsers allow about 5 MB). Shared by the page's scripts and by later pages of the same origin, so synchronized.
 */
class StorageArea {
    private val map = LinkedHashMap<String, String>()
    private var chars = 0L
    @Synchronized fun get(key: String): String? = map[key]
    @Synchronized fun has(key: String) = map.containsKey(key)
    @Synchronized fun size() = map.size
    @Synchronized fun keys(): List<String> = map.keys.toList()
    @Synchronized fun key(i: Int): String? = map.keys.elementAtOrNull(i)
    /** False if the new value would take the area past [QUOTA] (nothing changes then). */
    @Synchronized fun set(key: String, value: String): Boolean {
        val old = map[key]
        val next = chars - (if (old != null) key.length + old.length else 0) + key.length + value.length
        if (next > QUOTA) return false
        map[key] = value; chars = next
        return true
    }
    @Synchronized fun remove(key: String) { map.remove(key)?.let { chars -= key.length + it.length } }
    @Synchronized fun clear() { map.clear(); chars = 0 }
    companion object { const val QUOTA = 5L * 1024 * 1024 }
}

/**
 * The areas of a storage kind by origin. Never written to disk: a [localStorage store][HttpClient.storage] lives as long as the session
 * (the app's one [HttpClient] for normal tabs, a separate one for private tabs, so private pages share nothing with normal ones), a
 * tab's sessionStorage as long as the tab.
 */
class WebStorage {
    private val areas = java.util.concurrent.ConcurrentHashMap<String, StorageArea>()
    fun area(origin: String): StorageArea = areas.computeIfAbsent(origin) { StorageArea() }
    fun clear() = areas.clear()
}
