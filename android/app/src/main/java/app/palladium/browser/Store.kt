package app.palladium.browser

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Entry(val title: String, val url: String)

/** Bookmarks and history in a small SQLite database. */
class Store(context: Context) : SQLiteOpenHelper(context, "palladium.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE bookmarks (url TEXT PRIMARY KEY, title TEXT, added INTEGER)")
        db.execSQL("CREATE TABLE history (url TEXT PRIMARY KEY, title TEXT, visited INTEGER)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    fun addBookmark(title: String, url: String) = put("bookmarks", "added", title, url)

    fun removeBookmark(url: String) {
        writableDatabase.delete("bookmarks", "url = ?", arrayOf(url))
    }

    fun isBookmarked(url: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM bookmarks WHERE url = ?", arrayOf(url)).use { it.moveToFirst() }

    fun bookmarks(): List<Entry> = list("bookmarks", "added")

    fun recordVisit(title: String, url: String) = put("history", "visited", title, url)

    fun history(limit: Int = 200): List<Entry> = list("history", "visited", limit)

    fun clearHistory() {
        writableDatabase.delete("history", null, null)
    }

    private fun put(table: String, timeCol: String, title: String, url: String) {
        val values = ContentValues().apply {
            put("url", url)
            put("title", title.ifBlank { url })
            put(timeCol, System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun list(table: String, orderCol: String, limit: Int = 1000): List<Entry> {
        val out = ArrayList<Entry>()
        readableDatabase.rawQuery(
            "SELECT title, url FROM $table ORDER BY $orderCol DESC LIMIT $limit", null
        ).use { while (it.moveToNext()) out.add(Entry(it.getString(0), it.getString(1))) }
        return out
    }
}
