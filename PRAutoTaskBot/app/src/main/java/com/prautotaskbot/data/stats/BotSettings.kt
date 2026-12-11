package com.prautotaskbot.data.stats

import android.content.Context
import android.content.SharedPreferences
import kotlin.random.Random

/**
 * Lama jeda istirahat bot (dalam detik). Angka bawaan sama persis dengan yang dipakai bot sebelumnya,
 * jadi kalau pengguna tidak mengubah apa-apa, perilaku bot tidak berubah.
 */
object BotSettings {

    private const val FILE = "bot_settings"

    const val SHORT_MIN_DEF = 120   // jeda tiap 10 misi: 2 menit
    const val SHORT_MAX_DEF = 210   // sampai 3,5 menit
    const val LONG_MIN_DEF = 300    // jeda tiap 30 misi: 5 menit
    const val LONG_MAX_DEF = 600    // sampai 10 menit

    private fun prefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun shortRange(c: Context): Pair<Int, Int> = range(c, "short", SHORT_MIN_DEF, SHORT_MAX_DEF)
    fun longRange(c: Context): Pair<Int, Int> = range(c, "long", LONG_MIN_DEF, LONG_MAX_DEF)

    fun setShortRange(c: Context, minSec: Int, maxSec: Int) = save(c, "short", minSec, maxSec)
    fun setLongRange(c: Context, minSec: Int, maxSec: Int) = save(c, "long", minSec, maxSec)

    fun resetAll(c: Context) {
        prefs(c).edit().clear().apply()
    }

    fun randomShortBreakMs(c: Context): Long = randomMs(shortRange(c))
    fun randomLongBreakMs(c: Context): Long = randomMs(longRange(c))

    private fun range(c: Context, key: String, defMin: Int, defMax: Int): Pair<Int, Int> {
        val p = prefs(c)
        val lo = p.getInt("${key}_min", defMin)
        val hi = p.getInt("${key}_max", defMax)
        return if (lo <= hi) lo to hi else hi to lo
    }

    private fun save(c: Context, key: String, minSec: Int, maxSec: Int) {
        val lo = minOf(minSec, maxSec)
        val hi = maxOf(minSec, maxSec)
        prefs(c).edit().putInt("${key}_min", lo).putInt("${key}_max", hi).apply()
    }

    private fun randomMs(r: Pair<Int, Int>): Long {
        val lo = r.first * 1000L
        val hi = r.second * 1000L
        return if (hi <= lo) lo else Random.nextLong(lo, hi)
    }
}
