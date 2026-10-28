package com.shuangqiao.ancsdetector.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.history.HistoryRecord
import java.text.DateFormat
import java.util.Date

class HistoryListAdapter(
    private val context: Context,
    private val onCopyOtp: (HistoryRecord) -> Unit,
) : BaseAdapter() {
    private var records: List<HistoryRecord> = emptyList()
    private val expandedIds = mutableSetOf<String>()

    fun submitList(newRecords: List<HistoryRecord>) {
        records = newRecords
        expandedIds.retainAll(newRecords.mapTo(mutableSetOf(), HistoryRecord::id))
        notifyDataSetChanged()
    }

    override fun getCount(): Int = records.size

    override fun getItem(position: Int): HistoryRecord = records[position]

    override fun getItemId(position: Int): Long = getItem(position).id.hashCode().toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = convertView as? HistoryRowView ?: HistoryRowView(context)
        val record = getItem(position)
        row.bind(
            record = record,
            expanded = record.id in expandedIds,
            onToggle = {
                if (!expandedIds.add(record.id)) expandedIds.remove(record.id)
                notifyDataSetChanged()
            },
            onCopy = { onCopyOtp(record) },
        )
        return row
    }

    private class HistoryRowView(context: Context) : LinearLayout(context) {
        private val summaryText = TextView(context)
        private val copyButton = Button(context)
        private val bodyText = TextView(context)
        private val timestampText = TextView(context)

        init {
            orientation = VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.rgb(222, 226, 234))
            }

            val topRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            summaryText.apply {
                textSize = 15f
                setTextColor(Color.rgb(25, 28, 34))
                setTypeface(typeface, Typeface.BOLD)
            }
            topRow.addView(
                summaryText,
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
            )
            copyButton.apply {
                text = context.getString(R.string.copy_otp)
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            topRow.addView(copyButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(topRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            bodyText.apply {
                textSize = 14f
                setTextColor(Color.rgb(68, 72, 80))
                setPadding(0, dp(8), 0, 0)
            }
            addView(bodyText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            timestampText.apply {
                textSize = 12f
                setTextColor(Color.rgb(128, 133, 143))
                setPadding(0, dp(6), 0, 0)
            }
            addView(timestampText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        fun bind(
            record: HistoryRecord,
            expanded: Boolean,
            onToggle: () -> Unit,
            onCopy: () -> Unit,
        ) {
            summaryText.text = summary(record)
            summaryText.maxLines = if (expanded) Int.MAX_VALUE else 1
            summaryText.ellipsize = if (expanded) null else TextUtils.TruncateAt.END

            bodyText.text = record.body.ifBlank { record.title }
            bodyText.visibility = if (expanded && bodyText.text.isNotBlank()) View.VISIBLE else View.GONE
            timestampText.text = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(Date(record.timestampMillis))
            timestampText.visibility = if (expanded) View.VISIBLE else View.GONE

            copyButton.visibility = if (record.otp != null) View.VISIBLE else View.GONE
            copyButton.setOnClickListener { onCopy() }
            setOnClickListener { onToggle() }
        }

        private fun summary(record: HistoryRecord): String {
            record.otp?.let { otp -> return "${record.source}  验证码 $otp" }
            val title = record.title.trim().takeIf {
                it.isNotEmpty() && !it.equals(record.source, ignoreCase = true)
            }
            val firstBodyLine = record.body.lineSequence().firstOrNull()?.trim().orEmpty()
            val detail = title ?: firstBodyLine
            return listOf(record.source, detail)
                .filter(String::isNotBlank)
                .joinToString("  ")
        }

        private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    }
}