package com.prautotaskbot.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.prautotaskbot.ScreenCapturePermissionActivity
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.random.Random
import com.prautotaskbot.data.stats.BotSettings
import com.prautotaskbot.data.stats.BotStats

/**
 * Bot otomatis tugas "Ikuti di TikTok" dan "Ikuti di Instagram" di PR.SOCIAL.
 * Urutan prioritas: (1) "Tugas sedang dikerjakan", (2) TikTok, (3) Instagram.
 * Jeda 10 misi dan jeda tambahan setelah batas situs berlaku khusus Instagram.
 * Cara kerja: potret layar -> baca tulisan (OCR, di HP, tanpa internet) -> ketuk posisi tulisan.
 * Tidak bergantung pada browser mana pun.
 */
class AutomationService : AccessibilityService() {

    private enum class Phase { LIST, IN_INSTAGRAM, IG_CLICKED, RETURNING, CHECKING }

    private enum class Platform(val label: String, val rowKey: String, val domain: String) {
        TIKTOK("TikTok", "ikuti di tiktok", "tiktok.com"),
        INSTAGRAM("Instagram", "ikuti di instagram", "instagram.com")
    }

    private class OcrWord(val raw: String, val rect: Rect) {
        val norm: String = raw.lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    private class OcrLine(val text: String, val rect: Rect, val words: List<OcrWord>) {
        val norm: String = text.lowercase().replace(Regex("\\s+"), " ").trim()
    }

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Main + job)
    private var loopJob: Job? = null
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private var windowManager: WindowManager? = null
    private var overlay: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var toggleView: TextView? = null
    private var statusView: TextView? = null
    private var pocketView: TextView? = null
    private var shieldView: View? = null
    private var shieldParams: WindowManager.LayoutParams? = null
    private var pocketMode = false
    private val shieldRestore = Runnable { setShieldTouchable(pocketMode) }

    private var enabled = false
    private var phase = Phase.LIST
    private var phaseSince = 0L
    private var currentPkg: String? = null
    private var browserPkg: String? = null
    private var checkAttempts = 0
    private var igRetries = 0
    private var igAttempts = 0
    private var targetUser: String? = null
    private var tapY = -1
    private var verifiedFollow = false
    private var cancelAfterReturn = false
    private var idleTicks = 0
    private var lastRefreshAt = 0L
    private var nextAllowedAt = 0L
    private var doneCount = 0
    private var lastShotError = 0
    private var taskPlatform = Platform.INSTAGRAM
    private var tabTaps = 0
    private var tabTapsFor: Platform? = null
    private var blockedUntil = mutableMapOf<Platform, Long>()   // jeda dari situs / pembatasan app
    private var blockReason = mutableMapOf<Platform, String>()  // alasan jeda (ditampilkan di status supaya jelas asalnya)
    private var emptyUntil = mutableMapOf<Platform, Long>()     // misi follow platform ini habis
    private var waitingAll = false
    private var zeroTicks = mutableMapOf<Platform, Int>()   // berapa tick berturut-turut angka tab = 0
    private var loadingTicks = 0
    private var lastProfileHdr = ""            // judul profil terakhir yang sudah diproses
    private var acceptedProfileHdr: String? = null // profil beda nama dari situs yang diterima
    private var mismatchHdr = ""
    private var mismatchSince = 0L
    private var refreshAfterDone = false   // refresh web setiap satu misi selesai
    private var lastCount = mutableMapOf<Platform, Int>()      // angka di tab platform (jumlah misi)
    private var emptyAtCount = mutableMapOf<Platform, Int>()   // jumlah misi saat platform ditandai habis
    private var sheetTries = 0
    private var staleList = mutableSetOf<Platform>()   // platform yang daftarnya sudah basi karena jeda
    private var lastLikeCancelAt = 0L
    private var likeCancelTries = 0
    private var igDone = 0   // misi Instagram selesai (untuk jeda tiap 10 misi)
    private var shotSeenTicks = 0
    private var lastTabTapAt = 0L
    private var resumeTaps = 0
    private var lastResumeAt = 0L
    private var linkWaitSince = 0L
    private var taskRefreshes = 0
    private var pageLoadUntil = 0L
    private var stallSince = 0L
    private var stallMarked = false
    private var turboSite = false          // halaman tugas yang terbuka = web TurboAbonnes (bukan PR.SOCIAL)
    private var turboUrl: String? = null   // alamat halaman tugas TurboAbonnes (dibaca dari kolom alamat Chrome)
    private var igPreTapAt = 0L         // waktu tombol Ikuti Instagram pertama terlihat (untuk jeda sebelum menekan)
    private var igPreTapDelay = 0L
    private var statusText = "Siap. Tekan tombol untuk mulai."

    private class WinPair(val tag: String, val browser: String, val ig: String)

    /** Keadaan satu pekerja (satu pasangan jendela: browser + Instagram). */
    private class Worker(val pair: WinPair) {
        var phase: Phase = Phase.LIST
        var phaseSince: Long = 0L
        var checkAttempts: Int = 0
        var igRetries: Int = 0
        var igAttempts: Int = 0
        var targetUser: String? = null
        var tapY: Int = -1
        var verifiedFollow: Boolean = false
        var cancelAfterReturn: Boolean = false
        var idleTicks: Int = 0
        var lastRefreshAt: Long = 0L
        var nextAllowedAt: Long = 0L
        var taskPlatform: Platform = Platform.INSTAGRAM
        var tabTaps: Int = 0
        var tabTapsFor: Platform? = null
        var waitingAll: Boolean = false
        var loadingTicks: Int = 0
        var lastProfileHdr: String = ""
        var acceptedProfileHdr: String? = null
        var mismatchHdr: String = ""
        var mismatchSince: Long = 0L
        var refreshAfterDone: Boolean = false
        var sheetTries: Int = 0
        var lastLikeCancelAt: Long = 0L
        var likeCancelTries: Int = 0
        var igDone: Int = 0
        var shotSeenTicks: Int = 0
        var lastTabTapAt: Long = 0L
        var resumeTaps: Int = 0
        var lastResumeAt: Long = 0L
        var linkWaitSince: Long = 0L
        var taskRefreshes: Int = 0
        var pageLoadUntil: Long = 0L
        var stallSince: Long = 0L
        var igPreTapAt: Long = 0L
        var igPreTapDelay: Long = 0L
        var followSeenTicks: Int = 0
        var walletDue: Boolean = false
        var walletStep: Int = 0
        var walletStepAt: Long = 0L
        var walletStartAt: Long = 0L
        var walletCheckNext: Int = 100
        var walletRetryAt: Long = 0L
        var rowSkip: Int = 0
        var filterTaps: Int = 0
        var lastFilterTapAt: Long = 0L
        var blockedUntil: MutableMap<Platform, Long> = mutableMapOf()
        var blockReason: MutableMap<Platform, String> = mutableMapOf()
        var emptyUntil: MutableMap<Platform, Long> = mutableMapOf()
        var zeroTicks: MutableMap<Platform, Int> = mutableMapOf()
        var lastCount: MutableMap<Platform, Int> = mutableMapOf()
        var emptyAtCount: MutableMap<Platform, Int> = mutableMapOf()
        var staleList: MutableSet<Platform> = mutableSetOf()
    }

    private fun loadWorker(w: Worker) {
        phase = w.phase
        phaseSince = w.phaseSince
        checkAttempts = w.checkAttempts
        igRetries = w.igRetries
        igAttempts = w.igAttempts
        targetUser = w.targetUser
        tapY = w.tapY
        verifiedFollow = w.verifiedFollow
        cancelAfterReturn = w.cancelAfterReturn
        idleTicks = w.idleTicks
        lastRefreshAt = w.lastRefreshAt
        nextAllowedAt = w.nextAllowedAt
        taskPlatform = w.taskPlatform
        tabTaps = w.tabTaps
        tabTapsFor = w.tabTapsFor
        waitingAll = w.waitingAll
        loadingTicks = w.loadingTicks
        lastProfileHdr = w.lastProfileHdr
        acceptedProfileHdr = w.acceptedProfileHdr
        mismatchHdr = w.mismatchHdr
        mismatchSince = w.mismatchSince
        refreshAfterDone = w.refreshAfterDone
        sheetTries = w.sheetTries
        lastLikeCancelAt = w.lastLikeCancelAt
        likeCancelTries = w.likeCancelTries
        igDone = w.igDone
        shotSeenTicks = w.shotSeenTicks
        lastTabTapAt = w.lastTabTapAt
        resumeTaps = w.resumeTaps
        lastResumeAt = w.lastResumeAt
        linkWaitSince = w.linkWaitSince
        taskRefreshes = w.taskRefreshes
        pageLoadUntil = w.pageLoadUntil
        stallSince = w.stallSince
        igPreTapAt = w.igPreTapAt
        igPreTapDelay = w.igPreTapDelay
        followSeenTicks = w.followSeenTicks
        walletDue = w.walletDue
        walletStep = w.walletStep
        walletStepAt = w.walletStepAt
        walletStartAt = w.walletStartAt
        walletCheckNext = w.walletCheckNext
        walletRetryAt = w.walletRetryAt
        rowSkip = w.rowSkip
        filterTaps = w.filterTaps
        lastFilterTapAt = w.lastFilterTapAt
        blockedUntil = w.blockedUntil
        blockReason = w.blockReason
        emptyUntil = w.emptyUntil
        zeroTicks = w.zeroTicks
        lastCount = w.lastCount
        emptyAtCount = w.emptyAtCount
        staleList = w.staleList
        stallMarked = false
    }

    private fun saveWorker(w: Worker) {
        w.phase = phase
        w.phaseSince = phaseSince
        w.checkAttempts = checkAttempts
        w.igRetries = igRetries
        w.igAttempts = igAttempts
        w.targetUser = targetUser
        w.tapY = tapY
        w.verifiedFollow = verifiedFollow
        w.cancelAfterReturn = cancelAfterReturn
        w.idleTicks = idleTicks
        w.lastRefreshAt = lastRefreshAt
        w.nextAllowedAt = nextAllowedAt
        w.taskPlatform = taskPlatform
        w.tabTaps = tabTaps
        w.tabTapsFor = tabTapsFor
        w.waitingAll = waitingAll
        w.loadingTicks = loadingTicks
        w.lastProfileHdr = lastProfileHdr
        w.acceptedProfileHdr = acceptedProfileHdr
        w.mismatchHdr = mismatchHdr
        w.mismatchSince = mismatchSince
        w.refreshAfterDone = refreshAfterDone
        w.sheetTries = sheetTries
        w.lastLikeCancelAt = lastLikeCancelAt
        w.likeCancelTries = likeCancelTries
        w.igDone = igDone
        w.shotSeenTicks = shotSeenTicks
        w.lastTabTapAt = lastTabTapAt
        w.resumeTaps = resumeTaps
        w.lastResumeAt = lastResumeAt
        w.linkWaitSince = linkWaitSince
        w.taskRefreshes = taskRefreshes
        w.pageLoadUntil = pageLoadUntil
        w.stallSince = stallSince
        w.igPreTapAt = igPreTapAt
        w.igPreTapDelay = igPreTapDelay
        w.followSeenTicks = followSeenTicks
        w.walletDue = walletDue
        w.walletStep = walletStep
        w.walletStepAt = walletStepAt
        w.walletStartAt = walletStartAt
        w.walletCheckNext = walletCheckNext
        w.walletRetryAt = walletRetryAt
        w.rowSkip = rowSkip
        w.filterTaps = filterTaps
        w.lastFilterTapAt = lastFilterTapAt
        w.blockedUntil = blockedUntil
        w.blockReason = blockReason
        w.emptyUntil = emptyUntil
        w.zeroTicks = zeroTicks
        w.lastCount = lastCount
        w.emptyAtCount = emptyAtCount
        w.staleList = staleList
    }

    // ---------------------------------------------------------------- Mode jendela melayang (beberapa pasang jendela sekaligus)

    private val winPairs = listOf(
        WinPair("A", "com.chrome.beta", "com.instagram.android"),
        WinPair("B", "com.android.chrome", "com.instagram.lite")
    )
    private val workers = mutableMapOf<String, Worker>()
    private var winRound = -1
    private var winActive = false
    private var viewX = 0
    private var viewY = 0
    private var viewWidth = 0
    private var viewHeight = 0
    private var currentIgPkg = "com.instagram.android"
    private var knownRects: List<Triple<String, Rect, Int>> = emptyList()   // semua jendela pasangan yang terlihat (paket, batas, lapisan)
    private var curTargetLayer = 0

    private var curTag = ""
    private val sheetSeen = mutableMapOf<String, Pair<Long, Int>>()   // kapan & di mana judul sheet "Jenis tugas" pertama kali diam (per layar)
    private val progressAt = mutableMapOf<String, Long>()   // kapan terakhir tiap layar menyelesaikan misi
    private val healAt = mutableMapOf<String, Long>()       // kapan terakhir tiap layar direset otomatis
    private val filterGiveUp = mutableSetOf<String>()       // layar yang filter "Follow"-nya menyerah (jangan buka sheet lagi)
    private val loginSince = mutableMapOf<String, Long>()   // kapan halaman login mulai terlihat di tiap layar

    /** Halaman login (mis. setelah refresh + jaringan lag, situs minta login lalu masuk sendiri). */
    private fun looksLoginPage(lines: List<OcrLine>): Boolean = lines.any {
        val n = it.norm
        n == "masuk" || n == "login" || n == "log in" || n == "sign in" || n.startsWith("masuk ") ||
            n.contains("kata sandi") || n.contains("password") || n.contains("masuk dengan") ||
            n.contains("lanjutkan dengan") || n.contains("logging in") || n.contains("sedang masuk")
    }

    /**
     * true = halaman login & masih dalam waktu tunggu: jangan di-refresh (refresh malah mengulang proses login).
     * Setelah LOGIN_WAIT_MS tetap tidak pindah -> dianggap macet biasa (di-refresh).
     */
    private fun waitForLogin(lines: List<OcrLine>, now: Long): Boolean {
        val key = stateTag()
        if (!looksLoginPage(lines)) {
            loginSince.remove(key)
            return false
        }
        val since = loginSince.getOrPut(key) { now }
        if (now - since < LOGIN_WAIT_MS) {
            setStatus("Halaman login, menunggu masuk otomatis (${fmtDur(now - since)})…")
            return true
        }
        return false
    }
    private var curTargetPkg = ""
    private fun workerTag(): String = curTag

    private fun viewW(): Int = if (winActive) viewWidth else resources.displayMetrics.widthPixels
    private fun viewH(): Int = if (winActive) viewHeight else resources.displayMetrics.heightPixels

    /** Pasangan jendela melayang (browser + Instagram) yang sama-sama terlihat. Kosong = pakai mode layar penuh biasa. */
    private fun findWindowPairs(): List<Triple<WinPair, Rect, Rect>> {
        val ws = try { windows } catch (e: Exception) { null }
        if (ws.isNullOrEmpty()) return emptyList()
        val sw = resources.displayMetrics.widthPixels
        val sh = resources.displayMetrics.heightPixels
        val found = mutableMapOf<String, Rect>()
        val layers = mutableMapOf<String, Int>()
        for (w in ws) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val pkg = try { w.root?.packageName?.toString() } catch (e: Exception) { null } ?: continue
            val r = Rect()
            w.getBoundsInScreen(r)
            if (r.width() >= sw * 0.9 && r.height() >= sh * 0.9) continue   // layar penuh = bukan jendela melayang
            if (!found.containsKey(pkg)) {
                found[pkg] = r
                layers[pkg] = w.layer
            }
        }
        knownRects = found.entries.map { Triple(it.key, it.value, layers[it.key] ?: 0) }
        val out = ArrayList<Triple<WinPair, Rect, Rect>>()
        for (p in winPairs) {
            val b = found[p.browser]
            val i = found[p.ig]
            if (b != null && i != null) out.add(Triple(p, b, i))
        }
        return out
    }

    private fun cropTo(bmp: Bitmap, r: Rect): Rect? {
        val x = r.left.coerceIn(0, bmp.width - 1)
        val y = r.top.coerceIn(0, bmp.height - 1)
        val w = minOf(r.right, bmp.width) - x
        val h = minOf(r.bottom, bmp.height) - y
        return if (w < 120 || h < 120) null else Rect(x, y, x + w, y + h)
    }

    /** Baca tulisan di satu jendela: dipotong, diperbesar supaya tulisan kecil terbaca, lalu dikembalikan ke ukuran jendela. */
    private suspend fun ocrWindow(bmp: Bitmap, r: Rect): List<OcrLine> {
        val crop = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
        val f = (resources.displayMetrics.widthPixels * 0.9f / r.width()).coerceIn(1f, 3f)
        val scaled = if (f > 1.05f) Bitmap.createScaledBitmap(crop, (r.width() * f).toInt(), (r.height() * f).toInt(), true) else crop
        val raw = ocr(scaled)
        if (scaled !== crop) scaled.recycle()
        crop.recycle()
        if (f <= 1.05f) return raw
        fun back(x: Rect) = Rect((x.left / f).toInt(), (x.top / f).toInt(), (x.right / f).toInt(), (x.bottom / f).toInt())
        return raw.map { l -> OcrLine(l.text, back(l.rect), l.words.map { OcrWord(it.raw, back(it.rect)) }) }
    }

    private suspend fun windowTick(now: Long, pairs: List<Triple<WinPair, Rect, Rect>>) {
        winRound = (winRound + 1) % pairs.size
        val (pair, bRect, iRect) = pairs[winRound]
        val w = workers.getOrPut(pair.tag) {
            Worker(pair).also {
                it.igDone = statePrefs.getInt("igDone_${pair.tag}", 0)
                it.walletCheckNext = statePrefs.getInt("walletNext_${pair.tag}", WALLET_EVERY)
            }
        }
        loadWorker(w)
        curTag = pair.tag
        winActive = true
        browserPkg = pair.browser
        currentIgPkg = pair.ig
        try {
            if (now < pageLoadUntil) {
                setStatus("[${pair.tag}] Memuat ulang halaman…")
                return
            }
            // "Nyontek layar yang lancar": kalau layar ini lama tidak menyelesaikan misi, padahal layar lain
            // masih jalan, layar ini direset ke keadaan bersih (fase awal, filter, halaman dimuat ulang) —
            // keadaan yang sama dengan layar yang berjalan lancar.
            val lastDone = progressAt.getOrPut(pair.tag) { now }
            val otherActive = progressAt.any { it.key != pair.tag && now - it.value < STUCK_RESET_MS / 2 }
            if (now - lastDone > STUCK_RESET_MS && otherActive && now - (healAt[pair.tag] ?: 0L) > STUCK_RESET_MS) {
                healAt[pair.tag] = now
                rowSkip = 0
                filterTaps = 0
                walletStep = 0
                targetUser = null
                doRefresh(now, "[${pair.tag}] Macet ${fmtDur(now - lastDone)} (layar lain jalan), direset")
                return
            }
            if (linkWatchdog(now)) return
            val bmp = captureBitmap()
            if (bmp == null) {
                if (lastShotError == -10) setStatus("Menunggu izin rekam layar: pilih 'Mulai sekarang'")
                else setStatus("Gagal potret layar (kode $lastShotError)")
                return
            }
            val igPhase = phase == Phase.IN_INSTAGRAM || phase == Phase.IG_CLICKED
            curTargetPkg = if (igPhase) pair.ig else pair.browser
            curTargetLayer = knownRects.firstOrNull { it.first == curTargetPkg }?.third ?: 0
            val area = cropTo(bmp, if (igPhase) iRect else bRect)
            if (area == null) {
                bmp.recycle()
                setStatus("[${pair.tag}] Jendela terlalu kecil")
                return
            }
            viewX = area.left
            viewY = area.top
            viewWidth = area.width()
            viewHeight = area.height()
            val all = ocrWindow(bmp, area)
            bmp.recycle()
            val ov = Rect(overlayRect()).apply { offset(-viewX, -viewY) }
            // Buang tulisan yang sebenarnya milik jendela lain di atasnya (misalnya jendela melayang menutupi layar terbelah)
            val targetPkg = if (igPhase) pair.ig else pair.browser
            val maskRects = knownRects.filter { it.first != targetPkg && it.third > curTargetLayer }.map { it.second }
            val lines = all.filter { l ->
                val cx = l.rect.centerX()
                val cy = l.rect.centerY()
                !ov.contains(cx, cy) && maskRects.none { it.contains(viewX + cx, viewY + cy) }
            }
            if (igPhase) {
                handleSocialApp(lines, now, Platform.INSTAGRAM)
            } else {
                val pageLines = canonLines(lines)
                val looksPr = walletStep != 0 || pageLines.any {
                    it.norm.contains("ikuti di instagram") || it.norm.contains("ikuti di tiktok") ||
                        it.norm.contains("periksa follow saya") || it.norm.contains("buka profil dan ikuti") ||
                        it.norm.contains("tugas saya") || it.norm.contains("jeda untuk menjaga") ||
                        it.norm.contains("tugas sedang dikerjakan") || it.norm.contains("batalkan tugas") ||
                        it.norm.contains("buka postingan") || it.norm.contains("pilih tempat bekerja") ||
                        // Sheet filter "Jenis tugas" (Semua jenis / Follow / Komentar...) menutupi daftar: tetap halaman Tugas
                        it.norm == "jenis tugas" || Regex("^\\d+ tugas").containsMatchIn(it.norm)
                }
                if (looksPr) {
                    handlePr(pageLines, now)
                } else if (waitForLogin(pageLines, now)) {
                    // menunggu login otomatis, jangan refresh
                } else {
                    setStatus("[${pair.tag}] Halaman Tugas tidak terlihat (OCR ${lines.size} baris)")
                    markStall(now, "Halaman Tugas tidak terlihat")
                }
            }
        } finally {
            if (!stallMarked) stallSince = 0L
            winActive = false
            saveWorker(w)
        }
    }

    /** Pohon aksesibilitas milik jendela dengan paket tertentu (bukan hanya jendela yang sedang fokus). */
    private fun windowRoot(pkg: String): AccessibilityNodeInfo? {
        val ws = try { windows } catch (e: Exception) { null }
        if (ws.isNullOrEmpty()) return null
        for (w in ws) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = try { w.root } catch (e: Exception) { null } ?: continue
            if (root.packageName?.toString() == pkg) return root
        }
        return null
    }

    private fun activeRoot(): AccessibilityNodeInfo? = if (winActive) windowRoot(curTargetPkg) else rootInActiveWindow

    private var nodeFollow: AccessibilityNodeInfo? = null
    private var nodeMsgYs: List<Int> = emptyList()   // posisi tombol "Kirim pesan" menurut pohon aksesibilitas
    private var followSeenTicks = 0                  // berapa kali berturut-turut tombol "Mengikuti" terlihat
    private var walletDue = false
    private var walletStep = 0
    private var walletStepAt = 0L
    private var walletStartAt = 0L
    private var walletCheckNext = 100
    private var lastWdBal = 0.0   // saldo terakhir yang terbaca sebelum tarik saldo (hanya untuk catatan Dompet)
    private var walletRetryAt = 0L
    private var rowSkip = 0   // berapa baris misi teratas yang dilewati (karena targetnya diblokir)
    private var filterTaps = 0

    // ---------------------------------------------------------------- Status tersimpan (bertahan walau bot di-OFF/ON atau service restart)

    private val statePrefs by lazy { getSharedPreferences("bot_state", Context.MODE_PRIVATE) }
    private fun stateTag(): String = if (winActive) curTag else "S"

    /** Simpan hitungan misi IG + target cek dompet, supaya "100 misi" tidak hilang saat bot dimatikan/restart. */
    private fun persistProgress() {
        val t = stateTag()
        statePrefs.edit().putInt("igDone_$t", igDone).putInt("walletNext_$t", walletCheckNext).apply()
    }

    // Target (akun orang yang harus di-follow) yang gagal berulang -> diblokir, misinya tidak diambil lagi
    private val targetFails = mutableMapOf<String, Int>()
    private val blockedTargets = mutableMapOf<String, Long>()   // username -> diblokir sampai (ms)

    private fun loadBlockedTargets() {
        blockedTargets.clear()
        for (e in statePrefs.getStringSet("blocked_targets", emptySet()) ?: emptySet()) {
            val i = e.lastIndexOf('|')
            if (i <= 0) continue
            val until = e.substring(i + 1).toLongOrNull() ?: continue
            blockedTargets[e.substring(0, i)] = until
        }
    }

    private fun saveBlockedTargets() {
        statePrefs.edit().putStringSet("blocked_targets", blockedTargets.map { "${it.key}|${it.value}" }.toSet()).apply()
    }

    private fun isTargetBlocked(user: String?, now: Long): Boolean {
        if (user == null) return false
        val until = blockedTargets[user] ?: return false
        if (now >= until) {
            blockedTargets.remove(user)
            targetFails.remove(user)
            saveBlockedTargets()
            return false
        }
        return true
    }

    private fun recordTargetFail(user: String?, now: Long) {
        if (user == null) return
        val n = (targetFails[user] ?: 0) + 1
        targetFails[user] = n
        if (n >= MAX_TARGET_FAILS) {
            blockedTargets[user] = now + TARGET_BLOCK_MS
            saveBlockedTargets()
            setStatus("⛔ @$user gagal $n× -> diblokir ${fmtDur(TARGET_BLOCK_MS)}, misinya tidak diambil lagi")
        }
    }

    private fun clearTargetFails(user: String?) {
        if (user != null) targetFails.remove(user)
    }
    private var lastFilterTapAt = 0L

    /** Klik tombol lewat aksesibilitas (tanpa koordinat), cocok untuk jendela melayang yang diperkecil. */
    private fun clickNode(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable && cur.isEnabled) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            cur = cur.parent
            depth++
        }
        return false
    }

    /** Baca nama akun dari teks link "instagram.com/akun" di jendela browser lewat pohon aksesibilitas (teks asli, tanpa OCR). */
    private fun exactLinkUser(pkg: String): String? {
        val ws = try { windows } catch (e: Exception) { null }
        if (ws.isNullOrEmpty()) return null
        val re = Regex("instagram\\.com/([A-Za-z0-9._]+)")
        for (w in ws) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = try { w.root } catch (e: Exception) { null } ?: continue
            if (root.packageName?.toString() != pkg) continue
            var found: String? = null
            walkNodes(root) { n ->
                if (found == null && n.isVisibleToUser) {
                    val t = (n.text?.toString() ?: n.contentDescription?.toString() ?: "")
                    val m = re.find(t)
                    if (m != null) found = m.groupValues[1].trimEnd('.')
                }
            }
            if (!found.isNullOrEmpty()) return found
        }
        return null
    }

    /** Buka profil Instagram dengan aplikasi yang tepat (biasa / Lite) untuk pasangan jendela ini. */
    private fun openIgForced() {
        // Nama akun diambil PERSIS dari teks link di halaman (bukan hasil baca OCR) supaya tidak salah satu huruf pun.
        val exact = exactLinkUser(browserPkg ?: "")
        if (exact != null) targetUser = exact.lowercase()
        val user = exact ?: targetUser
        if (user == null) {
            setStatus("[$curTag] Nama akun target tidak terbaca, link Instagram tidak dibuka")
            return
        }
        // Coba beberapa bentuk link, SEMUA dipaksa ke aplikasi pasangan ini (biasa / Lite), tidak pernah ke aplikasi lain.
        val urls = listOf(
            "https://www.instagram.com/$user/",
            "instagram://user?username=$user",
            "https://instagram.com/$user"
        )
        var lastErr: String? = null
        for (u in urls) {
            try {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(u))
                    .setPackage(currentIgPkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                return
            } catch (e: Exception) {
                lastErr = e.javaClass.simpleName
            }
        }
        // Semua bentuk gagal: JANGAN buka lewat aplikasi lain, beri tahu di bubble supaya kelihatan penyebabnya.
        setStatus("[$curTag] Gagal membuka @$user di $currentIgPkg ($lastErr). Aplikasinya terpasang & login?")
    }

    // ---------------------------------------------------------------- Filter "Jenis" = Follow, dan tarik saldo otomatis

    /**
     * Sheet "Jenis tugas" terbuka: pilih "Follow". Dulu sheet ini dijaga oleh selectPlatformTab (return true terus),
     * sehingga ensureFollowFilter yang seharusnya memilih Follow tidak pernah dipanggil -> bot macet selamanya.
     * Sekarang sheet ditangani langsung di sini, dan kalau tidak bisa dipilih bot refresh (tidak macet).
     * true = tick ini dipakai untuk sheet.
     */
    private fun handleFilterSheet(lines: List<OcrLine>, now: Long): Boolean {
        val title = lines.firstOrNull { it.norm == "jenis tugas" }
        // Sheet meluncur naik (animasi, apalagi kalau HP/jaringan lag): tunggu posisinya diam dulu.
        // Kalau diketuk saat masih bergerak, ketukan meleset dan jatah percobaan habis sia-sia.
        if (title != null) {
            val key = stateTag()
            val y = title.rect.centerY()
            val prev = sheetSeen[key]
            if (prev == null || abs(prev.second - y) > 6) {
                sheetSeen[key] = Pair(now, y)
                setStatus("Menunggu jendela Jenis tugas selesai terbuka…")
                return true
            }
            if (now - prev.first < 700L) {
                setStatus("Menunggu jendela Jenis tugas selesai terbuka…")
                return true
            }
        }
        val opt = lines.filter {
            (it.norm == "follow" || it.norm.startsWith("follow ") || Regex("^follow\\d+$").matches(it.norm)) &&
                (title == null || it.rect.centerY() > title.rect.centerY())
        }.minByOrNull { it.rect.centerY() }
        if (opt != null && filterTaps < 4) {
            if (now - lastFilterTapAt < 2500) {
                setStatus("Menunggu pilihan Follow diproses…")
                return true
            }
            tap(opt.rect)
            filterTaps++
            lastFilterTapAt = now
            tabTaps = 0
            tabTapsFor = null
            setStatus("Memilih jenis tugas: Follow ($filterTaps/4)")
            return true
        }
        setStatus("Sheet Jenis tugas terbuka, opsi Follow belum bisa dipilih… (${if (opt == null) "tulisan Follow tidak terbaca" else "jatah percobaan habis"}, $filterTaps/4)")
        if (markStall(now, "Sheet Jenis tugas macet")) {
            filterTaps = 4   // jangan buka sheet lagi (cegah loop); bot jalan dengan daftar Semua jenis
            filterGiveUp.add(stateTag())   // refreshPage() mengembalikan filterTaps ke 0, jadi menyerahnya dicatat terpisah
        }
        return true
    }

    /** Pilih jenis tugas "Follow" di daftar tugas (supaya daftar hanya berisi tugas follow dan tidak terpotong).
     *  Hanya dipanggil SETELAH tab platform sudah benar, supaya tidak bentrok dengan klik logo. */
    private fun ensureFollowFilter(lines: List<OcrLine>, now: Long): Boolean {
        if (stateTag() in filterGiveUp) return false
        if (filterTaps >= 4 || now - lastFilterTapAt < 2500) return false
        // Jendela pilihan "Jenis tugas" terbuka -> pilih "Follow"
        if (lines.any { it.norm == "jenis tugas" }) {
            val opt = lines.firstOrNull { it.norm == "follow" || it.norm.startsWith("follow ") } ?: return false
            tap(opt.rect)
            filterTaps++
            lastFilterTapAt = now
            // Filter berhasil dipilih: reset hitungan tab supaya tidak "3/3 habis" karena sheet sempat menutupi
            tabTaps = 0
            tabTapsFor = null
            setStatus("Memilih jenis tugas: Follow")
            return true
        }
        val label = lines.firstOrNull { it.norm == "jenis" } ?: return false
        val value = lines.filter { l ->
            l !== label && l.rect.centerY() > label.rect.centerY() &&
                l.rect.centerY() - label.rect.centerY() < 120 &&
                abs(l.rect.centerX() - label.rect.centerX()) < 200
        }.minByOrNull { it.rect.centerY() } ?: return false
        if (value.norm == "follow") return false   // sudah difilter
        if (value.norm == "semua" || value.norm == "semua jenis") {
            tap(value.rect)
            filterTaps++
            lastFilterTapAt = now
            setStatus("Membuka pilihan jenis tugas")
            return true
        }
        return false
    }

    /** Klik tombol "Ikuti" paling bawah lewat aksesibilitas (untuk jendela "Tinjau akun"). */
    private fun clickLowestIkutiNode(): Boolean {
        val root = activeRoot() ?: return false
        var best: AccessibilityNodeInfo? = null
        var bestTop = Int.MIN_VALUE
        walkNodes(root) { n ->
            val label = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim().lowercase()
            if (label == "ikuti" && n.isVisibleToUser) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.top > bestTop) {
                    bestTop = r.top
                    best = n
                }
            }
        }
        val b = best ?: return false
        return clickNode(b)
    }

    /** Cadangan: klik menu "Dompet" lewat aksesibilitas (tidak bergantung pada ukuran jendela / OCR). */
    private fun clickWalletNode(): Boolean {
        val root = activeRoot() ?: return false
        var best: AccessibilityNodeInfo? = null
        var bestTop = Int.MIN_VALUE
        walkNodes(root) { n ->
            val label = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim().lowercase()
            if (label == "dompet") {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.top > bestTop) {
                    bestTop = r.top
                    best = n
                }
            }
        }
        val b = best ?: return false
        return clickNode(b)
    }

    private fun parseUsd(text: String): Double? {
        val m = Regex("(\\d+)[.,](\\d{2,4})").find(text.replace(" ", "")) ?: return null
        return (m.groupValues[1] + "." + m.groupValues[2]).toDoubleOrNull()
    }

    /** Baca saldo di halaman Dompet (angka besar di bawah tulisan SALDO). */
    private fun readBalance(lines: List<OcrLine>): Double? {
        val h = viewH()
        val label = lines.firstOrNull { it.norm == "saldo" }
        val cands = lines.filter { l ->
            val t = l.norm
            Regex("\\d+[.,]\\d{2,4}").containsMatchIn(l.text) &&
                !t.contains("hari ini") && !t.contains("mulai") && !t.contains("biaya") && !t.contains("usdt") &&
                (if (label != null) {
                    l.rect.centerY() > label.rect.centerY() && l.rect.centerY() < label.rect.centerY() + h * 0.16f
                } else {
                    l.rect.centerY() < h * 0.45f
                })
        }
        val best = cands.maxByOrNull { it.rect.height() } ?: return null
        return parseUsd(best.text)
    }

    /**
     * withdrawn = true  -> penarikan sukses, cek berikutnya 100 misi lagi.
     * insufficient = true -> saldo belum cukup: cek lagi 10 misi kemudian (bukan error).
     * keduanya false    -> gagal teknis (menu tidak ketemu, OCR gagal, dll): coba lagi di jeda 10 misi berikutnya
     *                      (cara lama).
     */
    private fun walletFinish(
        now: Long, withdrawn: Boolean, msg: String, insufficient: Boolean = false, pending: Boolean = false
    ) {
        walletStep = 0
        walletDue = false
        when {
            withdrawn -> {
                walletCheckNext = igDone + WALLET_EVERY   // 100 misi lagi (per layar) sebelum cek berikutnya
                walletRetryAt = 0L
            }
            insufficient -> {
                walletCheckNext = (igDone / TASKS_PER_BREAK + 1) * TASKS_PER_BREAK   // di jeda 10 misi berikutnya
                walletRetryAt = 0L
            }
            pending -> walletRetryAt = now + WALLET_PENDING_WAIT_MS   // ada penarikan belum cair: JANGAN tarik lagi, cek ulang lama
            else -> {   // gagal teknis: coba lagi di jeda 10 misi berikutnya (bukan menit-menitan)
                walletCheckNext = (igDone / TASKS_PER_BREAK + 1) * TASKS_PER_BREAK
                walletRetryAt = 0L
            }
        }
        persistProgress()
        doRefresh(now, msg)   // kembali ke daftar tugas
    }

    /**
     * Cek dompet saat jeda setelah 100 misi: kalau saldo >= $0,20 -> Tarik saldo -> Lanjutkan -> Konfirmasi penarikan,
     * lalu kembali ke daftar tugas. Kalau saldo belum cukup, langsung kembali kerja dan dicek lagi di jeda berikutnya.
     * Mengembalikan true kalau tick ini dipakai untuk urusan dompet.
     */
    private fun handleWallet(lines: List<OcrLine>, now: Long): Boolean {
        if (walletStep == 0) {
            // Arm otomatis: tidak lagi hanya di detik jeda-10-misi. Selama hitungan sudah >= target, cek dompet di
            // kesempatan pertama (halaman daftar, tidak sedang ada misi jalan), dan ulangi kalau sempat gagal teknis.
            if (!walletDue && igDone >= walletCheckNext && now >= walletRetryAt) walletDue = true
            if (!walletDue || phase != Phase.LIST) return false
            val busy = lines.any {
                it.norm.contains("tugas berikutnya") || it.norm.contains("periksa follow saya") ||
                    it.norm.contains("batalkan tugas") || it.norm.startsWith("mulai")
            }
            if (busy) return false
            walletStep = 1
            walletStepAt = now
            walletStartAt = now
        }
        if (now - walletStartAt > 150_000L) {
            walletFinish(now, false, "Cek dompet terlalu lama, lanjut kerja")
            return true
        }
        val h = viewH()
        // Penarikan sebelumnya belum cair: situs menampilkan "Permintaan Anda sedang menunggu pencairan",
        // tombol "Lihat permintaan" (tombol Tarik saldo hilang), atau banner "Pencairan Anda: Dijeda".
        val pendingWd = lines.any {
            it.norm.contains("menunggu pencairan") || it.norm.contains("permintaan baru dapat") ||
                it.norm == "lihat permintaan" || it.norm.contains("pencairan anda") && it.norm.contains("dijeda")
        }
        val onWallet = lines.any { it.norm == "tarik saldo" } || pendingWd ||
            (lines.any { it.norm == "saldo" } && lines.any { it.norm.contains("riwayat") })
        when (walletStep) {
            1 -> {
                if (onWallet) {
                    walletStep = 2
                    walletStepAt = now
                    return true
                }
                // Menu "Dompet" di bar bawah. Jendela melayang kecil / bar bawah tertutup jendela lain bisa
                // membuat tulisannya tidak terbaca, jadi OCR dicoba dulu, lalu cadangan lewat aksesibilitas.
                val nav = lines.filter {
                    (it.norm == "dompet" || (it.norm.contains("dompet") && it.norm.length <= 9)) &&
                        it.rect.centerY() > h * 0.70f
                }.maxByOrNull { it.rect.centerY() }
                if (nav != null) {
                    tap(nav.rect)
                    setStatus("Membuka Dompet…")
                    walletStep = 2
                    walletStepAt = now + 1000
                } else if (now - walletStepAt > 3_000L && clickWalletNode()) {
                    setStatus("Membuka Dompet (lewat aksesibilitas)…")
                    walletStep = 2
                    walletStepAt = now + 1000
                } else if (now - walletStepAt > 12_000L) {
                    val seen = lines.filter { it.rect.centerY() > h * 0.70f }
                        .sortedBy { it.rect.centerY() }
                        .joinToString(" | ") { it.text }
                        .take(70)
                    walletFinish(now, false, "Menu Dompet tidak ketemu (terbaca di bawah: ${if (seen.isEmpty()) "tidak ada tulisan" else seen})")
                } else {
                    setStatus("Mencari menu Dompet…")
                }
                return true
            }
            2 -> {
                if (now < walletStepAt + 1500) {
                    setStatus("Memuat Dompet…")
                    return true
                }
                if (!onWallet) {
                    if (now - walletStepAt > 15_000L) walletFinish(now, false, "Halaman Dompet tidak terbuka")
                    else setStatus("Menunggu halaman Dompet…")
                    return true
                }
                if (pendingWd) {
                    walletFinish(now, false, "Penarikan sebelumnya belum cair, tidak menarik lagi", pending = true)
                    return true
                }
                val sinceWd = now - statePrefs.getLong("lastWithdraw_${stateTag()}", 0L)
                if (sinceWd in 0L until WITHDRAW_COOLDOWN_MS) {
                    walletFinish(now, false, "Baru menarik ${fmtDur(sinceWd)} lalu, tunggu dulu", pending = true)
                    return true
                }
                val bal = readBalance(lines)
                if (bal == null) {
                    if (now - walletStepAt > 15_000L) walletFinish(now, false, "Saldo tidak terbaca")
                    else setStatus("Membaca saldo…")
                    return true
                }
                if (bal >= WITHDRAW_MIN) {
                    lastWdBal = bal
                    setStatus("Saldo \$$bal, menarik saldo…")
                    walletStep = 3
                    walletStepAt = now
                } else {
                    walletFinish(now, false, "Saldo \$$bal belum cukup \$0.20, lanjut kerja", insufficient = true)
                }
                return true
            }
            3 -> {
                if (lines.any { it.norm == "lanjutkan" }) {
                    walletStep = 4
                    walletStepAt = now
                    return true
                }
                if (pendingWd) {
                    walletFinish(now, false, "Ada penarikan menunggu pencairan, dibatalkan", pending = true)
                    return true
                }
                val btn = lines.filter { it.norm == "tarik saldo" }.minByOrNull { it.rect.centerY() }
                if (btn != null && now - walletStepAt > 1200) {
                    tap(btn.rect)
                    setStatus("Menekan Tarik saldo")
                    walletStepAt = now
                } else if (now - walletStepAt > 15_000L) {
                    walletFinish(now, false, "Tombol Tarik saldo tidak ketemu")
                }
                return true
            }
            4 -> {
                val go = lines.firstOrNull { it.norm == "lanjutkan" }
                if (go != null && now - walletStepAt > 800) {
                    tap(go.rect)
                    setStatus("Menekan Lanjutkan")
                    walletStep = 5
                    walletStepAt = now
                } else if (now - walletStepAt > 15_000L) {
                    walletFinish(now, false, "Tombol Lanjutkan tidak ketemu")
                }
                return true
            }
            5 -> {
                val ok = lines.firstOrNull { it.norm.contains("konfirmasi penarikan") }
                if (ok != null && now - walletStepAt > 1200) {
                    val jumlah = lines.firstOrNull { it.norm.startsWith("jumlah") }
                    var amt: Double? = null
                    if (jumlah != null) {
                        val row = lines.filter { abs(it.rect.centerY() - jumlah.rect.centerY()) < 25 }.joinToString(" ") { it.text }
                        amt = parseUsd(row)
                    }
                    if (amt != null && amt < 0.10) {
                        walletFinish(now, false, "Jumlah penarikan terlalu kecil, dibatalkan")
                    } else {
                        tap(ok.rect)
                        // Catat waktu penarikan (tersimpan) supaya tidak pernah menarik dua kali berdekatan
                        statePrefs.edit().putLong("lastWithdraw_${stateTag()}", now).apply()
                        BotStats.recordWithdraw(this, stateTag(), amt ?: lastWdBal)   // catatan untuk tab Dompet
                        setStatus("Penarikan dikonfirmasi")
                        walletStep = 6
                        walletStepAt = now
                    }
                } else if (now - walletStepAt > 15_000L) {
                    walletFinish(now, false, "Tombol Konfirmasi penarikan tidak ketemu")
                }
                return true
            }
            else -> {
                // 6: tunggu beberapa detik setelah konfirmasi, lalu kembali ke daftar tugas
                if (now - walletStepAt < 5000L) {
                    setStatus("Penarikan dikonfirmasi, menunggu sebentar…")
                } else {
                    walletFinish(now, true, "Penarikan selesai")
                }
                return true
            }
        }
    }

    /** TES SEMENTARA: buka profil Instagram dengan aplikasi tertentu (biasa / Lite), dari service seperti yang akan dilakukan bot. */
    fun testOpenInstagram(pkg: String) {
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.instagram.com/instagram"))
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal membuka $pkg (aplikasinya terpasang?)", Toast.LENGTH_LONG).show()
        }
    }

    override fun onServiceConnected() {
        instance = this
        super.onServiceConnected()
        try {
            val info = serviceInfo
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            serviceInfo = info
        } catch (_: Exception) {
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        loadBlockedTargets()
        showOverlay()
        try {
            val f = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOffReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(screenOffReceiver, f)
        } catch (_: Exception) {
        }
        startLoop()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val p = event?.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            p != packageName && p != "com.android.systemui"
        ) {
            currentPkg = p
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        stopAll()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        stopAll()
        super.onDestroy()
    }

    private fun stopAll() {
        pocketMode = false
        setShieldTouchable(false)
        try { unregisterReceiver(screenOffReceiver) } catch (_: Exception) {}
        ScreenCaptureService.stop(this)
        loopJob?.cancel()
        job.cancel()
        overlay?.let {
            try { windowManager?.removeView(it) } catch (_: Exception) {}
        }
        overlay = null
        shieldView?.let {
            try { windowManager?.removeView(it) } catch (_: Exception) {}
        }
        shieldView = null
    }

    // ---------------------------------------------------------------- UI

    private fun showOverlay() {
        val toggle = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(28, 18, 28, 18)
        }
        val status = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(16, 8, 16, 8)
            maxWidth = 520
        }
        val pocket = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(28, 10, 28, 10)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toggle)
            addView(pocket)
            addView(status)
        }
        toggleView = toggle
        pocketView = pocket
        statusView = status
        overlay = box

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 12
            y = 120
        }
        overlayParams = params
        attachDrag(toggle, params) {   // ketuk = ON/OFF, geser = pindahkan bubble
            if (pocketMode) {
                setStatus("🔒 Mode saku ON: tahan tombol SAKU 1,5 detik atau tekan tombol power")
                bringBubbleToFront()
            } else toggleEnabled()
        }
        attachPocketTouch(pocket)
        attachDrag(status, params, null)                 // teks status juga bisa dipakai menggeser
        addShield()   // lapisan anti sentuh dipasang SEBELUM bubble supaya bubble tetap di atasnya
        try {
            windowManager?.addView(box, params)
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal tampilkan tombol: ${e.message}", Toast.LENGTH_LONG).show()
        }
        refreshUi()
    }

    // ---------------------------------------------------------------- Mode Saku (kunci sentuhan)

    /** Lapisan transparan satu layar penuh yang menelan semua sentuhan jari saat Mode Saku ON. */
    private fun addShield() {
        val v = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, _ -> true }
        }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // Sengaja TIDAK menutup bilah status & bilah navigasi, supaya HP tidak pernah terkunci total
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,   // awalnya tembus sentuh (Mode Saku OFF)
            PixelFormat.TRANSLUCENT
        )
        try {
            windowManager?.addView(v, p)
            shieldView = v
            shieldParams = p
        } catch (_: Exception) {
            shieldView = null
            shieldParams = null
        }
    }

    private fun setShieldTouchable(on: Boolean) {
        val p = shieldParams ?: return
        val v = shieldView ?: return
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val touchableNow = (p.flags and f) == 0
        if (touchableNow == on) return
        p.flags = if (on) p.flags and f.inv() else p.flags or f
        try { windowManager?.updateViewLayout(v, p) } catch (_: Exception) {}
    }

    private fun setPocketMode(on: Boolean) {
        if (on && shieldView == null) {
            Toast.makeText(this, "Mode saku tidak bisa dipasang di HP ini", Toast.LENGTH_LONG).show()
            return
        }
        pocketMode = on
        uiHandler.removeCallbacks(shieldRestore)
        setShieldTouchable(on)
        // Selalu pasang ulang bubble di atas shield, baik ON maupun OFF, supaya tombol SAKU selalu bisa disentuh
        bringBubbleToFront()
        setStatus(if (on) "🔒 Mode saku ON: layar terkunci. Buka: tahan tombol SAKU 1,5 detik, atau tekan tombol power" else "🔓 Mode saku OFF")
    }

    /** Pasang ulang bubble supaya pasti berada di atas lapisan anti sentuh (tombol SAKU harus selalu bisa dipencet). */
    private fun bringBubbleToFront() {
        val v = overlay ?: return
        val p = overlayParams ?: return
        try {
            windowManager?.removeView(v)
            windowManager?.addView(v, p)
        } catch (_: Exception) {
        }
    }

    // Jalan keluar utama: tombol power (layar mati) SELALU membuka kunci saku.
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (pocketMode) setPocketMode(false)
        }
    }

    /** Ketuk tombol SAKU = kunci. Saat terkunci, TAHAN ~1,5 detik untuk membuka (ketukan tidak sengaja tidak membuka).
     *  Long-click listener + fallback timer supaya unlock tetap jalan walau event sentuh terputus di beberapa HP. */
    private fun attachPocketTouch(v: View) {
        var unlockRun: Runnable? = null
        var unlockedByHold = false
        v.isLongClickable = true
        v.setOnLongClickListener {
            if (pocketMode) {
                unlockedByHold = true
                unlockRun?.let { uiHandler.removeCallbacks(it) }
                unlockRun = null
                setPocketMode(false)
                true
            } else {
                false
            }
        }
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    unlockedByHold = false
                    if (pocketMode) {
                        // Cadangan: timer tetap jalan meski long-click system gagal / view kehilangan fokus
                        val r = Runnable {
                            if (pocketMode && !unlockedByHold) {
                                unlockedByHold = true
                                setPocketMode(false)
                            }
                        }
                        unlockRun = r
                        uiHandler.postDelayed(r, POCKET_UNLOCK_MS)
                        // Pastikan bubble di atas shield selama usaha unlock
                        bringBubbleToFront()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    unlockRun?.let { uiHandler.removeCallbacks(it) }
                    unlockRun = null
                    if (!pocketMode && !unlockedByHold) {
                        if (enabled) setPocketMode(true) else setStatus("Nyalakan AUTO dulu, baru kunci saku")
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    unlockRun?.let { uiHandler.removeCallbacks(it) }
                    unlockRun = null
                    true
                }
                else -> true
            }
        }
    }

    /** Kirim gerakan sentuh milik bot. Saat Mode Saku ON, lapisan anti sentuh dibuat tembus sebentar saja. */
    private fun sendGesture(g: GestureDescription): Boolean {
        if (!pocketMode || shieldView == null) return dispatchGesture(g, null, null)
        uiHandler.removeCallbacks(shieldRestore)
        setShieldTouchable(false)
        uiHandler.postDelayed({
            val cb = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    uiHandler.removeCallbacks(shieldRestore)
                    uiHandler.postDelayed(shieldRestore, 80)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    uiHandler.removeCallbacks(shieldRestore)
                    uiHandler.post(shieldRestore)
                }
            }
            if (!dispatchGesture(g, cb, null)) {
                uiHandler.removeCallbacks(shieldRestore)
                uiHandler.post(shieldRestore)
            }
        }, 120)
        uiHandler.removeCallbacks(shieldRestore)
        uiHandler.postDelayed(shieldRestore, 2500)   // pengaman: kunci pasti kembali walau callback tidak datang
        return true
    }

    /** Bubble bisa digeser: tahan lalu seret. Ketukan singkat (tanpa geser) tetap ON/OFF. */
    private fun attachDrag(v: View, params: WindowManager.LayoutParams, onTap: (() -> Unit)?) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var dragging = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downX = e.rawX
                    downY = e.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!pocketMode && !dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        val dm = resources.displayMetrics
                        val maxX = (dm.widthPixels - (overlay?.width ?: 300)).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - (overlay?.height ?: 200)).coerceAtLeast(0)
                        // gravity END: x = jarak dari tepi kanan, jadi geser ke kanan = x mengecil
                        params.x = (startX - dx).toInt().coerceIn(0, maxX)
                        params.y = (startY + dy).toInt().coerceIn(0, maxY)
                        try { windowManager?.updateViewLayout(overlay, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) onTap?.invoke()
                    true
                }
                else -> true
            }
        }
    }

    /** Saat bot perlu mengetuk tepat di bawah bubble, bubble dibuat "tembus sentuh" sebentar. */
    private fun setOverlayTouchable(on: Boolean) {
        uiHandler.post {
            val p = overlayParams ?: return@post
            val v = overlay ?: return@post
            p.flags = if (on) {
                p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            try { windowManager?.updateViewLayout(v, p) } catch (_: Exception) {}
        }
    }

    /** Layar tetap menyala selama AUTO: ON (tanpa perlu dicas); kembali normal saat AUTO: OFF. */
    private fun applyKeepAwake() {
        uiHandler.post {
            val p = overlayParams ?: return@post
            val v = overlay ?: return@post
            val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            val has = (p.flags and flag) != 0
            if (has == enabled) return@post
            p.flags = if (enabled) p.flags or flag else p.flags and flag.inv()
            try { windowManager?.updateViewLayout(v, p) } catch (_: Exception) {}
        }
    }

    private fun toggleEnabled() {
        enabled = !enabled
        if (enabled) {
            resetTask()
            nextAllowedAt = 0L
            tabTaps = 0
            tabTapsFor = null
            blockedUntil.clear()
            staleList.clear()
            lastCount.clear()
            emptyAtCount.clear()
            zeroTicks.clear()
            loadingTicks = 0
            refreshAfterDone = false
            emptyUntil.clear()
            waitingAll = false
            igDone = statePrefs.getInt("igDone_S", 0)   // tidak di-nol-kan lagi: hitungan 100 misi bertahan antar ON/OFF
            rowSkip = 0
            shotSeenTicks = 0
            pageLoadUntil = 0L
            stallSince = 0L
            workers.clear()
            progressAt.clear()
            healAt.clear()
            filterGiveUp.clear()
            loginSince.clear()
            winRound = -1
            walletDue = false
            walletStep = 0
            walletCheckNext = statePrefs.getInt("walletNext_S", WALLET_EVERY)
            walletRetryAt = 0L
            filterTaps = 0
            setStatus("Bot jalan. Buka halaman Tugas.")
        } else {
            setStatus("Bot dimatikan.")
        }
    }

    private fun refreshUi() {
        toggleView?.apply {
            text = if (enabled) "🤖 AUTO: ON" else "🤖 AUTO: OFF"
            setBackgroundColor(if (enabled) 0xEE2E7D32.toInt() else 0xEEC62828.toInt())
        }
        if (pocketMode && !enabled) {   // bot mati -> kunci tidak ada gunanya, langsung lepas
            pocketMode = false
            uiHandler.removeCallbacks(shieldRestore)
            setShieldTouchable(false)
        }
        pocketView?.apply {
            text = if (pocketMode) "🔒 SAKU: ON (tahan 1,5 dtk / tombol power = buka)" else "🔓 SAKU: OFF (ketuk = kunci)"
            setBackgroundColor(if (pocketMode) 0xEE1565C0.toInt() else 0xEE455A64.toInt())
        }
        applyKeepAwake()
        statusView?.text = "$statusText\n✔ $doneCount selesai | IG batch ${igDone % TASKS_PER_BREAK}/$TASKS_PER_BREAK | total IG $igDone (cek dompet di $walletCheckNext)"
    }

    private fun setStatus(s: String) {
        statusText = if (winActive && !s.startsWith("[")) "[${workerTag()}] $s" else s
        refreshUi()
    }

    // ---------------------------------------------------------------- Loop

    private fun startLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive) {
                delay(Random.nextLong(700, 1100))
                if (!enabled) continue
                try {
                    tick()
                } catch (e: Exception) {
                    setStatus("Error: ${e.message}")
                }
            }
        }
    }

    private suspend fun tick() {
        stallMarked = false
        tickInner()
        if (!stallMarked) stallSince = 0L
    }

    private suspend fun tickInner() {
        val now = System.currentTimeMillis()
        val pkg = rootInActiveWindow?.packageName?.toString() ?: currentPkg
        if (pkg == packageName) return

        // Mode jendela melayang: kalau ada pasangan jendela (browser + Instagram) yang melayang, kerjakan per jendela
        val winPairsNow = findWindowPairs()
        if (winPairsNow.isNotEmpty()) {
            windowTick(now, winPairsNow)
            return
        }

        // Halaman baru di-refresh: tunggu selesai dimuat
        if (now < pageLoadUntil) {
            setStatus("Memuat ulang halaman…")
            return
        }
        // Link profil Instagram tidak jalan sekitar 28 detik -> refresh web
        if (linkWatchdog(now)) return

        val bmp = captureBitmap()
        if (bmp == null) {
            if (lastShotError == -10) {
                setStatus("Menunggu izin rekam layar: pilih 'Mulai sekarang'")
            } else {
                setStatus("Gagal potret layar (kode $lastShotError)")
            }
            return
        }
        val all = ocr(bmp)
        bmp.recycle()
        val ov = overlayRect()
        val lines = all.filter { !ov.contains(it.rect.centerX(), it.rect.centerY()) }

        val appPlatform = platformOfPackage(pkg)
        if (appPlatform != null) {
            handleSocialApp(lines, now, appPlatform)
            return
        }
        val pageLines = canonLines(lines)   // samakan teks web TurboAbonnes (Prancis/Indonesia) ke istilah PR.SOCIAL
        // walletStep != 0: bot sedang menarik saldo; sheet "Tarik saldo"/"Periksa dan konfirmasi" menutupi menu bawah,
        // jadi halaman tetap dianggap halaman PR supaya langkah penarikan bisa lanjut (tidak di-refresh).
        val looksPr = walletStep != 0 || pageLines.any {
            it.norm.contains("ikuti di instagram") || it.norm.contains("ikuti di tiktok") ||
                it.norm.contains("periksa follow saya") || it.norm.contains("buka profil dan ikuti") ||
                it.norm.contains("tugas saya") || it.norm.contains("jeda untuk menjaga") ||
                it.norm.contains("tugas sedang dikerjakan") || it.norm.contains("batalkan tugas") ||
                it.norm.contains("buka postingan") || it.norm.contains("pilih tempat bekerja") ||
                it.norm == "jenis tugas" || Regex("^\\d+ tugas").containsMatchIn(it.norm)
        }
        if (looksPr) {
            if (pkg != null) browserPkg = pkg
            handlePr(pageLines, now)
        } else if (waitForLogin(pageLines, now)) {
            // menunggu login otomatis, jangan refresh
        } else {
            setStatus("Halaman Tugas tidak terlihat (OCR ${lines.size} baris)")
            markStall(now, "Halaman Tugas tidak terlihat")
        }
    }

    // ---------------------------------------------------------------- Screenshot + OCR

    private suspend fun captureBitmap(): Bitmap? = suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT < 30) {
            // Android 10 ke bawah: potret layar lewat izin rekam layar (ScreenCaptureService)
            val shot = ScreenCaptureService.grab()
            if (shot == null) {
                if (!ScreenCaptureService.isReady()) {
                    lastShotError = -10
                    askScreenCapturePermission()
                } else {
                    lastShotError = -11
                }
            }
            cont.resume(shot)
            return@suspendCancellableCoroutine
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        try {
                            val hb = result.hardwareBuffer
                            val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                            val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hb.close()
                            cont.resume(soft)
                        } catch (e: Exception) {
                            lastShotError = -2
                            cont.resume(null)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastShotError = errorCode
                        cont.resume(null)
                    }
                }
            )
        } catch (e: Exception) {
            lastShotError = -3
            cont.resume(null)
        }
    }

    /** Android 10 ke bawah: munculkan pop-up izin rekam layar (tidak diulang tiap detik). */
    private fun askScreenCapturePermission() {
        if (ScreenCapturePermissionActivity.showing) return
        if (System.currentTimeMillis() - ScreenCapturePermissionActivity.lastAskAt < 20000L) return
        try {
            startActivity(
                Intent(this, ScreenCapturePermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    private suspend fun ocr(bmp: Bitmap): List<OcrLine> = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { t ->
                val out = ArrayList<OcrLine>()
                for (b in t.textBlocks) {
                    for (l in b.lines) {
                        val r = l.boundingBox ?: continue
                        val ws = ArrayList<OcrWord>()
                        for (e in l.elements) {
                            val er = e.boundingBox ?: continue
                            ws.add(OcrWord(e.text, er))
                        }
                        out.add(OcrLine(l.text, r, ws))
                    }
                }
                cont.resume(out)
            }
            .addOnFailureListener { cont.resume(emptyList()) }
    }

    private fun overlayRect(): Rect {
        val o = overlay ?: return Rect()
        val loc = IntArray(2)
        o.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + o.width, loc[1] + o.height)
    }

    // ---------------------------------------------------------------- Instagram

    private fun platformOfPackage(pkg: String?): Platform? = when {
        pkg == null -> null
        pkg == IG_PACKAGE || pkg == "com.instagram.lite" -> Platform.INSTAGRAM   // termasuk Instagram Lite
        pkg in TIKTOK_PACKAGES -> Platform.TIKTOK
        else -> null
    }

    /** Layar aplikasi Instagram / TikTok: buka profil target, tekan Ikuti, lalu kembali ke web. */
    private fun handleSocialApp(lines: List<OcrLine>, now: Long, platform: Platform) {
        // Instagram kadang memunculkan jendela "Tinjau akun ini sebelum mengikuti" yang menutupi profil.
        // Tombol Ikuti DI DALAM jendela itu yang harus ditekan (yang paling bawah), bukan "Batal".
        if (platform == Platform.INSTAGRAM && lines.any { it.norm.contains("tinjau akun ini") }) {
            val btn = lines.filter { it.norm == "ikuti" }.maxByOrNull { it.rect.centerY() }
            if (btn != null) {
                tap(btn.rect)
                setStatus("Jendela 'Tinjau akun': menekan Ikuti")
            } else if (clickLowestIkutiNode()) {
                setStatus("Jendela 'Tinjau akun': menekan Ikuti (aksesibilitas)")
            } else {
                setStatus("Jendela 'Tinjau akun' terbuka, tombol Ikuti belum terbaca…")
                return
            }
            phase = Phase.IG_CLICKED
            phaseSince = now
            tapY = -1
            return
        }
        val restricted = lines.any {
            it.norm.contains("coba lagi nanti") || it.norm.contains("try again later") ||
                it.norm.contains("tindakan diblokir") || it.norm.contains("action blocked") ||
                (platform == Platform.TIKTOK && (it.norm.contains("terlalu cepat") || it.norm.contains("too fast")))
        }
        if (restricted) {
            if (platform == Platform.INSTAGRAM) {
                enabled = false
                setStatus("⛔ Instagram membatasi akun. Bot dimatikan, istirahat dulu.")
                Toast.makeText(this, "Instagram membatasi aksi. Bot dimatikan.", Toast.LENGTH_LONG).show()
            } else {
                // TikTok dibatasi: istirahatkan TikTok 30 menit, batalkan tugas, lanjut Instagram
                if (now >= (blockedUntil[platform] ?: 0L)) {
                    blockedUntil[platform] = now + RESTRICT_BLOCK_MS
                    blockReason[platform] = "akun dibatasi"
                }
                staleList.add(platform)
                cancelAfterReturn = true
                returnToBrowser(now, "TikTok membatasi aksi, istirahat ${RESTRICT_BLOCK_MS / 60_000} menit")
            }
            return
        }

        val h = viewH()
        val allWords = lines.flatMap { it.words }

        // Batas atas: di bawah baris statistik (postingan/pengikut)
        val statY = allWords
            .filter { it.norm == "postingan" || it.norm == "posts" || it.norm == "pengikut" || it.norm == "followers" }
            .filter { it.rect.centerY() < h * 0.30 }
            .maxOfOrNull { it.rect.centerY() } ?: (h * 0.15).toInt()
        val topLimit = statY + if (platform == Platform.TIKTOK) 25 else 40
        val statFound = allWords.any {
            (it.norm == "postingan" || it.norm == "posts" || it.norm == "pengikut" || it.norm == "followers") &&
                it.rect.centerY() < h * 0.30
        }

        // Batas bawah: sebelum "Disarankan untuk Anda" (di bawahnya ada tombol Ikuti akun lain!)
        val headingY = lines
            .filter { it.norm.contains("disarankan untuk") || it.norm.contains("suggested for") }
            .minOfOrNull { it.rect.top }
        val bottomLimit = headingY?.minus(10) ?: (h * 0.88).toInt()

        // Semua kata di area profil target (di bawah statistik, di atas "Disarankan")
        val zoneLines = lines.filter { l ->
            l.words.size <= 6 && l.rect.centerY() in topLimit until bottomLimit
        }

        // Baris yang HANYA berisi kata tombol (Ikuti, Kirim Pesan, Berlangganan, Kontak, dst).
        // Kalimat bio seperti "Ikuti kami di TikTok" tidak lolos.
        val strictLines = zoneLines.filter { l ->
            l.words.all { it.norm in BUTTON_WORDS || it.norm.length <= 2 || it.norm.startsWith("mengik") || isFollowingWord(it.norm, platform) }
        }

        // Jangkar: tombol milik profil ini selalu satu baris dengan tombol lain seperti Kirim Pesan.
        val anchorYs = zoneLines.flatMap { it.words }
            .filter { it.norm in ANCHOR_WORDS }
            .map { it.rect.centerY() }

        fun pick(pred: (OcrWord) -> Boolean): OcrWord? {
            // 1. satu baris dengan tombol jangkar (paling pasti)
            if (anchorYs.isNotEmpty()) {
                zoneLines.flatMap { it.words }
                    .filter { pred(it) && anchorYs.any { y -> abs(y - it.rect.centerY()) < 70 } }
                    .minByOrNull { it.rect.centerY() }
                    ?.let { return it }
            }
            // 2. baris yang isinya hanya kata tombol, ambil yang PALING ATAS
            strictLines.flatMap { it.words }
                .filter { pred(it) }
                .minByOrNull { it.rect.centerY() }
                ?.let { return it }
            // 3. cadangan terakhir: baris sangat pendek, paling atas
            return zoneLines.filter { it.words.size <= 3 }
                .flatMap { it.words }
                .filter { pred(it) }
                .minByOrNull { it.rect.centerY() }
        }

        nodeFollow = null
        val following = pick { isFollowingWord(it.norm, platform) }
        val followBtn = pick { it.norm in FOLLOW_WORDS }
        var followingRect: Rect? = following?.rect
        var followRect: Rect? = followBtn?.rect
        var fromNodes = false
        if (followingRect == null && followRect == null &&
            (phase == Phase.IN_INSTAGRAM || phase == Phase.IG_CLICKED)
        ) {
            // OCR tidak menemukan tombol (mis. teks putih di tombol biru): coba lewat pohon aksesibilitas
            val nodes = findButtonNodes(topLimit, bottomLimit)
            followRect = nodes.first
            followingRect = nodes.second
            fromNodes = followRect != null || followingRect != null
        }
        if (platform == Platform.INSTAGRAM && !fromNodes) {
            // KEAMANAN: tulisan "Mengikuti"/"Diminta" hanya dipercaya kalau
            //  (a) satu baris dengan tombol "Kirim pesan", atau
            //  (b) baris statistik (postingan/pengikut) terlihat jelas di atasnya DAN barisnya pendek (tombol satu bar penuh).
            // Kalau baris statistik tertutup, tulisan "mengikuti" di statistik bisa tertukar dengan tombol, jadi ditolak.
            val fr = followingRect
            if (fr != null) {
                val candLine = zoneLines.firstOrNull { it.rect.contains(fr.centerX(), fr.centerY()) }
                val short = candLine != null && candLine.words.size <= 3
                val aligned = anchorYs.any { abs(it - fr.centerY()) < 70 }
                if (!(aligned || (statFound && short))) followingRect = null
            }
        }
        if (platform == Platform.TIKTOK && followingRect == null && followRect == null &&
            (phase == Phase.IN_INSTAGRAM || phase == Phase.IG_CLICKED)
        ) {
            // TikTok: setelah Ikuti, tombol kadang jadi hanya "Pesan" (atau "Diminta" yang tidak terbaca OCR).
            // Tombol Ikuti sudah hilang dan tombol Pesan muncul = berarti sudah mengikuti / permintaan terkirim.
            val minWait = if (phase == Phase.IG_CLICKED) 1200L else 5000L
            if (now - phaseSince >= minWait) {
                val msgBtn = strictLines.flatMap { it.words }
                    .filter { it.norm == "pesan" || it.norm == "message" }
                    .minByOrNull { it.rect.centerY() }
                if (msgBtn != null) followingRect = msgBtn.rect
            }
        }
        val followingOk = followingRect != null &&
            (tapY < 0 || abs(followingRect.centerY() - tapY) < maxOf(40, (h * 0.03f).toInt()))

        val hdrNow = profileHeader(lines, h, platform)
        val acc = acceptedProfileHdr
        var onTarget = headerMatchesTarget(lines, h, platform) || (acc != null && sameHdr(hdrNow, acc))
        if (!onTarget && phase == Phase.IN_INSTAGRAM && statFound && hdrNow.isNotEmpty() &&
            !sameHdr(hdrNow, lastProfileHdr) && (followRect != null || followingRect != null)
        ) {
            // Yang menentukan adalah LINK di misi, bukan username yang tertulis (bisa username lama, mis.
            // @transikasi padahal profilnya @transitira). Link selalu membuka akun yang benar, jadi terima
            // profil BARU (beda dari profil terakhir yang dikerjakan) yang sudah stabil sebentar.
            if (sameHdr(hdrNow, mismatchHdr)) {
                if (now - mismatchSince >= MISMATCH_ACCEPT_MS) {
                    acceptedProfileHdr = hdrNow
                    onTarget = true
                    setStatus("Profil dari link dibuka (nama beda dari @${targetUser ?: "?"}), lanjut")
                }
            } else {
                mismatchHdr = hdrNow
                mismatchSince = now
            }
        }

        if (followingRect == null) followSeenTicks = 0

        when (phase) {
            Phase.IN_INSTAGRAM -> {
                if (!onTarget) {
                    // Kalau terlihat "Mengikuti" tapi profil BUKAN target, jangan anggap sukses — ini sumber bug follow palsu
                    if (followingRect != null) {
                        setStatus("Profil @${targetUser ?: "?"} belum cocok (terlihat akun lain yang sudah diikuti), buka ulang…")
                        if (now - phaseSince > 4000) {
                            retryProfile(now, "Profil bukan target (mengikuti akun lain)")
                        }
                    } else if (now - phaseSince > profileTimeoutMs()) {
                        retryProfile(now, "Profil bukan target")
                    } else {
                        setStatus("Menunggu profil @${targetUser ?: "?"}…")
                    }
                } else if (followingRect != null) {
                    // KEAMANAN: harus terlihat 3 kali berturut-turut + profil cocok target sebelum percaya "sudah mengikuti"
                    followSeenTicks++
                    if (followSeenTicks < 3) {
                        setStatus("Memastikan sudah mengikuti @${targetUser ?: "?"}… ($followSeenTicks/3)")
                        return
                    }
                    followSeenTicks = 0
                    verifiedFollow = true
                    lastProfileHdr = hdrNow
                    returnToBrowser(now, "Sudah mengikuti @${targetUser ?: "?"}")
                } else if (followRect != null) {
                    if (platform == Platform.INSTAGRAM) {
                        // Khusus Instagram: jeda 2-3 detik dulu sebelum menekan Ikuti
                        if (igPreTapAt == 0L) {
                            igPreTapAt = now
                            igPreTapDelay = Random.nextLong(2000, 3000)
                        }
                        if (now - igPreTapAt < igPreTapDelay) {
                            setStatus("Tombol Ikuti ketemu, tunggu sebentar sebelum menekan…")
                            return
                        }
                        igPreTapAt = 0L
                    }
                    val nf = nodeFollow
                    if (winActive && nf != null && clickNode(nf)) {
                        // tombol ditekan lewat aksesibilitas (OCR tidak membaca tulisannya)
                    } else {
                        tap(followRect)
                    }
                    tapY = followRect.centerY()
                    phase = Phase.IG_CLICKED
                    phaseSince = now
                    igRetries = 0
                    setStatus("Menekan tombol Ikuti @${targetUser ?: "?"}…")
                } else if (now - phaseSince > profileTimeoutMs()) {
                    retryProfile(now, "Tombol Ikuti tidak ketemu")
                } else {
                    setStatus("Mencari tombol Ikuti… (percobaan ${igAttempts + 1}/$MAX_PROFILE_TRIES, OCR ${lines.size} baris)")
                }
            }
            Phase.IG_CLICKED -> {
                if (onTarget && followingOk) {
                    // Tambahan verifikasi: harus cocok target, jangan percaya "Mengikuti" di profil salah
                    followSeenTicks++
                    if (followSeenTicks < 2) {
                        setStatus("Memverifikasi follow @${targetUser ?: "?"}…")
                        return
                    }
                    followSeenTicks = 0
                    verifiedFollow = true
                    lastProfileHdr = hdrNow
                    returnToBrowser(now, "Berhasil mengikuti @${targetUser ?: "?"}")
                } else if (!onTarget && followingRect != null) {
                    // Mendarat di profil lain yang sudah diikuti — buka ulang link target
                    setStatus("Mendarat di profil salah, membuka ulang @${targetUser ?: "?"}…")
                    retryProfile(now, "Profil salah setelah Ikuti")
                } else if (now - phaseSince > 3500) {
                    if (onTarget && followRect != null && igRetries < 2) {
                        igRetries++
                        tap(followRect)
                        phaseSince = now
                        setStatus("Ikuti belum berubah, menekan ulang ($igRetries/2)…")
                    } else {
                        retryProfile(now, "Ikuti belum berhasil")
                    }
                }
            }
            Phase.RETURNING -> {
                if (now - phaseSince > 3000) {
                    launchBrowser()
                    phaseSince = now
                }
            }
            else -> {}
        }
    }

    /** Cocokkan nama akun di profil (Instagram: judul; TikTok: baris @username) dengan akun target. */
    private fun headerMatchesTarget(lines: List<OcrLine>, h: Int, platform: Platform): Boolean {
        val t = targetUser?.filter { it.isLetterOrDigit() } ?: return true
        if (t.length < 3) return true
        val hdr = profileHeader(lines, h, platform)
        if (hdr.isEmpty()) return true
        if (hdr.contains(t)) return true
        if (hdr.length >= 5 && t.contains(hdr)) return true
        var n = 0
        while (n < hdr.length && n < t.length && hdr[n] == t[n]) n++
        if (n >= minOf(6, t.length)) return true
        // Belum cocok: OCR bisa salah baca (l/I/1, O/0) atau judul tertutup. Cari username di area atas yang lebih luas.
        val wide = lines
            .filter { it.rect.centerY() in (h * 0.03).toInt()..(h * 0.50).toInt() }
            .joinToString("") { it.norm }
            .filter { it.isLetterOrDigit() }
        if (fuzzyContains(wide, t)) return true
        // Terakhir: teks asli aplikasi lewat pohon aksesibilitas (tidak bergantung pada OCR)
        return nodesContainTarget(t)
    }

    /** Teks judul profil (huruf/angka saja): Instagram = baris atas, TikTok = baris @username. */
    private fun profileHeader(lines: List<OcrLine>, h: Int, platform: Platform): String =
        if (platform == Platform.TIKTOK) {
            lines
                .filter { it.rect.centerY() in (h * 0.04).toInt()..(h * 0.20).toInt() && it.text.contains("@") }
                .joinToString("") { l -> l.text.substringAfter("@").lowercase() }
                .filter { it.isLetterOrDigit() }
        } else {
            lines
                .filter { it.rect.centerY() in (h * 0.04).toInt()..(h * 0.12).toInt() }
                .joinToString("") { it.norm }
                .filter { it.isLetterOrDigit() }
        }

    private fun sameHdr(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        val x = ocrNorm(a)
        val y = ocrNorm(b)
        return x == y || (minOf(x.length, y.length) >= 5 && (x.contains(y) || y.contains(x)))
    }

    /** Kata status "sudah mengikuti": Mengikuti, Diminta, Requested, Teman (TikTok), termasuk salah baca OCR. */
    private fun isFollowingWord(norm: String, platform: Platform): Boolean {
        if (norm.isEmpty()) return false
        if (norm.startsWith("mengik") || norm in FOLLOWING_WORDS) return true
        if (platform == Platform.TIKTOK && norm in TIKTOK_FRIEND_WORDS) return true
        if (norm.startsWith("dimint") || norm.startsWith("request")) return true
        return norm.length in 6..8 && ocrNorm(norm) == ocrNorm("diminta")
    }

    /** Samakan huruf yang sering tertukar oleh OCR. */
    private fun ocrNorm(x: String): String = buildString {
        for (c in x.lowercase()) {
            append(
                when (c) {
                    'i', 'l', '1', '|', '!' -> 'l'
                    'o', '0', 'q' -> 'o'
                    '5' -> 's'
                    '8' -> 'b'
                    '2' -> 'z'
                    else -> c
                }
            )
        }
    }

    /** Apakah [target] ada di dalam [text], dengan toleransi 1 salah huruf untuk nama panjang (>= 8 huruf). */
    private fun fuzzyContains(text: String, target: String): Boolean {
        if (target.length < 3 || text.isEmpty()) return false
        val a = ocrNorm(target)
        val b = ocrNorm(text)
        if (b.contains(a)) return true
        val tol = if (a.length >= 8) a.length / 8 else 0
        if (tol == 0) return false
        // jarak edit terkecil antara target dan potongan mana pun dari text
        var prev = IntArray(b.length + 1)
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j - 1] + cost, prev[j] + 1, cur[j - 1] + 1)
            }
            prev = cur
        }
        return (prev.minOrNull() ?: Int.MAX_VALUE) <= tol
    }

    private fun walkNodes(root: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Unit) {
        val stack = mutableListOf(root)
        var guard = 0
        while (stack.isNotEmpty() && guard++ < 2000) {
            val node = stack.removeAt(stack.lastIndex)
            visit(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
        }
    }

    private fun nodesContainTarget(t: String): Boolean {
        val root = activeRoot() ?: return false
        var found = false
        walkNodes(root) { n ->
            if (!found) {
                val txt = ((n.text?.toString() ?: "") + (n.contentDescription?.toString() ?: ""))
                    .lowercase().filter { it.isLetterOrDigit() }
                if (txt.isNotEmpty() && fuzzyContains(txt, t)) found = true
            }
        }
        return found
    }

    /** Cari tombol Ikuti / Mengikuti lewat pohon aksesibilitas, di area profil. Pair(tombolIkuti, tombolMengikuti). */
    private fun findButtonNodes(topLimit: Int, bottomLimit: Int): Pair<Rect?, Rect?> {
        val root = activeRoot() ?: return Pair(null, null)
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        val rootW = maxOf(1, rootBounds.width())
        val follows = mutableListOf<Pair<Rect, AccessibilityNodeInfo>>()
        val followings = mutableListOf<Pair<Rect, Boolean>>()   // (posisi, tombolnya lebar?)
        val msgYs = mutableListOf<Int>()

        // Lebar tombol = lebar elemen yang bisa diklik terdekat. Tombol "Mengikuti"/"Diminta" satu bar lebarnya
        // > setengah jendela, sedangkan tulisan "mengikuti" di baris statistik sempit.
        fun isWide(n: AccessibilityNodeInfo): Boolean {
            var c: AccessibilityNodeInfo? = n
            var d = 0
            while (c != null && d < 4) {
                if (c.isClickable) {
                    val b = Rect()
                    c.getBoundsInScreen(b)
                    return b.width() >= rootW * 0.5
                }
                c = c.parent
                d++
            }
            return false
        }

        walkNodes(root) { n ->
            val label = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim().lowercase()
            if (label.isNotEmpty() && label.length <= 14) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (winActive) r.offset(-viewX, -viewY)
                if (!r.isEmpty && n.isVisibleToUser &&
                    (label == "kirim pesan" || label == "pesan" || label == "message" || label == "send message")
                ) msgYs.add(r.centerY())
                // Mode jendela: batas posisi tidak dipakai (koordinat jendela melayang bisa berbeda); yang paling atas dipilih
                val inRange = winActive || (r.centerY() >= topLimit && r.centerY() < bottomLimit)
                if (!r.isEmpty && n.isVisibleToUser && inRange) {
                    if (label in FOLLOW_WORDS || label == "ikuti balik" || label == "follow back") {
                        follows.add(Pair(r, n))
                    } else if (label.startsWith("mengikuti") || label.startsWith("following") ||
                        label == "diminta" || label == "requested"
                    ) {
                        followings.add(Pair(r, isWide(n)))
                    }
                }
            }
        }
        nodeMsgYs = msgYs
        val best = follows.minByOrNull { it.first.top }
        nodeFollow = best?.second
        // KEAMANAN: "Mengikuti"/"Diminta" hanya dipercaya kalau satu baris dengan "Kirim pesan" ATAU tombolnya lebar
        val okFollowings = followings.filter { (r, wide) -> wide || msgYs.any { abs(it - r.centerY()) < 70 } }
        return Pair(best?.first, okFollowings.minByOrNull { it.first.top }?.first)
    }

    /** Ambil @username target dari jendela tugas PR.SOCIAL. */
    private fun parseTarget(lines: List<OcrLine>): String? {
        // Lencana "Sedang dikerjakan" di jendela tugas (bukan banner "Tugas sedang dikerjakan")
        val badge = lines.firstOrNull {
            it.norm.contains("sedang dikerjakan") && !it.norm.contains("tugas sedang")
        }
        val words = lines.flatMap { it.words }
        val w = (if (badge != null) {
            words.firstOrNull {
                it.raw.startsWith("@") && abs(it.rect.centerY() - badge.rect.centerY()) < 70
            }
        } else null)
            // cadangan: baris banner "Ikuti di Instagram · @akun · dimulai ..."
            ?: lines.firstOrNull { it.norm.contains("dimulai") }
                ?.words?.firstOrNull { it.raw.startsWith("@") }
            ?: return null
        val name = w.raw.removePrefix("@").lowercase().filter { it.isLetterOrDigit() || it == '.' || it == '_' }
        return name.ifEmpty { null }
    }

    private fun returnToBrowser(now: Long, msg: String) {
        igPreTapAt = 0L
        if (browserPkg != null) launchBrowser() else performGlobalAction(GLOBAL_ACTION_BACK)
        phase = Phase.RETURNING
        phaseSince = now
        if (returnSettleMs() > 0) pageLoadUntil = now + returnSettleMs()   // HP lemot: tunggu web stabil dulu
        setStatus("$msg, kembali ke halaman tugas")
    }

    /** Gagal menemukan/menekan Ikuti: kembali ke web lalu buka profil lagi (bukan menekan Periksa). */
    private fun retryProfile(now: Long, msg: String) {
        igPreTapAt = 0L
        igAttempts++
        verifiedFollow = false
        tapY = -1
        cancelAfterReturn = igAttempts >= MAX_PROFILE_TRIES
        if (browserPkg != null) launchBrowser() else performGlobalAction(GLOBAL_ACTION_BACK)
        phase = Phase.RETURNING
        phaseSince = now
        if (returnSettleMs() > 0) pageLoadUntil = now + returnSettleMs()   // HP lemot: tunggu web stabil dulu
        setStatus("$msg. Ulangi buka profil ($igAttempts/$MAX_PROFILE_TRIES)")
    }

    // ---------------------------------------------------------------- Halaman tugas

    private fun handlePr(lines: List<OcrLine>, now: Long) {
        if (turboSite && turboUrl == null) learnTurboUrl()
        if (!turboSite && handleWallet(lines, now)) return
        val check = lines.firstOrNull { it.norm.contains("periksa follow saya") }
        val reviewed = lines.any { it.norm.contains("ditinjau") }
        val confirmMark = lines.any { it.norm.contains("konfirmasi follow anda") }
        val startBtnStrict = lines.firstOrNull {
            it.norm.startsWith("mulai") && !it.norm.contains("dalam") && it.norm.any { c -> c.isDigit() }
        }
        // Cadangan: di jendela kecil OCR kadang memecah "Mulai · $0.0021" jadi dua baris atau menambah huruf di depan
        // (bot jadi "Menunggu jendela tugas…" terus padahal tombol Mulai terlihat). Hanya dipakai kalau jendela tugas
        // jelas terbuka (ada "Konfirmasi follow Anda") dan tombol Mulai versi biasa tidak ketemu.
        val startBtn = startBtnStrict ?: if (confirmMark) {
            lines.filter {
                val n = ocrNorm(it.norm)
                it.norm.length <= 24 && !it.norm.contains("dalam") &&
                    Regex("(^|[^a-z])mulal([^a-z]|$)").containsMatchIn(n)
            }.maxByOrNull { it.rect.top }
        } else null
        val modalOpen = check != null || startBtn != null || confirmMark || reviewed

        if (phase == Phase.CHECKING && (check == null || reviewed)) {
            onTaskDone(now)
            return
        }

        // Satu misi selesai -> pasti refresh web (tidak tergantung ada/tidaknya tombol "Tugas berikutnya")
        if (refreshAfterDone) {
            if (!canStartNew(now)) return
            refreshAfterDone = false
            doRefresh(now, "Tugas selesai")
            return
        }

        // Sheet daftar platform terbuka (salah ketuk tab "+N"): pilih platform dari situ / tutup
        if (lines.any { it.norm.contains("pilih tempat bekerja") }) {
            handlePlatformSheet(lines, now)
            return
        }
        sheetTries = 0

        // Misi like/suka/komentar (bukan follow) tidak dikerjakan: butuh screenshot, bot tidak bisa.
        // Kalau terbuka/terlanjur "sedang dikerjakan": batalkan, lalu refresh.
        if (check == null && isNonFollowModal(lines)) {
            handleNonFollowTask(lines, now)
            return
        }
        likeCancelTries = 0

        // Misi yang minta screenshot tidak bisa dikerjakan bot -> batalkan + refresh web
        // (modal "Mulai" memang memuat teks tangkapan layar, jadi diabaikan; harus bertahan 3 tick)
        if (check == null && startBtn == null && isScreenshotMission(lines, confirmMark)) {
            shotSeenTicks++
            if (shotSeenTicks >= 3) {
                shotSeenTicks = 0
                handleScreenshotMission(now)
            } else {
                setStatus("Memeriksa jenis misi…")
            }
            return
        }
        shotSeenTicks = 0

        // Prioritas mutlak: kalau situs bilang masih ada tugas yang sedang dikerjakan, atau banner Lanjutkan,
        // jangan tekan Mulai / jangan cari misi baru. Kerjakan yang sudah jalan dulu.
        if (resumeInProgress(lines, now)) return

        if (check == null && startBtn != null) {
            if (!canStartNew(now)) return
            if (turboSite && lines.any { it.norm.contains("unggah bukti") }) {
                // TurboAbonnes: misi "Bagikan gambar" butuh tangkapan layar, tidak dikerjakan bot
                doRefresh(now, "Misi butuh tangkapan layar, dilewati")
                return
            }
            tap(startBtn.rect)
            phase = Phase.LIST
            phaseSince = now
            setStatus("Menekan Mulai…")
            return
        }

        // Tombol "Tugas berikutnya" TIDAK dipakai: situs bisa memilihkan misi like/suka.
        // Selesai satu tugas -> refresh web, lalu bot memilih sendiri misi follow dari daftar.
        val nextBtn = lines.firstOrNull { it.norm.contains("tugas berikutnya") }
        if (check == null && nextBtn != null) {
            if (!canStartNew(now)) return
            doRefresh(now, "Tugas selesai, kembali ke daftar")
            return
        }

        if (!modalOpen) {
            if (phase == Phase.LIST) {
                val h = viewH()
                // 1. Ada "Tugas sedang dikerjakan": kerjakan yang itu dulu (prioritas utama)
                if (resumeInProgress(lines, now)) return
                // 2. Banner jeda dari situs (batas 50 misi): tandai platform itu, tambah jeda 5-10 menit
                val pause = findSitePause(lines, shownPlatform(lines, h))
                if (pause != null && now >= (blockedUntil[pause.first] ?: 0L)) {
                    // Jeda tambahan 5-10 menit setelah jeda situs selesai: khusus Instagram
                    val extra = if (pause.first == Platform.INSTAGRAM) {
                        Random.nextLong(EXTRA_PAUSE_MIN_MS, EXTRA_PAUSE_MAX_MS)
                    } else 0L
                    // Jeda situs dibatasi 2 jam (kalau bacaan layar salah dan terbaca terlalu lama).
                    // Kalau banner masih ada setelah itu, bot membacanya lagi dan menunggu sisanya.
                    val sitePause = minOf(pause.second, MAX_SITE_PAUSE_MS)
                    blockedUntil[pause.first] = now + sitePause + extra
                    blockReason[pause.first] = "banner jeda web ${fmtDur(sitePause)} + tambahan ${fmtDur(extra)}"
                    staleList.add(pause.first)
                    setStatus(
                        "Jeda situs ${pause.first.label}: ${fmtDur(sitePause)}" +
                            (if (pause.second > sitePause) " (terbaca ${fmtDur(pause.second)}, dibatasi)" else "") +
                            if (extra > 0) " + ${fmtDur(extra)} tambahan" else ""
                    )
                    return
                }
                // Baca angka di tab: tab berangka 0 = tidak ada misi, jangan dikunjungi (tidak "memaksa" cari)
                val loadingNow = isLoadingOrError(lines)
                val filterSheetOpen = lines.any { it.norm == "jenis tugas" || it.norm == "semua jenis" }
                for ((pl, c) in tabCounts(lines)) {
                    lastCount[pl] = c
                    val until = emptyUntil[pl]
                    if (c == 0) {
                        // angka 0 saat halaman masih memuat / sheet filter terbuka: belum benar-benar "habis"
                        if (loadingNow || filterSheetOpen) {
                            zeroTicks[pl] = 0
                            continue
                        }
                        val z = (zeroTicks[pl] ?: 0) + 1
                        zeroTicks[pl] = z
                        if (z >= 4) {
                            if (until == null || now >= until) emptyUntil[pl] = now + emptyRetry(pl)
                            emptyAtCount[pl] = 0
                        }
                    } else {
                        zeroTicks[pl] = 0
                        val atCount = emptyAtCount[pl] ?: Int.MAX_VALUE
                        if (until != null && c > atCount &&
                            (atCount == 0 || now >= until - emptyRetry(pl) + 60_000L)
                        ) {
                            emptyUntil.remove(pl)   // ada misi baru muncul
                        }
                    }
                }
                // 3. Pilih platform: TikTok dulu, lalu Instagram (yang tidak jeda / tidak habis)
                val want = choosePlatform(now)
                if (want == null) {
                    waitingAll = true
                    val wait = PRIORITY.minOf { maxOf(blockedUntil[it] ?: 0L, emptyUntil[it] ?: 0L) } - now
                    if (now - lastRefreshAt >= WAIT_REFRESH_MS) {
                        // jangan menunggu dengan daftar basi: refresh berkala supaya angka tab & misi terbaru terbaca
                        doRefresh(now, "Cek ulang misi saat menunggu")
                        return
                    }
                    val reason = PRIORITY.minByOrNull {
                        maxOf(blockedUntil[it] ?: 0L, emptyUntil[it] ?: 0L)
                    }?.let { pl ->
                        if ((emptyUntil[pl] ?: 0L) >= (blockedUntil[pl] ?: 0L)) "misi habis di daftar"
                        else blockReason[pl] ?: "jeda"
                    } ?: "jeda"
                    setStatus(
                        (if (TIKTOK_ENABLED) "TikTok & Instagram" else "Instagram") +
                            " jeda/habis ($reason). Tunggu ${fmtDur(wait)}…"
                    )
                    return
                }
                if (waitingAll) {
                    waitingAll = false
                    staleList.remove(want)
                    doRefresh(now, "Jeda selesai")
                    return
                }
                // Habis jeda: refresh dulu supaya daftar misi segar (misi siapa cepat dia dapat)
                if (staleList.remove(want)) {
                    doRefresh(now, "Jeda ${want.label} selesai")
                    return
                }
                // 4. Urutan wajib: (a) tab/logo platform dulu, (b) baru filter jenis Follow, (c) ambil tugas.
                // Jangan campur: bentrok logo vs jenis misi bikin tabTaps 3/3 lalu bot mengira misi habis.
                if (lines.none { it.norm == "jenis tugas" || it.norm == "semua jenis" }) sheetSeen.remove(stateTag())
                if (!turboSite && lines.any { it.norm == "jenis tugas" || it.norm == "semua jenis" } &&
                    handleFilterSheet(lines, now)
                ) return
                if (!turboSite && selectPlatformTab(lines, now, want)) return
                if (!turboSite && ensureFollowFilter(lines, now)) return
                // 5. Baru ambil tugas baru
                listStep(lines, now, want)
            } else if (now - phaseSince > 15000) {
                doRefresh(now, "Halaman tugas macet")
            } else {
                setStatus("Menunggu halaman tugas…")
            }
            return
        }

        if (check == null) {
            // modal terbuka tapi belum jelas, tunggu (kalau kelamaan -> refresh)
            // Atau error "Tugas tidak dapat dimulai" + tombol Coba lagi (sering di layar B)
            if (tryClickCobaLagi(lines)) return
            setStatus("Menunggu jendela tugas…")
            markStall(now, "Jendela tugas tidak muncul")
            return
        }

        when (phase) {
            Phase.LIST -> {
                if (!canStartNew(now)) return
                if (!TIKTOK_ENABLED && detectTaskPlatform(lines) == Platform.TIKTOK) {
                    // TikTok dimatikan: tugas TikTok yang terlanjur terbuka dibatalkan
                    setStatus("Tugas TikTok dilewati (TikTok dimatikan)")
                    cancelTask(lines, now, countFail = false)
                    return
                }
                targetUser = parseTarget(lines)
                if (isTargetBlocked(targetUser, now)) {
                    // Akun ini sudah gagal berulang: batalkan, jangan dikerjakan, dan lompati barisnya di daftar
                    rowSkip++
                    cancelTask(lines, now, countFail = false)
                    setStatus("⛔ @$targetUser diblokir (gagal berulang), dilewati. Ambil misi berikutnya.")
                    return
                }
                taskPlatform = detectTaskPlatform(lines) ?: choosePlatform(now) ?: taskPlatform
                tapLink(lines)
                phase = Phase.IN_INSTAGRAM
                phaseSince = now
                linkWaitSince = now
                resumeTaps = 0
                checkAttempts = 0
                igRetries = 0
                igAttempts = 0
                verifiedFollow = false
                cancelAfterReturn = false
                tapY = -1
                setStatus("Membuka profil ${taskPlatform.label}…")
            }
            Phase.IN_INSTAGRAM -> {
                // Masih di halaman tugas: link belum membuka Instagram
                if (now - phaseSince > 8000) {
                    igAttempts++
                    if (igAttempts >= MAX_PROFILE_TRIES) {
                        cancelTask(lines, now)
                    } else {
                        tapLink(lines)
                        phaseSince = now
                        setStatus("Link belum terbuka, coba lagi ($igAttempts/$MAX_PROFILE_TRIES)")
                    }
                }
            }
            Phase.IG_CLICKED, Phase.RETURNING -> {
                if (cancelAfterReturn) {
                    cancelTask(lines, now)
                } else if (!verifiedFollow) {
                    tapLink(lines)
                    phase = Phase.IN_INSTAGRAM
                    phaseSince = now
                    setStatus("Membuka ulang profil Instagram…")
                } else {
                    tap(check.rect)
                    phase = Phase.CHECKING
                    phaseSince = now
                    checkAttempts = 1
                    setStatus("Follow terverifikasi, menekan periksa…")
                }
            }
            Phase.CHECKING -> {
                if (now - phaseSince > 7000) {
                    if (checkAttempts >= 3) {
                        cancelTask(lines, now)
                    } else {
                        tap(check.rect)
                        checkAttempts++
                        phaseSince = now
                        setStatus("Coba periksa lagi ($checkAttempts/3)")
                    }
                }
            }
        }
    }

    private fun listStep(lines: List<OcrLine>, now: Long, platform: Platform) {
        if (!canStartNew(now)) return
        val h = viewH()
        val strictRows = lines
            .filter {
                it.norm.contains(platform.rowKey) && !it.norm.contains("suka") &&
                    !it.norm.contains("dimulai") && !it.norm.contains("dikerjakan") &&
                    it.rect.centerY() > h * 0.18 && it.rect.centerY() < h * 0.85
            }
            .sortedBy { it.rect.top }
        // Cadangan (hanya dipakai kalau cara di atas tidak menemukan apa pun): di jendela kecil / layar B,
        // tulisan "Ikuti di Instagram" bisa terbaca OCR dengan huruf tertukar (mis. "lkuti di lnstagram")
        // atau posisinya di luar batas 18%-85% tinggi jendela, sehingga tugas dianggap tidak ada.
        val rows = if (strictRows.isNotEmpty()) strictRows else lines
            .filter {
                val n = ocrNorm(it.norm)
                (n.contains(ocrNorm(platform.rowKey)) || n.contains(ocrNorm("di ${platform.label}"))) &&
                    !it.norm.contains("suka") &&
                    !it.norm.contains("dimulai") && !it.norm.contains("dikerjakan") &&
                    it.rect.centerY() > h * 0.12 && it.rect.centerY() < h * 0.97
            }
            .sortedBy { it.rect.top }
        // rowSkip > 0: baris teratas adalah misi yang targetnya diblokir -> ambil baris di bawahnya
        val row = rows.getOrNull(rowSkip)
        if (row == null) {
            // Sheet filter / loading: jangan anggap misi habis (ini yang bikin jeda palsu setelah logo 3/3)
            if (lines.any { it.norm == "jenis tugas" || it.norm == "semua jenis" }) {
                setStatus("Menunggu filter jenis tugas menutup…")
                return
            }
            if (isLoadingOrError(lines)) {
                // "Memuat tugas…" / "Tidak dapat memuat": BUKAN misi habis. Jangan tandai habis; refresh kalau kelamaan.
                // Juga tangani tombol "Coba lagi" (error koneksi / tugas tidak dapat dimulai) supaya tidak stuck.
                if (tryClickCobaLagi(lines)) return
                loadingTicks++
                setStatus("Halaman tugas belum termuat ($loadingTicks)…")
                if (loadingTicks >= 12) {
                    loadingTicks = 0
                    doRefresh(now, "Halaman tugas tidak termuat")
                }
                return
            }
            loadingTicks = 0
            idleTicks++
            setStatus("Tidak ada tugas Follow ${platform.label} terlihat (OCR ${lines.size} baris)")
            if (idleTicks >= 5) {
                // Misi follow platform ini habis: refresh web, lalu pilih platform berikutnya
                idleTicks = 0
                rowSkip = 0
                emptyUntil[platform] = now + emptyRetry(platform)
                emptyAtCount[platform] = lastCount[platform] ?: Int.MAX_VALUE
                doRefresh(now, "Misi follow ${platform.label} habis")
            }
            return
        }
        idleTicks = 0
        tap(row.rect)
        phaseSince = now
        setStatus("Membuka tugas…")
    }

    private fun tapLink(lines: List<OcrLine>) {
        if (winActive) {
            openIgForced()
            return
        }
        val link = lines.firstOrNull { it.norm.contains(taskPlatform.domain) }
            ?: lines.firstOrNull { it.norm.contains("buka profil dan ikuti") }
        if (link != null) {
            if (turboSite) {
                // TurboAbonnes: ketuk bagian kiri teks link (di kanannya ada tombol "Copier/Salin")
                val x = link.rect.left + minOf(link.rect.width() * 0.3f, 140f).toInt()
                val y = link.rect.centerY()
                tap(Rect(x - 5, y - 5, x + 5, y + 5))
            } else {
                tap(link.rect)
            }
        }
    }

    private fun canStartNew(now: Long): Boolean {
        if (now < nextAllowedAt) {
            setStatus("Jeda ${fmtDur(nextAllowedAt - now)}…")
            return false
        }
        return true
    }

    private fun onTaskDone(now: Long) {
        doneCount++
        BotStats.recordTask(this, stateTag())   // catatan untuk tab Dompet
        if (winActive) progressAt[curTag] = now
        clearTargetFails(targetUser)
        val donePlatform = taskPlatform
        resetTask()
        refreshAfterDone = true
        nextAllowedAt = now + Random.nextLong(3000, 5000)
        if (donePlatform == Platform.INSTAGRAM && ++igDone % TASKS_PER_BREAK == 0) {
            // Khusus Instagram: tiap TASKS_PER_BREAK misi selesai, Instagram istirahat sebentar (TikTok tidak ikut jeda)
            // Tiap kelipatan LONG_BREAK_EVERY misi Instagram: istirahat lebih panjang
            val longBreak = igDone % LONG_BREAK_EVERY == 0
            // Lama jeda bisa diatur di tab Setelan (bawaan: sama dengan BREAK_* / LONG_BREAK_* di bawah)
            val ms = if (longBreak) BotSettings.randomLongBreakMs(this)
            else BotSettings.randomShortBreakMs(this)
            blockedUntil[Platform.INSTAGRAM] = now + ms
            blockReason[Platform.INSTAGRAM] = if (longBreak) "istirahat panjang" else "istirahat singkat"
            staleList.add(Platform.INSTAGRAM)
            setStatus("☕ $igDone misi Instagram selesai. Instagram istirahat ${fmtDur(ms)}…")
            // Sudah 100 misi (per layar)? Selama jeda ini cek dompet; kalau saldo belum cukup, dicek lagi di jeda berikutnya
            if (igDone >= walletCheckNext) walletDue = true
        } else {
            setStatus("✅ Tugas selesai. Jeda sebelum tugas berikutnya.")
        }
        persistProgress()
    }

    private fun cancelTask(lines: List<OcrLine>, now: Long, countFail: Boolean = true) {
        lines.firstOrNull { it.norm.contains("batalkan tugas") }?.let { tap(it.rect) }
        resetTask()
        nextAllowedAt = now + 4000
        setStatus("Tugas dibatalkan (gagal). Lanjut berikutnya.")
        if (countFail) recordTargetFail(targetUser, now)   // setelah setStatus supaya info blokir tidak tertimpa
    }

    private fun resetTask() {
        phase = Phase.LIST
        phaseSince = System.currentTimeMillis()
        checkAttempts = 0
        igRetries = 0
        igAttempts = 0
        verifiedFollow = false
        cancelAfterReturn = false
        tapY = -1
        linkWaitSince = 0L
        igPreTapAt = 0L
        taskRefreshes = 0
        acceptedProfileHdr = null
        mismatchHdr = ""
    }

    private fun fmtDur(ms: Long): String {
        val sec = (maxOf(ms, 0L) + 999) / 1000
        return when {
            sec >= 3600 -> "${sec / 3600}j ${(sec % 3600) / 60}m"
            sec >= 60 -> "${sec / 60}m ${sec % 60}d"
            else -> "${sec}d"
        }
    }

    // ---------------------------------------------------------------- Refresh, tab, prioritas

    /** Refresh halaman web. Setelah refresh halaman balik ke tab "Semua", jadi logo platform diklik lagi. */
    private fun doRefresh(now: Long, msg: String) {
        val keep = taskRefreshes
        resetTask()
        taskRefreshes = keep
        tabTaps = 0
        tabTapsFor = null
        idleTicks = 0
        loadingTicks = 0
        zeroTicks.clear()
        waitingAll = false
        resumeTaps = 0
        stallSince = 0L
        if (filterTaps < 4) filterTaps = 0   // halaman baru -> filter Follow boleh dipilih lagi (4 = menyerah)
        lastRefreshAt = now
        pageLoadUntil = now + pageLoadWait()
        setStatus("$msg → refresh halaman…")
        refreshPage()
    }

    // HP lawas (Android 10 ke bawah) lemot: beri waktu lebih sebelum bot menganggap halaman macet.
    private fun slowPhone() = Build.VERSION.SDK_INT < 30
    private fun pageLoadWait() = if (slowPhone()) 9_000L else PAGE_LOAD_WAIT
    private fun stallRefreshMs() = if (slowPhone()) 45_000L else STALL_REFRESH_TIMEOUT
    private fun linkRefreshMs() = if (slowPhone()) 50_000L else LINK_REFRESH_TIMEOUT
    private fun profileTimeoutMs() = if (slowPhone()) 40_000L else PROFILE_TIMEOUT
    private fun returnSettleMs() = if (slowPhone()) 5_000L else 0L

    /** Bot macet di satu keadaan terlalu lama -> refresh web. */
    private fun markStall(now: Long, why: String): Boolean {
        stallMarked = true
        if (stallSince == 0L) stallSince = now
        if (now - stallSince >= stallRefreshMs()) {
            stallSince = 0L
            doRefresh(now, why)
            return true
        }
        return false
    }

    /** Link profil IG tidak jalan ~28 detik sejak tugas dibuka -> refresh (setelah 3x refresh: batalkan tugas). */
    private fun linkWatchdog(now: Long): Boolean {
        if (linkWaitSince == 0L || verifiedFollow) return false
        if (phase != Phase.IN_INSTAGRAM && phase != Phase.IG_CLICKED && phase != Phase.RETURNING) return false
        if (now - linkWaitSince < linkRefreshMs()) return false
        linkWaitSince = 0L
        if (taskRefreshes >= MAX_TASK_REFRESH) {
            cancelAfterReturn = true
            phase = Phase.RETURNING
            phaseSince = now
            launchBrowser()
            setStatus("Link tetap tidak jalan setelah $taskRefreshes× refresh, tugas dibatalkan")
        } else {
            taskRefreshes++
            doRefresh(now, "Link profil tidak jalan ${linkRefreshMs() / 1000} detik")
        }
        return true
    }

    /** Platform yang sedang ditampilkan di daftar tugas (dari judul daftar, cadangan: nama di baris tugas). */
    private fun shownPlatform(lines: List<OcrLine>, h: Int): Platform? {
        if (lines.any { it.norm == "semua platform" }) return null   // tab "Semua" masih terpilih
        val tl = lines.firstOrNull {
            Regex("^\\d+ tugas").containsMatchIn(it.norm) && it.norm.contains("@")
        }
        if (tl != null) {
            val head = lines
                .filter {
                    (it.norm == "tiktok" || it.norm == "instagram") &&
                        it.rect.bottom <= tl.rect.top + 15 && tl.rect.top - it.rect.bottom < 100
                }
                .maxByOrNull { it.rect.bottom }
            if (head != null) return if (head.norm == "tiktok") Platform.TIKTOK else Platform.INSTAGRAM
        }
        // Jaringan lag: judul "Instagram" sudah tampil tapi daftarnya masih "Memuat tugas…".
        // Tab SUDAH terpilih. Jangan diklik lagi (klik ulang malah mengembalikan ke "Semua" lalu refresh terus).
        lines.firstOrNull { it.norm.startsWith("instagram memuat") }?.let { return Platform.INSTAGRAM }
        lines.firstOrNull { it.norm.startsWith("tiktok memuat") }?.let { return Platform.TIKTOK }
        val loadLine = lines.firstOrNull { it.norm.contains("memuat tugas") }
        if (loadLine != null) {
            val loadHead = lines
                .filter {
                    (it.norm == "tiktok" || it.norm == "instagram") &&
                        it.rect.bottom <= loadLine.rect.top + 15 && loadLine.rect.top - it.rect.bottom < 100
                }
                .maxByOrNull { it.rect.bottom }
            if (loadHead != null) return if (loadHead.norm == "tiktok") Platform.TIKTOK else Platform.INSTAGRAM
        }
        val rows = lines.filter {
            it.rect.centerY() > h * 0.18 && it.rect.centerY() < h * 0.92 &&
                !it.norm.contains("dimulai") && !it.norm.contains("dikerjakan")
        }
        val ig = rows.count { it.norm.contains("di instagram") }
        val tk = rows.count { it.norm.contains("di tiktok") }
        return when {
            tk > 0 && ig == 0 -> Platform.TIKTOK
            ig > 0 && tk == 0 -> Platform.INSTAGRAM
            else -> null
        }
    }

    /** Halaman tugas sedang memuat atau menampilkan pesan gagal memuat. */
    private fun isLoadingOrError(lines: List<OcrLine>): Boolean = lines.any {
        val n = it.norm
        n.contains("memuat") || n.contains("tidak dapat memuat") || n.contains("gagal memuat") ||
            n.contains("terjadi kesalahan") || n.contains("tidak ada koneksi") || n.contains("coba lagi")
    }

    /**
     * Saat PR.SOCIAL menampilkan "Tugas tidak dapat dimulai / Periksa koneksi internet / Coba lagi",
     * jangan hanya menunggu: klik tombol "Coba lagi" supaya misi bisa dilanjutkan.
     * Ini penyebab utama layar (terutama B) stuck lama sehingga total misi rendah.
     */
    private fun tryClickCobaLagi(lines: List<OcrLine>): Boolean {
        // Hindari "coba lagi nanti" (action blocked / rate limit)
        val btn = lines.firstOrNull {
            val n = it.norm
            (n == "coba lagi" || n.contains("coba lagi")) &&
                !n.contains("nanti") && !n.contains("try again later")
        } ?: return false
        // Tombol biasanya di bagian bawah area konten; ambil yang paling bawah kalau ada beberapa
        val best = lines.filter {
            val n = it.norm
            (n == "coba lagi" || n.contains("coba lagi")) &&
                !n.contains("nanti") && !n.contains("try again later")
        }.maxByOrNull { it.rect.centerY() } ?: btn
        tap(best.rect)
        setStatus("Klik Coba lagi (error mulai tugas)…")
        return true
    }

    private fun emptyRetry(p: Platform): Long =
        if (p == Platform.TIKTOK) EMPTY_RETRY_TIKTOK_MS else EMPTY_RETRY_IG_MS

    /** Angka jumlah misi di tab Instagram / TikTok (posisi tab dihitung dari geometri, sama seperti klik tab). */
    private fun tabCounts(lines: List<OcrLine>): Map<Platform, Int> {
        val semua = lines.filter { it.norm == "semua" }.minByOrNull { it.rect.top } ?: return emptyMap()
        val w = viewW()
        val row = lines.filter {
            abs(it.rect.centerY() - semua.rect.centerY()) < 45 && it.rect.centerX() > semua.rect.centerX()
        }
        val plus = row.filter { it.norm.startsWith("+") }.maxByOrNull { it.rect.centerX() } ?: return emptyMap()
        val sc = w / 1080f
        fun spacing(t: Int) = (w - 60f * sc - 12f * sc * (t - 1)) / t + 12f * sc
        val span = (plus.rect.centerX() - semua.rect.centerX()).toFloat()
        val tiles = (3..8).minByOrNull { abs(span - (it - 1) * spacing(it)) } ?: return emptyMap()
        val d = spacing(tiles)
        val out = mutableMapOf<Platform, Int>()
        for ((idx, p) in listOf(Platform.INSTAGRAM, Platform.TIKTOK).withIndex()) {
            if (idx + 1 >= tiles - 1) continue
            val cx = semua.rect.centerX() + d * (idx + 1)
            val item = row
                .filter { !it.norm.startsWith("+") && abs(it.rect.centerX() - cx) < d / 2 - 12 }
                .minByOrNull { abs(it.rect.centerX() - cx) } ?: continue
            val n = item.norm
            val v = when {
                n == "o" || n == "0" -> 0
                n.any { it.isDigit() } -> n.filter { it.isDigit() }.toIntOrNull()
                else -> null
            } ?: continue
            out[p] = v
        }
        return out
    }

    /** Prioritas: TikTok dulu, lalu Instagram; lewati yang sedang jeda atau misinya habis. */
    private fun choosePlatform(now: Long): Platform? =
        PRIORITY.firstOrNull { now >= (blockedUntil[it] ?: 0L) && now >= (emptyUntil[it] ?: 0L) }

    private fun detectTaskPlatform(lines: List<OcrLine>): Platform? {
        if (lines.any { it.norm.contains("tiktok.com") }) return Platform.TIKTOK
        if (lines.any { it.norm.contains("instagram.com") }) return Platform.INSTAGRAM
        val tk = lines.any { it.norm.contains("di tiktok") }
        val ig = lines.any { it.norm.contains("di instagram") }
        return when {
            tk && !ig -> Platform.TIKTOK
            ig && !tk -> Platform.INSTAGRAM
            else -> null
        }
    }

    /** Banner situs "Jeda untuk menjaga akun Anda tetap aman" -> (platform, lama jeda dalam ms). */
    private fun findSitePause(lines: List<OcrLine>, shown: Platform?): Pair<Platform, Long>? {
        val b = lines.firstOrNull { it.norm.contains("jeda untuk menjaga") } ?: return null
        val text = lines
            .filter { it.rect.centerY() >= b.rect.top - 20 && it.rect.centerY() <= b.rect.bottom + 180 }
            .joinToString(" ") { it.norm }
        val otherType = (text.contains("suka") || text.contains("komentar") || text.contains("like")) &&
            !text.contains("follow") && !text.contains("ikuti")
        if (otherType) return null
        val platform = when {
            text.contains("tiktok") -> Platform.TIKTOK
            text.contains("instagram") -> Platform.INSTAGRAM
            else -> shown ?: return null
        }
        var ms = 0L
        Regex("(\\d+)\\s*(jam|j)\\b").find(text)?.let { ms += it.groupValues[1].toLong() * 3_600_000L }
        Regex("(\\d+)\\s*(menit|mnt)").find(text)?.let { ms += it.groupValues[1].toLong() * 60_000L }
        Regex("(\\d+)\\s*(detik|dtk)").find(text)?.let { ms += it.groupValues[1].toLong() * 1_000L }
        if (ms == 0L) ms = 15 * 60_000L
        return platform to ms
    }

    /** Klik logo platform (urutan tab: Semua, Instagram, TikTok, ...). true = masih sibuk di langkah ini. */
    private fun selectPlatformTab(lines: List<OcrLine>, now: Long, want: Platform): Boolean {
        val h = viewH()
        // Sheet "Jenis tugas" sedang terbuka: jangan klik logo (tertutup sheet) dan JANGAN naikkan tabTaps
        if (lines.any { it.norm == "jenis tugas" || it.norm == "semua jenis" }) {
            setStatus("Menunggu pilihan jenis tugas selesai sebelum klik logo…")
            return true
        }
        if (shownPlatform(lines, h) == want) {
            tabTaps = 0
            tabTapsFor = null
            return false
        }
        if (tabTapsFor != want) {
            tabTapsFor = want
            tabTaps = 0
        }
        // Sudah 3x gagal: jangan anggap misi habis — refresh dulu supaya tab & daftar bersih, lalu coba lagi
        if (tabTaps >= 3) {
            tabTaps = 0
            tabTapsFor = null
            doRefresh(now, "Tab ${want.label} gagal dipilih 3x, refresh")
            return true
        }
        if (now - lastTabTapAt < 1800) {
            setStatus("Menunggu tab ${want.label} terbuka…")
            return true
        }
        val semua = lines.filter { it.norm == "semua" }.minByOrNull { it.rect.top }
        if (semua == null) {
            // Jangan buru-buru naikkan tabTaps kalau halaman masih loading (OCR belum lihat "Semua")
            if (isLoadingOrError(lines)) {
                // Error "Tugas tidak dapat dimulai / Coba lagi" sering muncul di layar B (juga bisa di A).
                // Kalau hanya menunggu, bot stuck lama → total misi rendah (contoh: 71 misi / 12 jam).
                if (tryClickCobaLagi(lines)) return true
                setStatus("Halaman masih memuat, menunggu tab ${want.label}…")
                return true
            }
            tabTaps++
            setStatus("Mencari tab ${want.label}… ($tabTaps/3)")
            return true
        }
        val w = viewW()
        val idx = if (want == Platform.INSTAGRAM) 0 else 1   // urutan tab: Semua, Instagram, TikTok, ..., +N
        val rowItems = lines.filter {
            abs(it.rect.centerY() - semua.rect.centerY()) < 45 && it.rect.centerX() > semua.rect.centerX()
        }
        val plus = rowItems.filter { it.norm.startsWith("+") }.maxByOrNull { it.rect.centerX() }
        var target: Rect? = null
        if (plus != null) {
            // Lebar semua tab sama rata, jadi jarak "Semua" -> "+N" menunjukkan jumlah tab.
            // Posisi tab dihitung dari situ (tidak bergantung pada angka yang terbaca OCR, mis. "0" atau ikon jam).
            val sc = w / 1080f
            fun spacing(t: Int) = (w - 60f * sc - 12f * sc * (t - 1)) / t + 12f * sc
            val span = (plus.rect.centerX() - semua.rect.centerX()).toFloat()
            val tiles = (3..8).minByOrNull { abs(span - (it - 1) * spacing(it)) } ?: 4
            if (idx + 1 >= tiles - 1) {
                tabTaps = 0
                tabTapsFor = null
                doRefresh(now, "Tab ${want.label} tidak ada di baris, refresh")
                return true
            }
            val cx = (semua.rect.centerX() + spacing(tiles) * (idx + 1)).toInt()
            val cy = semua.rect.centerY()
            target = Rect(cx - 10, cy - 10, cx + 10, cy + 10)
        } else {
            val items = rowItems.filter { !it.norm.startsWith("+") }.sortedBy { it.rect.centerX() }
            if (items.size > idx) target = items[idx].rect
        }
        if (target == null) {
            tabTaps++
            setStatus("Tab ${want.label} tidak terlihat… ($tabTaps/3)")
            return true
        }
        tap(target)
        tabTaps++
        lastTabTapAt = now
        setStatus("Klik logo ${want.label} dulu ($tabTaps/3)…")
        return true
    }

    /** Banner "Tugas sedang dikerjakan" + tombol Lanjutkan, ATAU peringatan situs "masih memiliki tugas lain":
     *  selalu dahulukan tugas yang sudah berjalan. true = sedang diurus (jangan cari misi baru). */
    private fun resumeInProgress(lines: List<OcrLine>, now: Long): Boolean {
        // 1) Peringatan situs saat mencoba mulai misi baru sementara masih ada yang berjalan
        val warn = lines.firstOrNull {
            it.norm.contains("masih memiliki tugas") || it.norm.contains("tugas lain yang sedang") ||
                it.norm.contains("selesaikan tugas") && it.norm.contains("dikerjakan")
        }
        if (warn != null) {
            val openBtn = lines.firstOrNull {
                it.norm.contains("buka tugas tersebut") || it.norm.contains("buka tugas") ||
                    (it.norm.contains("buka") && it.norm.contains("tugas"))
            }
            if (!canStartNew(now)) return true
            if (now - lastResumeAt < 2500) {
                setStatus("Ada tugas lain yang sedang dikerjakan, membuka tugas itu…")
                return true
            }
            if (resumeTaps >= 5) {
                resumeTaps = 0
                doRefresh(now, "Tombol buka tugas yang sedang dikerjakan tidak merespons")
                return true
            }
            resumeTaps++
            lastResumeAt = now
            if (openBtn != null) {
                tap(openBtn.rect)
                setStatus("Membuka tugas yang sedang dikerjakan ($resumeTaps/5)…")
            } else {
                // fallback: coba Lanjutkan di banner kalau ada
                val banner = lines.firstOrNull { it.norm.contains("tugas sedang dikerjakan") }
                val btn = lines
                    .filter { it.norm.contains("lanjutkan") }
                    .minByOrNull { if (banner != null) abs(it.rect.centerY() - banner.rect.centerY()) else 0 }
                if (btn != null) {
                    tap(btn.rect)
                    setStatus("Ada tugas sedang dikerjakan, dilanjutkan dulu ($resumeTaps/5)…")
                } else {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    setStatus("Menutup peringatan tugas ganda…")
                }
            }
            return true
        }

        // 2) Banner klasik "Tugas sedang dikerjakan" + Lanjutkan
        val banner = lines.firstOrNull { it.norm.contains("tugas sedang dikerjakan") } ?: return false
        val btn = lines
            .filter { it.norm.contains("lanjutkan") && abs(it.rect.centerY() - banner.rect.centerY()) < 180 }
            .minByOrNull { abs(it.rect.centerY() - banner.rect.centerY()) }
            ?: lines.firstOrNull { it.norm.contains("lanjutkan") }
            ?: banner
        if (!canStartNew(now)) return true
        if (now - lastResumeAt < 3000) {
            setStatus("Menunggu tugas yang sedang dikerjakan terbuka…")
            return true
        }
        if (resumeTaps >= 5) {
            resumeTaps = 0
            doRefresh(now, "Tombol Lanjutkan tidak merespons")
            return true
        }
        resumeTaps++
        lastResumeAt = now
        tap(btn.rect)
        setStatus("Ada tugas sedang dikerjakan, dilanjutkan dulu ($resumeTaps/5)…")
        return true
    }

    private fun isScreenshotMission(lines: List<OcrLine>, confirmMark: Boolean): Boolean {
        // Misi Follow biasa menulis "Tangkapan layar tidak diperlukan" -> bukan misi screenshot
        if (confirmMark) return false
        val modalHint = lines.any {
            it.norm.contains("batalkan tugas") || it.norm.contains("tautan tidak berfungsi") ||
                it.norm.contains("bayaran")
        }
        if (!modalHint) return false
        return lines.any {
            val n = it.norm
            (n.contains("tangkapan layar") || n.contains("screenshot") || n.contains("unggah bukti") ||
                n.contains("upload bukti") || n.contains("kirim bukti")) &&
                !n.contains("tidak") && !n.contains("diperlukan") && !n.contains("not required")
        }
    }

    private fun isNonFollowModal(lines: List<OcrLine>): Boolean {
        if (lines.any { it.norm.contains("buka profil dan ikuti") }) return false
        if (lines.any { it.norm.contains("buka postingan") }) return true
        val modalHint = lines.any {
            it.norm.contains("batalkan tugas") || it.norm.contains("tautan tidak berfungsi")
        }
        return modalHint && lines.any {
            it.norm.startsWith("beri suka") || it.norm.startsWith("beri komentar") ||
                it.norm.startsWith("komentar di") || it.norm.startsWith("bagikan di")
        }
    }

    private fun handleNonFollowTask(lines: List<OcrLine>, now: Long) {
        val cancel = lines.firstOrNull { it.norm.contains("batalkan tugas") }
        if (cancel != null && likeCancelTries < 2) {
            if (now - lastLikeCancelAt < 3000) {
                setStatus("Menunggu pembatalan misi like/suka…")
                return
            }
            tap(cancel.rect)
            lastLikeCancelAt = now
            likeCancelTries++
            setStatus("Misi like/suka tidak dikerjakan, dibatalkan ($likeCancelTries/2)…")
        } else {
            likeCancelTries = 0
            doRefresh(now, "Misi like/suka tidak dikerjakan")
        }
    }

    /** Sheet "Platform - Pilih tempat bekerja" (terbuka kalau tab "+N" terketuk): pilih platform dari situ, atau tutup. */
    private fun handlePlatformSheet(lines: List<OcrLine>, now: Long) {
        if (now - lastTabTapAt < 1800) {
            setStatus("Menunggu daftar platform menutup…")
            return
        }
        lastTabTapAt = now
        val want = choosePlatform(now) ?: Platform.INSTAGRAM
        val h = viewH()
        val label = lines.firstOrNull { it.norm == want.label.lowercase() && it.rect.centerY() > h * 0.3 }
        if (label != null && sheetTries < 3) {
            sheetTries++
            tap(label.rect)
            setStatus("Memilih ${want.label} dari daftar platform…")
        } else {
            sheetTries = 0
            performGlobalAction(GLOBAL_ACTION_BACK)
            setStatus("Menutup daftar platform…")
        }
    }

    /** Misi minta screenshot (biasanya muncul kalau klik profil >5x): cukup refresh web.
     *  Misinya akan muncul lagi di banner "Tugas sedang dikerjakan" dan dilanjutkan lewat Lanjutkan. */
    private fun handleScreenshotMission(now: Long) {
        doRefresh(now, "Misi minta screenshot")
    }

    // ---------------------------------------------------------------- Aksi

    // ---------------------------------------------------------------- Web TurboAbonnes (Prancis / terjemahan Chrome)

    private fun deAccent(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    private fun canonKey(text: String): String =
        deAccent(text.lowercase()).replace(Regex("[’'`´]"), "").replace(Regex("\\s+"), " ").trim()

    /** Teks asli web TurboAbonnes (Prancis) dan terjemahan Chrome (Indonesia) -> istilah PR.SOCIAL yang dipakai bot. */
    private val canonRules: List<Pair<Regex, String>> by lazy {
        listOf(
            Regex("sabonner sur inst\\S*") to "ikuti di instagram",
            Regex("berlangganan di inst\\S*") to "ikuti di instagram",
            Regex("sabonner sur tiktok\\S*") to "ikuti di tiktok",
            Regex("berlangganan di tiktok\\S*") to "ikuti di tiktok",
            Regex("^commencer") to "mulai",
            Regex("^periksa fo\\S*.*") to "periksa follow saya",   // sebagian tulisan tertutup jendela lain
            Regex("verifier mon abonnement|periksa langganan saya") to "periksa follow saya",
            Regex("confirme ton abonnement|konfirmasikan langganan anda|konfirmasi langganan anda") to "konfirmasi follow anda",
            Regex("ouvre le profil et abonne.?toi|buka profil dan berlangganan") to "buka profil dan ikuti",
            Regex("annuler la tache") to "batalkan tugas",
            Regex("le lien ne marche pas|tautan tersebut tidak berfungsi") to "tautan tidak berfungsi",
            Regex("en cours|sedang berlangsung") to "sedang dikerjakan",
            Regex("prochaine tache dans|tugas selanjutnya dalam") to "tugas berikutnya",
            Regex("mes taches") to "tugas saya",
            Regex("ajouter une capture|tambahkan tangkapan layar") to "unggah bukti"
        )
    }

    private val turboMarkers = listOf(
        "turboabonnes", "sabonner sur", "berlangganan di", "verifier mon abonnement", "periksa langganan",
        "confirme ton abonnement", "konfirmasikan langganan", "prochaine tache", "commencer", "mes taches"
    )
    private val prMarkers = listOf(
        "ikuti di instagram", "ikuti di tiktok", "periksa follow saya", "buka profil dan ikuti",
        "pilih tempat bekerja", "jeda untuk menjaga"
    )

    private fun canonLines(lines: List<OcrLine>): List<OcrLine> {
        var turboSeen = false
        var prSeen = false
        val out = ArrayList<OcrLine>(lines.size)
        for (l in lines) {
            val key = canonKey(l.text)
            if (turboMarkers.any { key.contains(it) }) turboSeen = true
            if (prMarkers.any { l.norm.contains(it) }) prSeen = true
            var t = key
            for ((re, rep) in canonRules) t = re.replace(t, rep)
            out.add(if (t != key) OcrLine(t, l.rect, l.words) else l)
        }
        if (turboSeen) turboSite = true else if (prSeen) turboSite = false
        return out
    }

    /** Baca alamat halaman tugas dari kolom alamat Chrome (supaya refresh bisa membuka halaman yang sama). */
    private fun learnTurboUrl() {
        if (winActive) return
        val root = rootInActiveWindow ?: return
        try {
            walkNodes(root) { n ->
                if (turboUrl == null && n.viewIdResourceName?.endsWith(":id/url_bar") == true) {
                    val t = n.text?.toString()?.trim().orEmpty()
                    if (t.contains("turboabonnes")) {
                        turboUrl = if (t.startsWith("http")) t else "https://$t"
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    /** Cadangan kalau alamat web belum diketahui: tarik layar dari atas ke bawah (pull to refresh). */
    private fun swipeRefresh() {
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val path = Path().apply {
            moveTo(w / 2f, h * 0.30f)
            lineTo(w / 2f, h * 0.80f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 450))
            .build()
        sendGesture(gesture)
    }

    private fun launchBrowser() {
        if (winActive) return
        val pkg = browserPkg ?: return
        try {
            packageManager.getLaunchIntentForPackage(pkg)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(it)
            }
        } catch (_: Exception) {}
    }

    private fun refreshPage() {
        filterTaps = 0   // halaman dimuat ulang: filter "Jenis" kembali ke "Semua", pilih "Follow" lagi
        val pkg = browserPkg ?: return
        var url = TASKS_URL
        if (turboSite) {
            val u = turboUrl ?: TURBO_URL.ifBlank { null }
            if (u == null) {
                swipeRefresh()   // alamat web belum diketahui: tarik layar ke bawah untuk refresh
                return
            }
            url = u
        }
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .setPackage(pkg)
                // pakai ulang tab yang sama (tidak menumpuk tab baru) di Chrome
                .putExtra("com.android.browser.application_id", packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (_: Exception) {}
    }

    private fun tap(r: Rect): Boolean {
        if (r.isEmpty) return false
        val offX = if (winActive) viewX else 0
        val offY = if (winActive) viewY else 0
        var px = r.exactCenterX() + offX
        val py = r.exactCenterY() + offY
        if (winActive) {
            // Titik ketuk tertutup jendela lain (misalnya jendela melayang)? Geser ke bagian tombol yang tidak tertutup.
            val others = knownRects.filter { it.first != curTargetPkg && it.third > curTargetLayer }.map { it.second }
            if (others.any { it.contains(px.toInt(), py.toInt()) }) {
                for (f in listOf(0.25f, 0.15f, 0.35f, 0.75f, 0.85f)) {
                    val cx = r.left + r.width() * f + offX
                    if (others.none { it.contains(cx.toInt(), py.toInt()) }) {
                        px = cx
                        break
                    }
                }
            }
        }
        val path = Path().apply { moveTo(px, py) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 90))
            .build()
        if (overlayRect().contains(px.toInt(), py.toInt())) {
            // titik ketuk tertutup bubble: tembuskan sentuhan sebentar supaya tidak malah menekan bubble
            setOverlayTouchable(false)
            uiHandler.postDelayed({
                sendGesture(gesture)
                uiHandler.postDelayed({ setOverlayTouchable(true) }, 400)
            }, 150)
            return true
        }
        return sendGesture(gesture)
    }

    companion object {
        @Volatile var instance: AutomationService? = null
        private const val IG_PACKAGE = "com.instagram.android"
        private val TIKTOK_PACKAGES = setOf(
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go"
        )
        // Ubah ke true kalau suatu saat mau mengerjakan tugas TikTok lagi
        private const val WALLET_EVERY = 100          // cek dompet setelah tiap 100 misi (per layar)
        private const val POCKET_UNLOCK_MS = 1500L       // tahan tombol SAKU segini lama untuk buka kunci
        private const val WITHDRAW_MIN = 0.20         // tarik saldo kalau sudah minimal $0,20
        private const val LOGIN_WAIT_MS = 90_000L               // halaman login: tunggu login otomatis sampai 90 detik sebelum refresh
        private const val STUCK_RESET_MS = 1_200_000L            // layar 20 menit tanpa misi selesai (layar lain jalan) -> direset
        private const val WALLET_PENDING_WAIT_MS = 3_600_000L   // ada penarikan belum cair -> cek dompet lagi 1 jam kemudian
        private const val WITHDRAW_COOLDOWN_MS = 7_200_000L     // setelah menarik, minimal 2 jam sebelum boleh menarik lagi
        private const val MAX_TARGET_FAILS = 2           // misi dibatalkan karena gagal sebanyak ini -> akun target diblokir
        private const val TARGET_BLOCK_MS = 86_400_000L  // lama blokir akun target: 24 jam
        private const val TIKTOK_ENABLED = false
        private val PRIORITY =
            if (TIKTOK_ENABLED) listOf(Platform.TIKTOK, Platform.INSTAGRAM) else listOf(Platform.INSTAGRAM)
        private const val TASKS_PER_BREAK = 10               // tiap 10 misi selesai -> istirahat (jalur aman, jangan diubah)
        private const val BREAK_MIN_MS = 120_000L            // 2 menit
        private const val BREAK_MAX_MS = 210_000L            // 3 menit 30 detik
        private const val LONG_BREAK_EVERY = 30              // tiap 30 misi Instagram -> istirahat panjang
        private const val LONG_BREAK_MIN_MS = 300_000L       // 5 menit
        private const val LONG_BREAK_MAX_MS = 600_000L       // 10 menit
        private const val EXTRA_PAUSE_MIN_MS = 60_000L       // tambahan setelah jeda situs selesai: 1 menit (dulu 5)
        private const val EXTRA_PAUSE_MAX_MS = 180_000L      // ... sampai 3 menit (dulu 15)
        private const val MAX_SITE_PAUSE_MS = 7_200_000L     // batas atas jeda situs yang dibaca dari layar: 2 jam
        private const val WAIT_REFRESH_MS = 60_000L         // saat semua platform jeda/habis: cek ulang tiap 1 menit
        private const val EMPTY_RETRY_IG_MS = 120_000L       // misi Instagram habis -> cek lagi 2 menit kemudian
        private const val EMPTY_RETRY_TIKTOK_MS = 300_000L   // misi TikTok habis -> cek lagi 5 menit kemudian
        private const val RESTRICT_BLOCK_MS = 1_800_000L     // TikTok membatasi aksi -> istirahat 30 menit
        private val TIKTOK_FRIEND_WORDS = setOf("teman", "friends")
        private const val MAX_PROFILE_TRIES = 3   // coba buka profil & cari tombol Ikuti maksimal 3x, lalu misi dibatalkan
        private const val MISMATCH_ACCEPT_MS = 2_500L   // profil baru dari link: terima kalau stabil 2,5 detik
        private const val PROFILE_TIMEOUT = 25_000L
        private const val LINK_REFRESH_TIMEOUT = 28_000L   // link profil IG tidak jalan -> refresh web
        private const val STALL_REFRESH_TIMEOUT = 25_000L  // bot macet -> refresh web
        private const val PAGE_LOAD_WAIT = 4_500L
        private const val MAX_TASK_REFRESH = 3
        private const val TASKS_URL = "https://pr.social/tasks"
        // Alamat halaman tugas TurboAbonnes. Kosong = dibaca otomatis dari kolom alamat Chrome.
        private const val TURBO_URL = ""
        private val FOLLOW_WORDS = setOf("ikuti", "follow")
        private val FOLLOWING_WORDS = setOf("mengikuti", "following", "diminta", "requested")
        private val ANCHOR_WORDS = setOf(
            "kirim", "pesan", "message", "berlangganan", "subscribe", "kontak", "hubungi",
            "contact", "email", "telepon", "call", "petunjuk", "directions"
        )
        private val BUTTON_WORDS = setOf(
            "ikuti", "follow", "balik", "back", "kirim", "pesan", "message",
            "berlangganan", "subscribe", "mengikuti", "following", "diminta", "requested",
            "kontak", "hubungi", "contact", "email", "telepon", "call", "petunjuk", "directions"
        )
    }
}
