package com.prautotaskbot.ui.jeda

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.google.android.material.slider.RangeSlider
import com.prautotaskbot.data.stats.BotSettings
import com.prautotaskbot.databinding.FragmentJedaBinding
import kotlin.math.roundToInt

/** Tab Setelan: atur lama istirahat bot (terkecil dan terbesar). */
class JedaFragment : Fragment() {

    private var _binding: FragmentJedaBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentJedaBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext().applicationContext

        bind(binding.sliderShort, binding.tvShortValue) { lo, hi -> BotSettings.setShortRange(ctx, lo, hi) }
        bind(binding.sliderLong, binding.tvLongValue) { lo, hi -> BotSettings.setLongRange(ctx, lo, hi) }
        loadValues()

        binding.btnResetJeda.setOnClickListener {
            BotSettings.resetAll(ctx)
            loadValues()
        }
    }

    private fun loadValues() {
        val ctx = requireContext().applicationContext
        setSlider(binding.sliderShort, binding.tvShortValue, BotSettings.shortRange(ctx))
        setSlider(binding.sliderLong, binding.tvLongValue, BotSettings.longRange(ctx))
    }

    private fun setSlider(slider: RangeSlider, label: android.widget.TextView, range: Pair<Int, Int>) {
        val lo = (range.first / 60f).coerceIn(slider.valueFrom, slider.valueTo)
        val hi = (range.second / 60f).coerceIn(slider.valueFrom, slider.valueTo)
        slider.setValues(lo, hi)
        label.text = rangeText(lo, hi)
    }

    private fun bind(slider: RangeSlider, label: android.widget.TextView, save: (Int, Int) -> Unit) {
        slider.setLabelFormatter { menit(it) }
        slider.addOnChangeListener { s, _, _ ->
            val v = s.values
            label.text = rangeText(v[0], v[1])
        }
        slider.addOnSliderTouchListener(object : RangeSlider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: RangeSlider) {}
            override fun onStopTrackingTouch(slider: RangeSlider) {
                val v = slider.values
                save((v[0] * 60).roundToInt(), (v[1] * 60).roundToInt())
            }
        })
    }

    private fun rangeText(lo: Float, hi: Float) = "${menit(lo)} sampai ${menit(hi)}"

    /** 2.0 -> "2 menit", 3.5 -> "3,5 menit" */
    private fun menit(v: Float): String {
        val t = if (v % 1f == 0f) v.toInt().toString() else v.toString().replace('.', ',')
        return "$t menit"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
