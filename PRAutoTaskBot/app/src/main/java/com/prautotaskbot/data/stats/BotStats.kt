package com.prautotaskbot.data.stats

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Catatan hasil kerja bot per layar (A, B, atau S kalau bot jalan di satu layar saja).
 * Hanya mencatat, tidak mempengaruhi cara kerja bot.
 * - Misi: ditambah tiap satu misi selesai.
 * - Uang: jumlah penarikan saldo yang dikonfirmasi bot.
 */
object BotStats {

    private const val FILE = "bot_stats"
    private const val MICRO = 10_000.0   // uang disimpan dalam 1/10.000 dolar supaya tidak ada selisih pembulatan

    class Snapshot(
        val tasksToday: Int,
        val tasksTotal: Int,
        val usdToday: Double,
        val usdTotal: Double
    )

    private fun prefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun today(): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    /** Hitungan lama (sebelum fitur ini ada) dipakai sebagai angka awal sepanjang masa. */
    private fun legacyTasks(c: Context, tag: String): Int =
        c.applicationContext.getSharedPreferences("bot_state", Context.MODE_PRIVATE).getInt("igDone_$tag", 0)

    private fun rollDay(p: SharedPreferences, tag: String) {
        val d = today()
        if (p.getString("day_$tag", null) != d) {
            p.edit()
                .putString("day_$tag", d)
                .putInt("tasks_day_$tag", 0)
                .putLong("usd_day_$tag", 0L)
                .apply()
        }
    }

    @Synchronized
    fun recordTask(c: Context, tag: String) {
        val p = prefs(c)
        ensureSince(p)
        rollDay(p, tag)
        val total = p.getInt("tasks_total_$tag", legacyTasks(c, tag)) + 1
        p.edit()
            .putInt("tasks_day_$tag", p.getInt("tasks_day_$tag", 0) + 1)
            .putInt("tasks_total_$tag", total)
            .apply()
    }

    @Synchronized
    fun recordWithdraw(c: Context, tag: String, usd: Double) {
        if (usd <= 0.0) return
        val p = prefs(c)
        ensureSince(p)
        rollDay(p, tag)
        val micro = (usd * MICRO).roundToLong()
        p.edit()
            .putLong("usd_day_$tag", p.getLong("usd_day_$tag", 0L) + micro)
            .putLong("usd_total_$tag", p.getLong("usd_total_$tag", 0L) + micro)
            .apply()
    }

    @Synchronized
    fun read(c: Context, tag: String): Snapshot {
        val p = prefs(c)
        ensureSince(p)
        val sameDay = p.getString("day_$tag", null) == today()
        return Snapshot(
            tasksToday = if (sameDay) p.getInt("tasks_day_$tag", 0) else 0,
            tasksTotal = p.getInt("tasks_total_$tag", legacyTasks(c, tag)),
            usdToday = if (sameDay) p.getLong("usd_day_$tag", 0L) / MICRO else 0.0,
            usdTotal = p.getLong("usd_total_$tag", 0L) / MICRO
        )
    }

    /** Layar yang ditampilkan: A dan B selalu ada, S (satu layar) hanya kalau pernah dipakai. */
    fun tags(c: Context): List<String> {
        val s = read(c, "S")
        return if (s.tasksTotal > 0 || s.usdTotal > 0.0) listOf("A", "B", "S") else listOf("A", "B")
    }

    /** Kapan pencatatan dimulai (waktu pertama kali versi ini dibuka). */
    fun since(c: Context): Long {
        val p = prefs(c)
        ensureSince(p)
        return p.getLong("since", System.currentTimeMillis())
    }

    private fun ensureSince(p: SharedPreferences) {
        if (!p.contains("since")) p.edit().putLong("since", System.currentTimeMillis()).apply()
    }
}
