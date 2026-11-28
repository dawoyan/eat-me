package com.dawoyan.eatme

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

data class Meal(val id: String, val at: Instant, val zone: String, val items: List<Portion>) {
    fun json() = JSONObject().put("version", 1).put("id", id).put("at", at.toString())
        .put("zone", zone).put("items", JSONArray(items.map { it.json() }))

    companion object {
        fun read(json: JSONObject): Meal {
            val rows = json.getJSONArray("items")
            return Meal(json.getString("id"), Instant.parse(json.getString("at")),
                json.getString("zone"), (0 until rows.length()).map { Portion.read(rows.getJSONObject(it)) })
        }
    }
}

class Diary(context: Context) : SQLiteOpenHelper(context, "diary.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE meals (id TEXT PRIMARY KEY, timestamp INTEGER NOT NULL, snapshot TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Missing diary migration from $oldVersion to $newVersion")

    fun save(id: String, items: List<Portion>) {
        val previous = all().find { it.id == id }
        val meal = Meal(id, previous?.at ?: Instant.now(), previous?.zone ?: ZoneId.systemDefault().id, items)
        val row = ContentValues().apply {
            put("id", id)
            put("timestamp", meal.at.toEpochMilli())
            put("snapshot", meal.json().toString())
        }
        check(writableDatabase.insertWithOnConflict("meals", null, row, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    fun all(): List<Meal> =
        readableDatabase.query("meals", arrayOf("snapshot"), null, null, null, null, "timestamp DESC").use {
            buildList {
                while (it.moveToNext()) add(Meal.read(JSONObject(it.getString(0))))
            }
        }

    fun delete(id: String) { writableDatabase.delete("meals", "id = ?", arrayOf(id)) }
    fun clear() { writableDatabase.delete("meals", null, null) }
}
