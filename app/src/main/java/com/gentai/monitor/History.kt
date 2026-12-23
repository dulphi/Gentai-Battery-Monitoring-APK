package com.gentai.monitor

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * history.db: a straight port of serve.js's history database. Readings are summarised into one row per
 * 30 minutes (avg/min/max + energy in/out), about 48 rows a day. The bucket in progress is saved every
 * 5 minutes and when the service stops, so a restart loses at most a few minutes.
 */
class History(ctx: Context) : SQLiteOpenHelper(ctx, "history.db", null, 1) {
    companion object {
        const val BUCKET_MS = 30 * 60 * 1000L
        val COLS = listOf(
            "t", "samples", "v_avg", "v_min", "v_max", "i_avg", "i_min", "i_max", "p_avg",
            "soc_avg", "soc_min", "soc_max", "soc_end", "temp_max", "cell_delta", "in_ah", "in_wh", "out_ah", "out_wh",
        )
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS history (
                t INTEGER PRIMARY KEY,
                samples INTEGER NOT NULL,
                v_avg REAL, v_min REAL, v_max REAL,
                i_avg REAL, i_min REAL, i_max REAL,
                p_avg REAL,
                soc_avg REAL, soc_min REAL, soc_max REAL, soc_end REAL,
                temp_max REAL, cell_delta REAL,
                in_ah REAL, in_wh REAL, out_ah REAL, out_wh REAL
            )""",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    private class Stat(var s: Double, var n: Int, var lo: Double?, var hi: Double?) {
        fun add(x: Double?) {
            if (x == null) return
            s += x; n++
            lo = lo?.let { minOf(it, x) } ?: x
            hi = hi?.let { maxOf(it, x) } ?: x
        }

        fun avg(): Double? = if (n > 0) s / n else null

        companion object {
            fun of(avg: Double?, lo: Double?, hi: Double?, n: Int) =
                Stat(if (avg == null) 0.0 else avg * n, if (avg == null) 0 else n, lo, hi)
        }
    }

    private class Acc(
        val t: Long, var n: Int,
        val v: Stat, val i: Stat, val p: Stat, val soc: Stat, var socEnd: Double?,
        var tempMax: Double?, var cellDelta: Double?,
        var inAh: Double, var inWh: Double, var outAh: Double, var outWh: Double,
    ) {
        var dirty = false
    }

    private var acc: Acc? = null
    private var lastPointT = 0L
    private var lastSave = 0L

    private fun Cursor.d(col: String): Double? = getColumnIndex(col).let { if (it < 0 || isNull(it)) null else getDouble(it) }

    private fun newAcc(t: Long): Acc {
        // Resume a bucket already in the database (app restarted mid-bucket) instead of overwriting it.
        readableDatabase.rawQuery("SELECT * FROM history WHERE t = ?", arrayOf(t.toString())).use { c ->
            if (c.moveToFirst()) {
                val n = c.getInt(c.getColumnIndexOrThrow("samples"))
                return Acc(
                    t, n,
                    Stat.of(c.d("v_avg"), c.d("v_min"), c.d("v_max"), n),
                    Stat.of(c.d("i_avg"), c.d("i_min"), c.d("i_max"), n),
                    Stat.of(c.d("p_avg"), null, null, n),
                    Stat.of(c.d("soc_avg"), c.d("soc_min"), c.d("soc_max"), n), c.d("soc_end"),
                    c.d("temp_max"), c.d("cell_delta"),
                    c.d("in_ah") ?: 0.0, c.d("in_wh") ?: 0.0, c.d("out_ah") ?: 0.0, c.d("out_wh") ?: 0.0,
                )
            }
        }
        return Acc(t, 0, Stat(0.0, 0, null, null), Stat(0.0, 0, null, null), Stat(0.0, 0, null, null), Stat(0.0, 0, null, null),
            null, null, null, 0.0, 0.0, 0.0, 0.0)
    }

    private fun accRow(a: Acc): Map<String, Any?> = mapOf(
        "t" to a.t, "samples" to a.n,
        "v_avg" to a.v.avg(), "v_min" to a.v.lo, "v_max" to a.v.hi,
        "i_avg" to a.i.avg(), "i_min" to a.i.lo, "i_max" to a.i.hi, "p_avg" to a.p.avg(),
        "soc_avg" to a.soc.avg(), "soc_min" to a.soc.lo, "soc_max" to a.soc.hi, "soc_end" to a.socEnd,
        "temp_max" to a.tempMax, "cell_delta" to a.cellDelta,
        "in_ah" to a.inAh, "in_wh" to a.inWh, "out_ah" to a.outAh, "out_wh" to a.outWh,
    )

    private fun saveAcc() {
        val a = acc ?: return
        if (!a.dirty || a.n == 0) return
        try {
            val cv = ContentValues()
            for ((k, v) in accRow(a)) when (v) {
                null -> cv.putNull(k)
                is Long -> cv.put(k, v)
                is Int -> cv.put(k, v)
                is Double -> cv.put(k, v)
            }
            writableDatabase.insertWithOnConflict("history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            a.dirty = false
            lastSave = System.currentTimeMillis()
        } catch (e: Exception) {
            Log.w("History", "Could not save history", e)
        }
    }

    private fun num(o: JSONObject?, k: String): Double? {
        if (o == null || !o.has(k) || o.isNull(k)) return null
        return (o.opt(k) as? Number)?.toDouble()?.takeIf { it.isFinite() }
    }

    private fun nums(o: JSONObject?, k: String): List<Double> {
        val a = o?.optJSONArray(k) ?: return emptyList()
        return (0 until a.length()).mapNotNull { (a.opt(it) as? Number)?.toDouble()?.takeIf { d -> d.isFinite() } }
    }

    @Synchronized
    fun record(pt: JSONObject, data: JSONObject?) {
        if (pt.optBoolean("demo")) return   // simulated demo data is never stored
        val t = pt.optLong("t", 0)
        if (t <= 0) return
        val bucket = t / BUCKET_MS * BUCKET_MS
        if (acc != null && acc!!.t != bucket) {
            saveAcc(); acc = null
        }
        val a = acc ?: newAcc(bucket).also { acc = it }
        val current = num(pt, "current")
        val voltage = num(pt, "voltage")
        val power = num(pt, "power")
        val soc = num(pt, "soc")
        // Energy: integrate the net current. Positive = charged in, negative = discharged out.
        // Gaps over 30 s (battery out of range) are not bridged.
        if (lastPointT > 0 && t > lastPointT && current != null) {
            val h = minOf(t - lastPointT, 30_000L) / 3.6e6
            val p = power ?: ((voltage ?: 0.0) * current)
            if (current > 0) {
                a.inAh += current * h; a.inWh += p * h
            } else if (current < 0) {
                a.outAh -= current * h; a.outWh -= p * h
            }
        }
        lastPointT = t
        a.n++; a.dirty = true
        a.v.add(voltage); a.i.add(current); a.p.add(power); a.soc.add(soc)
        if (soc != null) a.socEnd = soc
        val temps = nums(data, "temps")
        if (temps.isNotEmpty()) a.tempMax = maxOf(a.tempMax ?: Double.NEGATIVE_INFINITY, temps.max())
        val cells = nums(data, "cells")
        if (cells.size > 1) a.cellDelta = maxOf(a.cellDelta ?: 0.0, (cells.max() - cells.min()) * 1000)
    }

    /** Call about once a minute: closes a finished bucket and checkpoints the one in progress. */
    @Synchronized
    fun tick() {
        val a = acc ?: return
        val now = System.currentTimeMillis()
        if (now >= a.t + BUCKET_MS) {
            saveAcc(); acc = null
        } else if (now - lastSave >= 5 * 60 * 1000L) {
            saveAcc()
        }
    }

    @Synchronized
    fun flush() = saveAcc()

    @Synchronized
    fun query(from: Long, to: Long): JSONObject {
        val rows = mutableListOf<JSONObject>()
        readableDatabase.rawQuery("SELECT * FROM history WHERE t >= ? AND t < ? ORDER BY t", arrayOf(from.toString(), to.toString())).use { c ->
            while (c.moveToNext()) {
                val r = JSONObject()
                for (col in COLS) {
                    val i = c.getColumnIndex(col)
                    when {
                        i < 0 || c.isNull(i) -> r.put(col, JSONObject.NULL)
                        col == "t" || col == "samples" -> r.put(col, c.getLong(i))
                        else -> r.put(col, c.getDouble(i))
                    }
                }
                rows.add(r)
            }
        }
        val a = acc
        if (a != null && a.n > 0 && a.t >= from && a.t < to) {   // include the half hour in progress, live
            val live = JSONObject()
            accRow(a).forEach { (k, v) -> live.put(k, v ?: JSONObject.NULL) }
            val i = rows.indexOfFirst { it.optLong("t") == a.t }
            if (i >= 0) rows[i] = live else rows.add(live)
        }
        return JSONObject().put("bucketMs", BUCKET_MS).put("rows", JSONArray(rows))
    }
}
