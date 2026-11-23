package com.shuangqiao.ancsdetector.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.history.HistoryRecord
import com.shuangqiao.ancsdetector.service.OtpPlainDisplay
import java.text.DateFormat
import java.util.Date

/**
 * 单行通知记录当前的动作模式（双向滑动手势）。
 *  - [RowActionMode.REVEAL_START]：内容层右移，露出左侧「置顶 / 取消置顶」书签按钮。
 *  - [RowActionMode.REVEAL_END]：内容层左移，露出右侧「删除」书签按钮。
 */
enum class RowActionMode { NONE, REVEAL_START, REVEAL_END }

/**
 * 通知记录列表适配器。
 *
 * 手势与交互（满足「流畅无卡顿、点击按钮后正确执行」要求）：
 *  - 左滑（dx < 0）：内容层向左平移，露出紧贴右边缘的书签风「删除」按钮；松手越过阈值则保持展开，否则回弹。
 *  - 右滑（dx > 0）：内容层向右平移，露出紧贴左边缘的书签风「置顶 / 取消置顶」按钮；同上阈值判定。
 *  - 露出宽度随手指位移等比展开，钳制在 [-按钮宽, +按钮宽]，最大露出宽度即按钮宽度。
 *  - 点击已展开面板背后的内容区：收起面板。
 *  - 点击普通行：展开/收起正文。
 *  - 长按不再触发任何动作（原「长按复制 / 长按删除」已移除）。
 *
 * 同一时刻仅允许一行处于展开态，滚动或新数据到达时会自动收起其它行。
 */
class HistoryListAdapter(
    private val context: Context,
    private val onCopyOtp: (HistoryRecord) -> Unit,
    private val onDelete: (HistoryRecord) -> Unit,
    private val onTogglePin: (HistoryRecord) -> Unit,
) : BaseAdapter() {
    private var records: List<HistoryRecord> = emptyList()
    private val expandedIds = mutableSetOf<String>()
    /** 历史列表默认最多展示条数；超出时由调用方显示「展开」入口。 */
    private var visibleLimit: Int = DEFAULT_VISIBLE_LIMIT

    companion object {
        /** 历史列表默认最多展示条数（超出时显示「展开」入口）。 */
        const val DEFAULT_VISIBLE_LIMIT = 10
    }
    private var activeId: String? = null
    private var activeMode: RowActionMode = RowActionMode.NONE

    fun submitList(newRecords: List<HistoryRecord>) {
        if (activeId != null && newRecords.none { it.id == activeId }) {
            activeId = null
            activeMode = RowActionMode.NONE
        }
        records = newRecords
        expandedIds.retainAll(newRecords.mapTo(mutableSetOf(), HistoryRecord::id))
        notifyDataSetChanged()
    }

    /** 收起当前打开的动作面板（滚动时调用）。 */
    fun closeActive() {
        if (activeMode != RowActionMode.NONE) {
            activeId = null
            activeMode = RowActionMode.NONE
            notifyDataSetChanged()
        }
    }

    /** 是否有行的操作面板处于展开态（供返回导航判断是否需要先收起面板）。 */
    fun hasOpenPanel(): Boolean = activeMode != RowActionMode.NONE

    override fun getCount(): Int = minOf(records.size, visibleLimit)

    /** 是否还有超出「可见上限」的条目（调用方据此显示「展开」入口）。 */
    fun hasMore(): Boolean = records.size > visibleLimit

    /** 全部记录数（含未展示部分）。 */
    fun totalCount(): Int = records.size

    /** 调高可见上限（如展开全部）；之后新记录到达仍保持该上限。 */
    fun setVisibleLimit(limit: Int) {
        if (visibleLimit == limit) return
        visibleLimit = limit
        notifyDataSetChanged()
    }

    override fun getItem(position: Int): HistoryRecord = records[position]

    override fun getItemId(position: Int): Long = getItem(position).id.hashCode().toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val record = getItem(position)
        val row = (convertView as? HistoryRowView) ?: HistoryRowView(context)
        val isActive = record.id == activeId
        val expanded = record.id in expandedIds
        row.bind(
            record = record,
            expanded = expanded,
            actionMode = if (isActive) activeMode else RowActionMode.NONE,
            summaryValue = summaryValue(record, expanded),
            onToggleExpand = {
                if (!expandedIds.add(record.id)) expandedIds.remove(record.id)
                notifyDataSetChanged()
            },
            onClose = { closeActive() },
            onOpenStart = { setActive(record.id, RowActionMode.REVEAL_START) },
            onOpenEnd = { setActive(record.id, RowActionMode.REVEAL_END) },
            onCopy = { onCopyOtp(record) },
            onDelete = { onDelete(record) },
            onTogglePin = { onTogglePin(record) },
        )
        return row
    }

    private fun setActive(id: String, mode: RowActionMode) {
        if (activeId == id && activeMode == mode) return
        activeId = id
        activeMode = mode
        notifyDataSetChanged()
    }

    /** 行摘要文本；验证码按 [OtpPlainDisplay] 完整明文展示，非验证码行保持原逻辑。 */
    private fun summaryValue(record: HistoryRecord, expanded: Boolean): String {
        val otp = record.otp
        return if (otp != null) {
            // 验证码通知：来源映射（95566→中国银行 95566）且验证码原样完整，不打码/截断/占位符。
            context.getString(
                R.string.history_otp_summary,
                OtpPlainDisplay.source(record.source),
                OtpPlainDisplay.otp(otp),
            )
        } else {
            val title = record.title.trim().takeIf {
                it.isNotEmpty() && !it.equals(record.source, ignoreCase = true)
            }
            val firstBodyLine = record.body.lineSequence().firstOrNull()?.trim().orEmpty()
            val detail = title ?: firstBodyLine
            listOf(record.source, detail)
                .filter(String::isNotBlank)
                .joinToString("  ")
        }
    }

    @SuppressLint("ViewConstructor")
    private class HistoryRowView(context: Context) : FrameLayout(context) {
        // 单个书签按钮的宽度：既是按钮/面板宽度，也是该方向的最大露出宽度（不额外留白）。
        private val actionWidth = dp(88)
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        /** 左侧书签按钮（Gravity.START）：右滑露出，用于切换置顶。默认隐藏，仅在该侧被滑出时可见。 */
        private val pinButton = Button(context).apply {
            contentDescription = context.getString(R.string.action_pin_description)
            isAllCaps = false
            gravity = Gravity.CENTER
            minWidth = 0
            minimumWidth = 0
            visibility = View.INVISIBLE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = bookmarkDrawable(context.getColor(R.color.primary), notchOnStart = false)
            setCompoundDrawables(null, sizedWhiteIcon(R.drawable.ic_pin, dp(32)), null, null)
        }

        /** 右侧书签按钮（Gravity.END）：左滑露出，用于删除。默认隐藏，仅在该侧被滑出时可见。 */
        private val deleteButton = Button(context).apply {
            contentDescription = context.getString(R.string.action_delete_description)
            isAllCaps = false
            gravity = Gravity.CENTER
            minWidth = 0
            minimumWidth = 0
            visibility = View.INVISIBLE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = bookmarkDrawable(context.getColor(R.color.action_destructive), notchOnStart = true)
            setCompoundDrawables(null, sizedWhiteIcon(R.drawable.ic_delete, dp(32)), null, null)
        }

        private val contentLayer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // 动作按钮为 MATCH_PARENT，这里保证行高不低于 48dp 触摸下限（无复制按钮的行原本只有约 44dp）。
            minimumHeight = dp(48)
            setPadding(dp(16), dp(12), dp(12), dp(12))
            background = context.getDrawable(R.drawable.bg_history_card)
        }

        private val summaryText = TextView(context)
        private val inlineCopyButton = Button(context, null, 0, R.style.Widget_Shuangqiao_Button_Tonal)
        private val bodyText = TextView(context)
        private val timestampText = TextView(context)
        /** 展开态显示在时间戳右侧的「来自 XXX」来源标签（Material 风格胶囊）。 */
        private val sourceChip = TextView(context)
        /** 时间戳与来源标签的同一行容器：时间戳占满左侧、来源胶囊贴右。 */
        private val metaRow = LinearLayout(context)
        /** 折叠态显示在标题最前方的单字来源标志（如「闲」= 闲鱼）。 */
        private val sourceBadge = TextView(context)

        private var currentActionMode: RowActionMode = RowActionMode.NONE
        private var onToggleExpand: () -> Unit = {}
        private var onClose: () -> Unit = {}
        private var onOpenStart: () -> Unit = {}
        private var onOpenEnd: () -> Unit = {}
        private var onCopy: () -> Unit = {}
        private var onDelete: () -> Unit = {}
        private var onTogglePin: () -> Unit = {}

        private val gestureDetector: GestureDetector
        private var record: HistoryRecord? = null
        private var dragging = false
        /** 已锁定为纵向滚动：后续 MOVE 一律不消费，交回 ListView。 */
        private var verticalLocked = false
        /** 正在播放回弹/展开动画：此时 bind() 不得直接把 translationX 跳到终点。 */
        private var settling = false
        private var downX = 0f
        private var downY = 0f
        private var dragStartTranslation = 0f

        init {
            layoutParams = AbsListView.LayoutParams(
                AbsListView.LayoutParams.MATCH_PARENT,
                AbsListView.LayoutParams.WRAP_CONTENT,
            )

            // 底层：两个独立的单按钮面板，紧贴条目左右边缘，零间距。
            // 高度先给最小值，布局完成后同步为内容层（卡片）高度，避免 MATCH_PARENT 溢出卡片。
            addView(pinButton, LayoutParams(actionWidth, dp(48)).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL })
            addView(deleteButton, LayoutParams(actionWidth, dp(48)).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL })
            contentLayer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                syncActionHeights()
            }

            // 内容层（可横向拖动）
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            summaryText.apply {
                textSize = 15f
                setTextColor(context.getColor(R.color.text_primary))
                setTypeface(typeface, Typeface.BOLD)
            }
            // 折叠态来源标志：标题最前方的小方块单字（如「闲」= 闲鱼），仅折叠态可见；
            // 展开态由下方「来自 XXX」胶囊承载完整来源，避免重复。
            sourceBadge.apply {
                textSize = 12f
                setTextColor(context.getColor(R.color.on_primary_container))
                background = context.getDrawable(R.drawable.bg_source_badge)
                setPadding(dp(5), dp(1), dp(5), dp(1))
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                visibility = View.GONE
            }
            val badgeLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            badgeLp.marginEnd = dp(6)
            topRow.addView(sourceBadge, badgeLp)
            topRow.addView(summaryText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            inlineCopyButton.apply {
                text = context.getString(R.string.copy_otp)
                contentDescription = context.getString(R.string.action_copy_otp_description)
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(48)
                minimumHeight = dp(48)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = context.getDrawable(R.drawable.bg_button_capsule)
                setTextColor(context.getColorStateList(R.color.tonal_button_text))
            }
            topRow.addView(inlineCopyButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            contentLayer.addView(topRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            bodyText.apply {
                textSize = 14f
                setTextColor(context.getColor(R.color.text_body))
                setPadding(0, dp(8), 0, 0)
            }
            contentLayer.addView(bodyText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            timestampText.apply {
                textSize = 12f
                setTextColor(context.getColor(R.color.text_secondary))
                setPadding(0, dp(6), 0, 0)
            }
            // 「来自 XXX」来源标签：Material 3 风格胶囊（ripple + primary_container 底色 +
            // on_primary_container 文字），仅展开态可见，贴在时间戳右侧空白处。
            sourceChip.apply {
                textSize = 12f
                setTextColor(context.getColor(R.color.on_primary_container))
                background = context.getDrawable(R.drawable.bg_source_chip)
                setPadding(dp(8), dp(2), dp(8), dp(2))
                gravity = Gravity.CENTER
                visibility = View.GONE
            }
            // 时间戳占满左侧、来源胶囊贴右，二者同一行。
            metaRow.apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            metaRow.addView(timestampText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            metaRow.addView(sourceChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            contentLayer.addView(metaRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            addView(contentLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            gestureDetector = GestureDetector(
                context,
                object : GestureDetector.SimpleOnGestureListener() {
                    // 长按不再触发任何动作。
                    override fun onSingleTapUp(e: MotionEvent): Boolean {
                        when (currentActionMode) {
                            RowActionMode.REVEAL_START, RowActionMode.REVEAL_END -> onClose()
                            RowActionMode.NONE -> onToggleExpand()
                        }
                        return true
                    }
                },
            )

            contentLayer.setOnTouchListener { _, event ->
                val gdHandled = gestureDetector.onTouchEvent(event)
                var consume = gdHandled
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        dragStartTranslation = contentLayer.translationX
                        dragging = false
                        verticalLocked = false
                        settling = false
                        // 必须返回 true 认领手势，否则后续 MOVE/UP 不会下发到本监听器。
                        consume = true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (verticalLocked) {
                            // 已判定为纵向滚动：持续不消费，让 ListView 接管。
                            consume = false
                        } else if (dragging) {
                            applyDragTranslation((dragStartTranslation + dx).coerceIn(-actionWidth.toFloat(), actionWidth.toFloat()))
                            consume = true
                        } else if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                            // 横向滑动：锁定为滑动手势，禁止父级（ListView）拦截滚动。
                            dragging = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            applyDragTranslation((dragStartTranslation + dx).coerceIn(-actionWidth.toFloat(), actionWidth.toFloat()))
                            consume = true
                        } else if (Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                            // 纵向滑动：交给 ListView 纵向滚动，本行不消费。
                            verticalLocked = true
                            consume = false
                        } else {
                            consume = true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val cancelled = event.action == MotionEvent.ACTION_CANCEL
                        if (dragging) {
                            dragging = false
                            if (cancelled) {
                                // 父级接管 / 手势取消：回到当前模式应有的位置，避免半开残留；
                                // 取消路径不触发 bind()，需按当前已提交模式手动复位按钮可见性。
                                settling = true
                                animateTranslate(translationFor(currentActionMode))
                                pinButton.visibility = if (currentActionMode == RowActionMode.REVEAL_START) View.VISIBLE else View.INVISIBLE
                                deleteButton.visibility = if (currentActionMode == RowActionMode.REVEAL_END) View.VISIBLE else View.INVISIBLE
                            } else {
                                val current = contentLayer.translationX
                                when {
                                    current <= -actionWidth * 0.5f -> {
                                        settling = true
                                        onOpenEnd()
                                        animateTranslate(-actionWidth.toFloat())
                                    }
                                    current >= actionWidth * 0.5f -> {
                                        settling = true
                                        onOpenStart()
                                        animateTranslate(actionWidth.toFloat())
                                    }
                                    else -> {
                                        settling = true
                                        onClose()
                                        animateTranslate(0f)
                                    }
                                }
                            }
                            consume = true
                        } else {
                            if (cancelled && currentActionMode == RowActionMode.NONE && contentLayer.translationX != 0f) {
                                animateTranslate(0f)
                            }
                            consume = gdHandled
                        }
                        verticalLocked = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                consume
            }
        }

        fun bind(
            record: HistoryRecord,
            expanded: Boolean,
            actionMode: RowActionMode,
            summaryValue: String,
            onToggleExpand: () -> Unit,
            onClose: () -> Unit,
            onOpenStart: () -> Unit,
            onOpenEnd: () -> Unit,
            onCopy: () -> Unit,
            onDelete: () -> Unit,
            onTogglePin: () -> Unit,
        ) {
            this.record = record
            this.currentActionMode = actionMode
            this.onToggleExpand = onToggleExpand
            this.onClose = onClose
            this.onOpenStart = onOpenStart
            this.onOpenEnd = onOpenEnd
            this.onCopy = onCopy
            this.onDelete = onDelete
            this.onTogglePin = onTogglePin
            dragging = false
            verticalLocked = false

            summaryText.text = summaryValue
            summaryText.maxLines = if (expanded) Int.MAX_VALUE else 1
            summaryText.ellipsize = if (expanded) null else TextUtils.TruncateAt.END

            bodyText.text = record.body.ifBlank { record.title }
            bodyText.visibility = if (expanded && bodyText.text.isNotBlank()) View.VISIBLE else View.GONE
            timestampText.text = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(Date(record.timestampMillis))
            timestampText.visibility = if (expanded) View.VISIBLE else View.GONE
            // 展开后在时间戳右侧的空白处显示「来自 XXX」来源标签。
            sourceChip.text = context.getString(R.string.history_source_format, SourceLabels.appName(context, record.appIdentifier))
            sourceChip.visibility = if (expanded) View.VISIBLE else View.GONE
            // 折叠态在标题最前方显示单字来源标志（如「闲」= 闲鱼）；展开态由下方胶囊承载完整来源。
            sourceBadge.text = SourceLabels.badgeChar(context, record.appIdentifier)
            sourceBadge.visibility = if (expanded) View.GONE else View.VISIBLE

            inlineCopyButton.visibility = if (record.otp != null) View.VISIBLE else View.GONE
            inlineCopyButton.contentDescription = context.getString(R.string.action_copy_otp_description)
            inlineCopyButton.setOnClickListener { onCopy() }

            // 按钮只保留图标，功能语义由 contentDescription 承载。已置顶时切换为「取消置顶」
            // 图标（图钉+斜杠），与未置顶的图钉图标区分。
            val pinned = record.pinned
            // 两态适配：收起态保持单图标；展开（两行）态图标+文字竖排、图标略放大，
            // 按钮高度由 syncActionHeights() 同步为整行高，避免「图标仍按单行设计」的错位感。
            if (expanded) {
                pinButton.setText(if (pinned) R.string.action_unpin else R.string.action_pin)
                deleteButton.setText(R.string.action_delete)
                pinButton.setTextColor(android.graphics.Color.WHITE)
                deleteButton.setTextColor(android.graphics.Color.WHITE)
                pinButton.textSize = 12f
                deleteButton.textSize = 12f
                pinButton.setCompoundDrawables(
                    null,
                    sizedWhiteIcon(if (pinned) R.drawable.ic_unpin else R.drawable.ic_pin, dp(36)),
                    null,
                    null,
                )
                deleteButton.setCompoundDrawables(
                    null,
                    sizedWhiteIcon(R.drawable.ic_delete, dp(36)),
                    null,
                    null,
                )
            } else {
                pinButton.text = ""
                deleteButton.text = ""
                pinButton.setCompoundDrawables(
                    null,
                    sizedWhiteIcon(if (pinned) R.drawable.ic_unpin else R.drawable.ic_pin, dp(32)),
                    null,
                    null,
                )
                deleteButton.setCompoundDrawables(
                    null,
                    sizedWhiteIcon(R.drawable.ic_delete, dp(32)),
                    null,
                    null,
                )
            }
            pinButton.contentDescription = if (pinned) {
                context.getString(R.string.action_unpin_description)
            } else {
                context.getString(R.string.action_pin_description)
            }
            pinButton.setOnClickListener { onTogglePin() }
            deleteButton.contentDescription = context.getString(R.string.action_delete_description)
            deleteButton.setOnClickListener { onDelete() }

            // 动作按钮仅在对应的滑动露出态可见：右滑露出置顶（START）、左滑露出删除（END）。
            // 其余任何状态（折叠 / 展开 / 回收复用）一律 INVISIBLE，杜绝被内容卡片“漏出”
            // 或行高异常导致的「两个 UI 异常放大」问题。
            pinButton.visibility = if (actionMode == RowActionMode.REVEAL_START) View.VISIBLE else View.INVISIBLE
            deleteButton.visibility = if (actionMode == RowActionMode.REVEAL_END) View.VISIBLE else View.INVISIBLE

            if (!settling) {
                contentLayer.translationX = translationFor(actionMode)
            }
        }

        /** 各模式对应的内容层位移：右滑为正（露左侧置顶），左滑为负（露右侧删除）。 */
        private fun translationFor(mode: RowActionMode): Float = when (mode) {
            RowActionMode.NONE -> 0f
            RowActionMode.REVEAL_START -> actionWidth.toFloat()
            RowActionMode.REVEAL_END -> -actionWidth.toFloat()
        }

        /**
         * 把左右两个动作按钮的高度同步为内容层（卡片）的实际高度，使按钮底色完全收在
         * 信息条范围内、不上下溢出；内容行展开/收起导致卡片高度变化时也会随之更新。
         */
        private fun syncActionHeights() {
            val target = contentLayer.height
            if (target <= 0) return
            setActionHeight(pinButton, target)
            setActionHeight(deleteButton, target)
        }

        private fun setActionHeight(button: Button, height: Int) {
            val lp = button.layoutParams as? LayoutParams ?: return
            if (lp.height == height) return
            lp.height = height
            button.layoutParams = lp
        }

        /**
         * 拖动过程中根据卡片位移方向即时显示对应一侧的露出按钮，使拖动期间露出的区域不再空白；
         * 方向反转时（tx 由正转负或反之）两侧按钮随之切换。按钮最终可见性仍以 [bind] 按
         * 最终模式确定，此处只保证拖动期间的视觉连续性。
         */
        private fun applyDragTranslation(tx: Float) {
            contentLayer.translationX = tx
            when {
                tx > 0f -> {
                    pinButton.visibility = View.VISIBLE
                    deleteButton.visibility = View.INVISIBLE
                }
                tx < 0f -> {
                    deleteButton.visibility = View.VISIBLE
                    pinButton.visibility = View.INVISIBLE
                }
                else -> {
                    pinButton.visibility = View.INVISIBLE
                    deleteButton.visibility = View.INVISIBLE
                }
            }
        }

        private fun animateTranslate(targetX: Float) {
            if (!ValueAnimator.areAnimatorsEnabled()) {
                contentLayer.translationX = targetX
                settling = false
                return
            }
            settling = true
            ObjectAnimator.ofFloat(contentLayer, View.TRANSLATION_X, targetX).apply {
                duration = 180L
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        settling = false
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        settling = false
                    }
                })
                start()
            }
        }

        /** 书签（票根）形状背景：外侧圆角、内侧（朝向卡片的一边）带三角缺口。 */
        private fun bookmarkDrawable(
            @ColorInt color: Int,
            notchOnStart: Boolean,
            radiusDp: Int = 14,
            notchDepthDp: Int = 8,
            notchHalfDp: Int = 11,
        ) = BookmarkDrawable(
            color = color,
            radiusPx = dp(radiusDp).toFloat(),
            notchDepthPx = dp(notchDepthDp).toFloat(),
            notchHalfPx = dp(notchHalfDp).toFloat(),
            notchOnStart = notchOnStart,
        )

        private fun whiteIcon(resId: Int): Drawable? =
            context.getDrawable(resId)?.mutate()?.apply { setTint(Color.WHITE) }

        /**
         * 白色图标并强制指定边长（px）。按钮已改为纯图标，用固定尺寸避免不同矢量 intrinsic
         * 尺寸不一致，保证两个书签按钮的图标大小与边框协调。
         */
        private fun sizedWhiteIcon(resId: Int, sizePx: Int): Drawable? =
            whiteIcon(resId)?.apply {
                setBounds(0, 0, sizePx, sizePx)
            }

        /**
         * 书签形状 Drawable：圆角矩形，靠卡片的一侧（内侧）中部挖一个三角缺口。
         * [notchOnStart] 为 true 表示按钮贴在条目右侧、缺口在左边（删除）；反之为贴在左侧的按钮（置顶）。
         */
        private class BookmarkDrawable(
            @ColorInt color: Int,
            private val radiusPx: Float,
            private val notchDepthPx: Float,
            private val notchHalfPx: Float,
            private val notchOnStart: Boolean,
        ) : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
            private val path = Path()

            override fun draw(canvas: Canvas) {
                val b = bounds
                val l = b.left.toFloat()
                val t = b.top.toFloat()
                val r = b.right.toFloat()
                val bo = b.bottom.toFloat()
                val cy = (t + bo) / 2f
                val radius = radiusPx.coerceAtMost((r - l) / 2f).coerceAtMost((bo - t) / 2f)
                path.reset()
                if (notchOnStart) {
                    // 右侧按钮：右上下圆角，左边缘中部三角缺口。
                    path.moveTo(l, t)
                    path.lineTo(r - radius, t)
                    path.arcTo(RectF(r - 2 * radius, t, r, t + 2 * radius), -90f, 90f)
                    path.lineTo(r, bo - radius)
                    path.arcTo(RectF(r - 2 * radius, bo - 2 * radius, r, bo), 0f, 90f)
                    path.lineTo(l, bo)
                    path.lineTo(l, cy + notchHalfPx)
                    path.lineTo(l + notchDepthPx, cy)
                    path.lineTo(l, cy - notchHalfPx)
                } else {
                    // 左侧按钮：左上下圆角，右边缘中部三角缺口。
                    path.moveTo(r, t)
                    path.lineTo(l + radius, t)
                    path.arcTo(RectF(l, t, l + 2 * radius, t + 2 * radius), 270f, -90f)
                    path.lineTo(l, bo - radius)
                    path.arcTo(RectF(l, bo - 2 * radius, l + 2 * radius, bo), 180f, -90f)
                    path.lineTo(r, bo)
                    path.lineTo(r, cy + notchHalfPx)
                    path.lineTo(r - notchDepthPx, cy)
                    path.lineTo(r, cy - notchHalfPx)
                }
                path.close()
                canvas.drawPath(path, paint)
            }

            override fun setAlpha(alpha: Int) {
                paint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                paint.colorFilter = colorFilter
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun getOpacity(): Int = PixelFormat.OPAQUE
        }

        private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    }
}
