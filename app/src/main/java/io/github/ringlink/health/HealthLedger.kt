package io.github.ringlink.health

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * A separate database keeps this installation's Health Connect receipts out of portable
 * backups. The source tables remain immutable during export. A receipt only becomes visible
 * after its complete batch succeeds. Losing this cache replays stable IDs, never deletes data.
 */
internal class HealthLedger private constructor(context: Context) :
    SQLiteOpenHelper(context, "health-receipts.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE receipt(
               id TEXT PRIMARY KEY, metric TEXT NOT NULL, ring TEXT NOT NULL,
               started INTEGER NOT NULL, ended INTEGER NOT NULL, version INTEGER NOT NULL,
               signature TEXT NOT NULL, samples INTEGER NOT NULL)""",
        )
        db.execSQL("CREATE INDEX receipt_by_time ON receipt(metric, started)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Unknown Health Connect receipt database version")

    fun receipts(kind: Metric, from: Long, until: Long): Map<String, Receipt> {
        val result = mutableMapOf<String, Receipt>()
        // Include a day either side for clock corrections. Scope deletion separately.
        readableDatabase.rawQuery(
            "SELECT id,ring,started,ended,version,signature,samples FROM receipt " +
                "WHERE metric=? AND started BETWEEN ? AND ?",
            arrayOf(kind.name, (from - DAY).toString(), (until + DAY).toString()),
        ).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                result[id] = Receipt(
                    id, rows.getString(1), rows.getLong(2), rows.getLong(3), rows.getLong(4),
                    rows.getString(5), rows.getInt(6),
                )
            }
        }
        return result
    }

    fun commit(metric: Metric, saved: List<Receipt>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement("INSERT OR REPLACE INTO receipt VALUES (?,?,?,?,?,?,?,?)").use { stmt ->
                for (r in saved) {
                    stmt.bindString(1, r.id)
                    stmt.bindString(2, metric.name)
                    stmt.bindString(3, r.ring)
                    stmt.bindLong(4, r.start)
                    stmt.bindLong(5, r.end)
                    stmt.bindLong(6, r.version)
                    stmt.bindString(7, r.fingerprint)
                    stmt.bindLong(8, r.samples.toLong())
                    stmt.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun retire(ids: List<String>) {
        ids.forEach { writableDatabase.delete("receipt", "metric=? AND id=?", arrayOf(Metric.SLEEP.name, it)) }
    }

    companion object {
        @Volatile private var instance: HealthLedger? = null

        fun get(context: Context): HealthLedger = instance ?: synchronized(this) {
            instance ?: HealthLedger(context.applicationContext).also { instance = it }
        }
    }
}
