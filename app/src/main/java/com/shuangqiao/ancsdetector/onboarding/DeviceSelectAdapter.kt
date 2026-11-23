package com.shuangqiao.ancsdetector.onboarding

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView
import com.shuangqiao.ancsdetector.BondedDeviceItem
import com.shuangqiao.ancsdetector.R

/**
 * Renders the onboarding "select your iPhone" list with a per-device icon.
 * All iPhone variants share one unified icon (the dynamic-island / 15 Pro silhouette);
 * non-iPhone bonded devices fall back to a generic phone glyph.
 */
class DeviceSelectAdapter(
    private val context: Context,
    private val items: List<BondedDeviceItem>,
) : BaseAdapter() {

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): Any? = items.getOrNull(position)
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context)
            .inflate(R.layout.item_device_select, parent, false)
        val item = items[position]
        view.findViewById<TextView>(R.id.deviceName).text = item.onboardingDisplayName()
        view.findViewById<ImageView>(R.id.deviceIcon)
            .setImageResource(resolveDeviceIcon(item.name))
        return view
    }

    private fun resolveDeviceIcon(name: String): Int {
        val normalized = name.lowercase()
        return if (normalized.contains("iphone")) {
            R.drawable.ic_iphone_dynamic_island
        } else {
            R.drawable.ic_device_phone
        }
    }
}
