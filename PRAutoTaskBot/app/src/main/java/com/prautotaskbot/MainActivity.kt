package com.prautotaskbot

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.prautotaskbot.databinding.ActivityMainBinding
import com.prautotaskbot.service.AutomationService
import com.prautotaskbot.service.FloatingBubbleService
import com.prautotaskbot.service.ScreenCaptureService
import com.prautotaskbot.ui.guide.GuideFragment
import com.prautotaskbot.ui.jeda.JedaFragment
import com.prautotaskbot.ui.wallet.WalletFragment
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Beri jarak dari status bar di atas (bar bawah mengurus jaraknya sendiri)
        ViewCompat.setOnApplyWindowInsetsListener(binding.container) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top)
            insets
        }

        // Cek permission overlay saat startup (untuk floating bubble)
        checkOverlayPermission()

        // Bar bawah: Utama (tutorial), Dompet (hasil), Setelan (jeda)
        binding.bottomNav.setOnItemSelectedListener { item ->
            val page: Fragment = when (item.itemId) {
                R.id.navWallet -> WalletFragment()
                R.id.navSettings -> JedaFragment()
                else -> GuideFragment()
            }
            supportFragmentManager.beginTransaction()
                .replace(R.id.container, page)
                .commit()
            true
        }
        if (savedInstanceState == null) {
            binding.bottomNav.selectedItemId = R.id.navGuide
        }

        // HP Android 10 ke bawah: minta izin rekam layar supaya bot bisa membaca layar
        if (Build.VERSION.SDK_INT < 30 && !ScreenCaptureService.isReady()) {
            startActivity(Intent(this, ScreenCapturePermissionActivity::class.java))
        }
    }

    private fun checkOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            // Tidak memaksa, hanya info. User bisa aktifkan dari Settings di app.
        }
    }

    fun requestOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(
                this,
                "Berikan izin 'Tampilkan di atas aplikasi lain' untuk Floating Bubble",
                Toast.LENGTH_LONG
            ).show()
        } else {
            startFloatingBubble()
        }
    }

    fun startFloatingBubble() {
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        val intent = Intent(this, FloatingBubbleService::class.java)
        startForegroundService(intent)
        Toast.makeText(this, "Floating Bubble diaktifkan", Toast.LENGTH_SHORT).show()
    }

    fun stopFloatingBubble() {
        val intent = Intent(this, FloatingBubbleService::class.java)
        stopService(intent)
        Toast.makeText(this, "Floating Bubble dimatikan", Toast.LENGTH_SHORT).show()
    }

    fun openPrSocial() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://pr.social"))
        startActivity(intent)
    }
}
