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
        val opt = lines.filter {
            (it.norm == "follow" || it.norm.startsWith("follow ")) &&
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
        setStatus("Sheet Jenis tugas terbuka, opsi Follow belum bisa dipilih…")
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
                val nav = lines.filter { it.norm == "dompet" && it.rect.centerY() > h * 0.80f }
                    .maxByOrNull { it.rect.centerY() }
                if (nav != null) {
                    tap(nav.rect)
                    setStatus("Membuka Dompet…")
                    walletStep = 2
                    walletStepAt = now + 1000
                } else if (now - walletStepAt > 12_000L) {
                    walletFinish(now, false, "Menu Dompet tidak ketemu")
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

        // Sheet galat "Tugas tidak dapat dimulai" + tombol "Coba lagi" (logika di fungsi terpisah)
        if (handleStartError(lines, now, check == null && startBtn == null)) return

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
                if (staleList.remove(want))
