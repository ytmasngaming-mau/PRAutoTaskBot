package com.prautotaskbot.ui.wallet

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.prautotaskbot.data.stats.BotStats
import com.prautotaskbot.databinding.FragmentWalletBinding
import com.prautotaskbot.databinding.ItemWalletLayarBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Tab Dompet: misi selesai dan uang yang sudah ditarik, hari ini dan sepanjang masa, per layar. */
class WalletFragment : Fragment() {

    private var _binding: FragmentWalletBinding? = null
    private val binding get() = _binding!!

    private val localeId = Locale("id", "ID")

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWalletBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Angka diperbarui tiap beberapa detik selama tab ini terlihat (bot jalan di service terpisah)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    render()
                    delay(3000)
                }
            }
        }
    }

    private fun render() {
        val ctx = requireContext()
        val since = SimpleDateFormat("d MMM yyyy", localeId).format(Date(BotStats.since(ctx)))
        binding.tvSince.text = "Dicatat sejak $since"

        val list = binding.walletList
        list.removeAllViews()

        val tags = BotStats.tags(ctx)
        val snaps = tags.map { BotStats.read(ctx, it) }

        // Gabungan semua layar
        if (tags.size > 1) {
            addBlock(
                "SEMUA LAYAR",
                snaps.sumOf { it.usdToday }, snaps.sumOf { it.tasksToday },
                snaps.sumOf { it.usdTotal }, snaps.sumOf { it.tasksTotal }
            )
        }
        tags.forEachIndexed { i, tag ->
            val s = snaps[i]
            val title = if (tag == "S") "LAYAR UTAMA" else "LAYAR $tag"
            addBlock(title, s.usdToday, s.tasksToday, s.usdTotal, s.tasksTotal)
        }
    }

    private fun addBlock(title: String, usdToday: Double, tasksToday: Int, usdTotal: Double, tasksTotal: Int) {
        val b = ItemWalletLayarBinding.inflate(layoutInflater, binding.walletList, false)
        b.tvTitle.text = title
        b.tvUsdToday.text = usd(usdToday)
        b.tvTasksToday.text = "$tasksToday misi"
        b.tvUsdTotal.text = usd(usdTotal)
        b.tvTasksTotal.text = "$tasksTotal misi"
        binding.walletList.addView(b.root)
    }

    /** $0,20 / $1,2345 (koma sebagai pemisah desimal, minimal 2 angka di belakang koma) */
    private fun usd(v: Double): String {
        var s = String.format(localeId, "%.4f", v)
        val sep = s.indexOf(',')
        while (s.length - sep - 1 > 2 && s.endsWith("0")) s = s.dropLast(1)
        return "\$" + s
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
