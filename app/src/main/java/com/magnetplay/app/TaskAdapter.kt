package com.magnetplay.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView

class TaskAdapter(
    private val onPlay: (TaskSnapshot) -> Unit,
    private val onTogglePause: (TaskSnapshot) -> Unit,
    private val onOpenFiles: (TaskSnapshot) -> Unit,
    private val onBoost: (TaskSnapshot) -> Unit,
    private val onMore: (TaskSnapshot) -> Unit
) : ListAdapter<TaskSnapshot, TaskAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(ctx, 14)
            setPadding(pad, pad, pad, dp(ctx, 10))
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(ctx, 14), dp(ctx, 6), dp(ctx, 14), dp(ctx, 6))
            }
            background = roundBg(ctx, Color.parseColor("#101829"), 16, Color.parseColor("#1F2B42"), 1)
        }

        // Top row: state pill + sequential badge + name
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val stateBadge = TextView(ctx).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
        }
        val seqBadge = TextView(ctx).apply {
            text = "顺序"
            textSize = 10f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2))
            background = roundBg(ctx, Color.parseColor("#1838BDF8"), 8, Color.parseColor("#4438BDF8"), 1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(ctx, 6) }
        }
        val fileBadge = TextView(ctx).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(ctx, 8) }
        }
        topRow.addView(stateBadge)
        topRow.addView(seqBadge)
        topRow.addView(fileBadge)

        val titleTv = TextView(ctx).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#F8FAFC"))
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 8) }
        }

        // Progress bar
        val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressDrawable = buildProgressDrawable(ctx)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(ctx, 6)
            ).apply { topMargin = dp(ctx, 10) }
        }

        // Metrics row + sparkline
        val midRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 8) }
        }
        val metaCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sizeRow = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        val speedRow = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 2) }
        }
        metaCol.addView(sizeRow)
        metaCol.addView(speedRow)

        val chart = SpeedChartView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 86), dp(ctx, 32)).apply {
                marginStart = dp(ctx, 8)
            }
        }
        midRow.addView(metaCol)
        midRow.addView(chart)

        // Divider
        val divider = View(ctx).apply {
            setBackgroundColor(Color.parseColor("#18233A"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(ctx, 1)
            ).apply { topMargin = dp(ctx, 10) }
        }

        // Action row
        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 8) }
        }

        val btnPlay = makePillButton(ctx, "▶ 边下边播", true)
        val btnPause = makePillButton(ctx, "暂停", false)
        val btnFiles = makePillButton(ctx, "文件", false)
        val btnBoost = makePillButton(ctx, "加速", false)
        val btnMore = makePillButton(ctx, "···", false)

        actions.addView(btnPlay)
        actions.addView(spacer(ctx, 6))
        actions.addView(btnPause)
        actions.addView(spacer(ctx, 6))
        actions.addView(btnFiles)
        actions.addView(spacer(ctx, 6))
        actions.addView(btnBoost)
        actions.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        actions.addView(btnMore)

        card.addView(topRow)
        card.addView(titleTv)
        card.addView(progressBar)
        card.addView(midRow)
        card.addView(divider)
        card.addView(actions)

        return VH(card, stateBadge, seqBadge, fileBadge, titleTv, progressBar, sizeRow, speedRow, chart, btnPlay, btnPause, btnFiles, btnBoost, btnMore)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val ctx = holder.itemView.context

        holder.stateBadge.text = item.stateLabel
        val (bgCol, fgCol) = when {
            item.errorMsg.isNotBlank() -> Color.parseColor("#2A121C") to Color.parseColor("#FB7185")
            item.isFinished -> Color.parseColor("#0D2B24") to Color.parseColor("#34D399")
            item.isPaused -> Color.parseColor("#1E293B") to Color.parseColor("#94A3B8")
            item.downloadRate > 0L -> Color.parseColor("#0B253A") to Color.parseColor("#38BDF8")
            else -> Color.parseColor("#2A2210") to Color.parseColor("#FBBF24")
        }
        holder.stateBadge.background = roundBg(ctx, bgCol, 8, fgCol, 1)
        holder.stateBadge.setTextColor(fgCol)

        holder.seqBadge.visibility = if (item.isSequential) View.VISIBLE else View.GONE
        holder.fileBadge.text = if (item.fileCount > 0) "${item.fileCount} 个文件" else "解析中…"
        holder.titleTv.text = item.name

        val pct = (item.progress * 100f)
        holder.progressBar.progress = (item.progress * 1000f).toInt().coerceIn(0, 1000)

        val sizeText = if (item.totalSize > 0L) {
            "${FormatUtils.bytes(item.downloadedSize)} / ${FormatUtils.bytes(item.totalSize)}  (${"%.1f".format(pct)}%)"
        } else {
            "正在获取文件大小…"
        }
        holder.sizeRow.text = sizeText

        val remaining = (item.totalSize - item.downloadedSize).coerceAtLeast(0L)
        holder.speedRow.text = when {
            item.errorMsg.isNotBlank() -> item.errorMsg.take(60)
            item.isFinished -> "✓ 下载完成 · 做种 ↑ ${FormatUtils.speed(item.uploadRate)}"
            item.isPaused -> "已暂停 · 种子 ${item.numSeeds} / 节点 ${item.numPeers}"
            else -> "↓ ${FormatUtils.speed(item.downloadRate)} · ↑ ${FormatUtils.speed(item.uploadRate)} · 剩余 ${FormatUtils.eta(remaining, item.downloadRate)} · 种子 ${item.numSeeds}/${item.numPeers}"
        }
        holder.speedRow.setTextColor(
            when {
                item.errorMsg.isNotBlank() -> Color.parseColor("#FB7185")
                item.isFinished -> Color.parseColor("#34D399")
                item.isPaused -> Color.parseColor("#64748B")
                item.numSeeds > 0 && item.downloadRate > 0L -> Color.parseColor("#38BDF8")
                item.numSeeds > 0 -> Color.parseColor("#34D399")
                else -> Color.parseColor("#FBBF24")
            }
        )

        holder.chart.setSamples(item.speedHistory)
        holder.chart.visibility = if (item.isPaused && item.downloadRate == 0L) View.INVISIBLE else View.VISIBLE

        val canPlay = item.hasMetadata && item.primaryVideoIndex >= 0
        holder.btnPlay.isEnabled = canPlay
        holder.btnPlay.alpha = if (canPlay) 1f else 0.42f
        holder.btnPlay.text = if (item.isFinished) "▶ 播放" else "▶ 边下边播"

        holder.btnPause.text = if (item.isPaused) "继续" else "暂停"
        holder.btnFiles.isEnabled = item.hasMetadata
        holder.btnFiles.alpha = if (item.hasMetadata) 1f else 0.45f

        holder.btnPlay.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onPlay(item)
        }
        holder.btnPause.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onTogglePause(item)
        }
        holder.btnFiles.setOnClickListener { onOpenFiles(item) }
        holder.btnBoost.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onBoost(item)
        }
        holder.btnMore.setOnClickListener { onMore(item) }
        holder.itemView.setOnClickListener {
            if (canPlay) onPlay(item) else if (item.hasMetadata) onOpenFiles(item) else onMore(item)
        }
        holder.itemView.setOnLongClickListener {
            onMore(item)
            true
        }
    }

    class VH(
        itemView: View,
        val stateBadge: TextView,
        val seqBadge: TextView,
        val fileBadge: TextView,
        val titleTv: TextView,
        val progressBar: ProgressBar,
        val sizeRow: TextView,
        val speedRow: TextView,
        val chart: SpeedChartView,
        val btnPlay: TextView,
        val btnPause: TextView,
        val btnFiles: TextView,
        val btnBoost: TextView,
        val btnMore: TextView
    ) : RecyclerView.ViewHolder(itemView)

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TaskSnapshot>() {
            override fun areItemsTheSame(a: TaskSnapshot, b: TaskSnapshot): Boolean = a.infoHash == b.infoHash
            override fun areContentsTheSame(a: TaskSnapshot, b: TaskSnapshot): Boolean = a == b
        }

        private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

        private fun spacer(ctx: Context, widthDp: Int): View = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, widthDp), 1)
        }

        private fun roundBg(ctx: Context, fill: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 0): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, radiusDp).toFloat()
                setColor(fill)
                if (strokeDp > 0) setStroke(dp(ctx, strokeDp), stroke)
            }
        }

        private fun makePillButton(ctx: Context, label: String, primary: Boolean): TextView {
            return TextView(ctx).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setTypeface(typeface, if (primary) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (primary) Color.parseColor("#04111F") else Color.parseColor("#CBD5E1"))
                setPadding(dp(ctx, 11), dp(ctx, 6), dp(ctx, 11), dp(ctx, 6))
                background = if (primary) {
                    roundBg(ctx, Color.parseColor("#38BDF8"), 10)
                } else {
                    roundBg(ctx, Color.parseColor("#162136"), 10, Color.parseColor("#24324C"), 1)
                }
            }
        }

        private fun buildProgressDrawable(ctx: Context): android.graphics.drawable.LayerDrawable {
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 4).toFloat()
                setColor(Color.parseColor("#1A263D"))
            }
            val fg = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#2563EB"), Color.parseColor("#38BDF8"))
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 4).toFloat()
            }
            val clip = android.graphics.drawable.ClipDrawable(fg, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)
            return android.graphics.drawable.LayerDrawable(arrayOf(bg, clip)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
        }
    }
}
