package com.prautotaskbot.ui.guide

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.prautotaskbot.R
import com.prautotaskbot.ScreenCapturePermissionActivity
import com.prautotaskbot.databinding.FragmentGuideBinding
import com.prautotaskbot.service.AutomationService

/** Tab Utama: cara kerja bot + langkah mengaktifkan, dengan tombol pintasan ke pengaturan HP. */
class GuideFragment : Fragment() {

    private var _binding: FragmentGuideBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentGuideBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Langkah 1: info aplikasi (di sana ada titik tiga -> Izinkan setelan terbatas)
        binding.btnAppInfo.setOnClickListener {
            toast("Ketuk titik tiga (⋮) di pojok kanan atas, lalu Izinkan setelan terbatas")
            open(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", requireContext().packageName, null)
                )
            )
        }

        // Langkah 2: Aksesibilitas
        binding.btnAccessibility.setOnClickListener {
            toast("Cari PR Auto Task Bot, lalu nyalakan")
            open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        // Langkah 3: izin rekam layar, hanya untuk Android 10 ke bawah
        if (Build.VERSION.SDK_INT >= 30) {
            binding.btnRecord.visibility = View.GONE
            binding.tvRecordSteps.text = "HP kamu Android 11 ke atas, jadi langkah ini tidak perlu. Langsung lanjut ke langkah 4."
        } else {
            binding.btnRecord.setOnClickListener {
                open(Intent(requireContext(), ScreenCapturePermissionActivity::class.java))
            }
        }

        // Langkah 4: baterai
        binding.btnBattery.setOnClickListener {
            toast("Cari PR Auto Task Bot, lalu pilih Tanpa pembatasan")
            open(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", requireContext().packageName, null)
                )
            )
        }
    }

    override fun onResume() {
        super.onResume()
        showAccessibilityStatus()
    }

    /** Tulisan status di langkah 2, diperbarui tiap kembali dari pengaturan. */
    private fun showAccessibilityStatus() {
        val on = AutomationService.instance != null
        binding.tvAksesStatus.text =
            if (on) "Status sekarang: sudah menyala ✓" else "Status sekarang: belum menyala"
        binding.tvAksesStatus.setTextColor(
            ContextCompat.getColor(requireContext(), if (on) R.color.status_running else R.color.status_paused)
        )
    }

    private fun open(intent: Intent, fallback: Intent? = null) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            if (fallback != null) {
                try {
                    startActivity(fallback)
                    return
                } catch (_: Exception) {
                }
            }
            toast("Pengaturan tidak bisa dibuka dari sini. Buka manual lewat menu Pengaturan HP.")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
