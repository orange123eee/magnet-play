package com.magnetplay.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), TorrentEngine.Listener {

    private lateinit var engine: TorrentEngine
    private lateinit var repo: TaskRepository
    private lateinit var adapter: TaskAdapter

    private lateinit var statsTv: TextView
    private lateinit var clipBanner: LinearLayout
    private lateinit var clipTextTv: TextView
    private lateinit var emptyBox: LinearLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var sortBtn: TextView
    private lateinit var quickBar: LinearLayout
    private val filterChips = HashMap<TaskFilter, TextView>()

    private var currentFilter = TaskFilter.ALL
    private var currentSort = TaskSort.NEWEST
    private var searchQuery: String = ""
    private var allSnapshots: List<TaskSnapshot> = emptyList()
    private var lastClipboardMagnet: String? = null
    private var dismissedClipboardMagnet: String? = null
    private val ioExec = Executors.newSingleThreadExecutor()

    private val torrentPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importTorrentUri(uri)
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        engine = MagnetPlayApp.instance.engine
        repo = MagnetPlayApp.instance.repo

        setContentView(buildRootView())
        requestNotificationPermissionIfNeeded()
        showLastCrashIfPresent()
        handleIncomingIntent(intent)
        engine.addListener(this)
        checkForUpdatesSilentlyOnLaunch()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        checkClipboardForMagnet()
    }

    override fun onDestroy() {
        engine.removeListener(this)
        ioExec.shutdownNow()
        super.onDestroy()
    }

    private fun buildRootView(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#05080F"))
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        ViewCompat.setOnApplyWindowInsetsListener(column) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(10))
        }
        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(this).apply {
            text = "极速磁力播"
            textSize = 22f
            setTextColor(Color.parseColor("#F8FAFC"))
            setTypeface(typeface, Typeface.BOLD)
        }
        statsTv = TextView(this).apply {
            text = "↓ 0 B/s  ·  ↑ 0 B/s  ·  DHT 启动中"
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        brandCol.addView(titleTv)
        brandCol.addView(statsTv)

        val btnSearchToggle = headerIconButton("🔍") {
            val next = if (searchBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            searchBar.visibility = next
            if (next == View.GONE && searchInput.text.isNotEmpty()) {
                searchInput.setText("")
            }
        }
        val btnBoostAll = headerIconButton("⚡") {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            engine.boostTrackers(null)
        }
        val btnSettings = headerIconButton("⚙") {
            showSettingsSheet()
        }
        header.addView(brandCol)
        header.addView(btnSearchToggle)
        header.addView(spacer(6))
        header.addView(btnBoostAll)
        header.addView(spacer(6))
        header.addView(btnSettings)

        // Clipboard auto-detect banner
        clipBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = roundBg(Color.parseColor("#0D2338"), 14, Color.parseColor("#38BDF8"), 1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(14), dp(2), dp(14), dp(6)) }
        }
        val clipCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        clipCol.addView(TextView(this).apply {
            text = "检测到剪贴板磁力链接"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        })
        clipTextTv = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        clipCol.addView(clipTextTv)
        val clipAddBtn = TextView(this).apply {
            text = "立即添加"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#04111F"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundBg(Color.parseColor("#38BDF8"), 10)
            setOnClickListener {
                lastClipboardMagnet?.let { m ->
                    dismissedClipboardMagnet = m
                    clipBanner.visibility = View.GONE
                    if (engine.addMagnet(m)) DownloadService.ensureRunning(this@MainActivity)
                }
            }
        }
        val clipCloseBtn = TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(8), dp(4), dp(6), dp(4))
            setOnClickListener {
                dismissedClipboardMagnet = lastClipboardMagnet
                clipBanner.visibility = View.GONE
            }
        }
        clipBanner.addView(clipCol)
        clipBanner.addView(clipAddBtn)
        clipBanner.addView(clipCloseBtn)

        // Toggleable search & sort bar
        searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(2), dp(14), dp(6))
        }
        searchInput = EditText(this).apply {
            hint = "搜索任务名或 InfoHash…"
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            isSingleLine = true
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundBg(Color.parseColor("#101829"), 12, Color.parseColor("#24324C"), 1)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    renderList()
                }
            })
        }
        sortBtn = makeActionChip("排序：最新", false) {
            currentSort = when (currentSort) {
                TaskSort.NEWEST -> TaskSort.SPEED
                TaskSort.SPEED -> TaskSort.PROGRESS
                TaskSort.PROGRESS -> TaskSort.SIZE
                TaskSort.SIZE -> TaskSort.NEWEST
            }
            sortBtn.text = when (currentSort) {
                TaskSort.NEWEST -> "排序：最新"
                TaskSort.SPEED -> "排序：速度"
                TaskSort.PROGRESS -> "排序：进度"
                TaskSort.SIZE -> "排序：大小"
            }
            renderList()
        }
        searchBar.addView(searchInput)
        searchBar.addView(spacer(8))
        searchBar.addView(sortBtn)

        // Global quick action bar (shown when tasks exist)
        quickBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(0), dp(14), dp(6))
        }
        quickBar.addView(makeMiniChip("全部继续") {
            engine.resumeAll()
            DownloadService.ensureRunning(this)
        })
        quickBar.addView(spacer(6))
        quickBar.addView(makeMiniChip("全部暂停") { engine.pauseAll() })
        quickBar.addView(spacer(6))
        quickBar.addView(makeMiniChip("清理已完成") { confirmCleanCompleted() })
        quickBar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        quickBar.addView(makeMiniChip("网络体检") { showNetworkDiagnosticsSheet() })

        // Filter chips
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(4), dp(14), dp(8))
        }
        val filters = listOf(
            TaskFilter.ALL to "全部",
            TaskFilter.ACTIVE to "下载中",
            TaskFilter.COMPLETED to "已完成",
            TaskFilter.PAUSED to "已暂停"
        )
        filters.forEachIndexed { idx, (f, label) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(6), dp(14), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) marginStart = dp(8) }
                setOnClickListener {
                    currentFilter = f
                    updateChipStyles()
                    renderList()
                }
            }
            filterChips[f] = chip
            chipRow.addView(chip)
        }
        updateChipStyles()

        // Content container (RecyclerView + Empty state)
        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        adapter = TaskAdapter(
            onPlay = { snap ->
                if (snap.primaryVideoIndex >= 0) {
                    PlayerActivity.launch(this, snap.infoHash, snap.primaryVideoIndex, snap.name)
                } else {
                    showFileSelector(snap)
                }
            },
            onTogglePause = { snap ->
                engine.togglePause(snap.infoHash)
                DownloadService.ensureRunning(this)
            },
            onOpenFiles = { snap -> showFileSelector(snap) },
            onBoost = { snap -> engine.boostTrackers(snap.infoHash) },
            onMore = { snap -> showTaskMenu(snap) }
        )
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            this.adapter = this@MainActivity.adapter
            clipToPadding = false
            setPadding(0, dp(2), 0, dp(96))
        }

        emptyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(24), dp(32), dp(72))
        }
        emptyBox.addView(TextView(this).apply {
            text = "⚡"
            textSize = 42f
        })
        emptyBox.addView(TextView(this).apply {
            text = "还没有下载任务"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        emptyBox.addView(TextView(this).apply {
            text = "支持 magnet 磁力、InfoHash 批量添加与 .torrent 种子\n自动注入优选 Tracker · 边下边播零等待"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64748B"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        val emptyBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }
        emptyBtnRow.addView(makeActionChip("粘贴磁力", true) { showAddDialog() })
        emptyBtnRow.addView(spacer(8))
        emptyBtnRow.addView(makeActionChip("导入 .torrent", false) { launchTorrentPicker() })
        emptyBtnRow.addView(spacer(8))
        emptyBtnRow.addView(makeActionChip("网络体检", false) { showNetworkDiagnosticsSheet() })
        emptyBox.addView(emptyBtnRow)

        contentFrame.addView(recyclerView)
        contentFrame.addView(emptyBox)

        column.addView(header)
        column.addView(clipBanner)
        column.addView(searchBar)
        column.addView(chipRow)
        column.addView(quickBar)
        column.addView(contentFrame)

        // Extended FAB
        val fab = ExtendedFloatingActionButton(this).apply {
            text = "添加磁力 / 种子"
            setTextColor(Color.parseColor("#04111F"))
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            icon = ContextCompat.getDrawable(this@MainActivity, android.R.drawable.ic_input_add)
            iconTint = android.content.res.ColorStateList.valueOf(Color.parseColor("#04111F"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { setMargins(dp(18), dp(18), dp(18), dp(26)) }
            setOnClickListener { showAddDialog() }
        }
        ViewCompat.setOnApplyWindowInsetsListener(fab) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val lp = v.layoutParams as FrameLayout.LayoutParams
            lp.bottomMargin = bars.bottom + dp(20)
            v.layoutParams = lp
            insets
        }

        root.addView(column)
        root.addView(fab)
        return root
    }

    override fun onSnapshotsUpdated(list: List<TaskSnapshot>, totalDl: Long, totalUl: Long, dht: Long) {
        allSnapshots = list
        statsTv.text = "↓ ${FormatUtils.speed(totalDl)}  ·  ↑ ${FormatUtils.speed(totalUl)}  ·  DHT $dht 节点"
        renderList()
    }

    override fun onEventToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun renderList() {
        val filtered = FormatUtils.sortAndFilterTasks(allSnapshots, currentFilter, currentSort, searchQuery)
        adapter.submitList(filtered)
        emptyBox.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        quickBar.visibility = if (allSnapshots.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateChipStyles() {
        filterChips.forEach { (f, tv) ->
            val selected = f == currentFilter
            tv.setTextColor(if (selected) Color.parseColor("#04111F") else Color.parseColor("#94A3B8"))
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tv.background = if (selected) {
                roundBg(Color.parseColor("#38BDF8"), 14)
            } else {
                roundBg(Color.parseColor("#101829"), 14, Color.parseColor("#1F2B42"), 1)
            }
        }
    }

    private fun showAddDialog(prefill: String = "") {
        val dialog = BottomSheetDialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
            background = roundBg(Color.parseColor("#0C1220"), 20, Color.parseColor("#1F2B42"), 1)
        }
        box.addView(TextView(this).apply {
            text = "添加磁力链接 / 种子"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        box.addView(TextView(this).apply {
            text = "支持单条或批量粘贴 magnet:? / 40位 InfoHash / Base32 Hash"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })

        val input = EditText(this).apply {
            hint = "magnet:?xt=urn:btih:..."
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundBg(Color.parseColor("#101829"), 12, Color.parseColor("#24324C"), 1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            if (prefill.isNotBlank()) setText(prefill)
        }
        box.addView(input)

        val helperRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        helperRow.addView(makeActionChip("粘贴剪贴板", false) {
            val clip = getClipboardText()
            if (clip.isNotBlank()) input.setText(clip)
            else Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
        })
        helperRow.addView(spacer(8))
        helperRow.addView(makeActionChip("导入 .torrent", false) {
            dialog.dismiss()
            launchTorrentPicker()
        })
        box.addView(helperRow)

        val confirmBtn = TextView(this).apply {
            text = "立即极速下载"
            textSize = 15f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#04111F"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundBg(Color.parseColor("#38BDF8"), 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
            setOnClickListener {
                try {
                    val magnets = MagnetUtils.extractMagnets(input.text.toString())
                    if (magnets.isEmpty()) {
                        Toast.makeText(this@MainActivity, "未识别到有效的磁力链接或 InfoHash", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    var added = 0
                    for (m in magnets) {
                        if (engine.addMagnet(m)) added++
                    }
                    if (added > 0) DownloadService.ensureRunning(this@MainActivity)
                    dialog.dismiss()
                } catch (t: Throwable) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("添加失败")
                        .setMessage("${t.javaClass.simpleName}: ${t.message.orEmpty()}")
                        .setPositiveButton("确定", null)
                        .show()
                }
            }
        }
        box.addView(confirmBtn)

        dialog.setContentView(box)
        dialog.show()
    }

    private fun showFileSelector(snap: TaskSnapshot) {
        val files = engine.getFiles(snap.infoHash)
        if (files.isEmpty()) {
            Toast.makeText(this, "正在解析文件列表，请稍候…", Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(20))
            background = roundBg(Color.parseColor("#0C1220"), 20, Color.parseColor("#1F2B42"), 1)
        }
        root.addView(TextView(this).apply {
            text = "文件列表（${files.size}）"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        })

        val selected = files.filter { it.selected }.map { it.index }.toMutableSet()
        val checkBoxes = HashMap<Int, CheckBox>()

        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        quickRow.addView(makeActionChip("仅选视频", false) {
            selected.clear()
            files.filter { it.isVideo }.forEach { selected.add(it.index) }
            checkBoxes.forEach { (i, cb) -> cb.isChecked = i in selected }
        })
        quickRow.addView(spacer(8))
        quickRow.addView(makeActionChip("全选", false) {
            selected.clear()
            files.forEach { selected.add(it.index) }
            checkBoxes.forEach { (_, cb) -> cb.isChecked = true }
        })
        quickRow.addView(spacer(8))
        quickRow.addView(makeActionChip("全不选", false) {
            selected.clear()
            checkBoxes.forEach { (_, cb) -> cb.isChecked = false }
        })
        root.addView(quickRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(340)
            ).apply { topMargin = dp(10) }
        }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (f in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = roundBg(Color.parseColor("#101829"), 10, Color.parseColor("#1A263D"), 1)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val cb = CheckBox(this).apply {
                isChecked = f.index in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(f.index) else selected.remove(f.index)
                }
            }
            checkBoxes[f.index] = cb
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(this).apply {
                text = (if (f.isVideo) "🎬 " else "📄 ") + f.name
                textSize = 12f
                setTextColor(Color.parseColor("#E2E8F0"))
                maxLines = 2
            })
            infoCol.addView(TextView(this).apply {
                text = "${FormatUtils.bytes(f.sizeBytes)} · 已完成 ${(f.progress * 100f).toInt()}%"
                textSize = 11f
                setTextColor(Color.parseColor("#64748B"))
            })
            infoCol.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = (f.progress * 1000f).toInt().coerceIn(0, 1000)
                progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#1A263D"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(3)
                ).apply { topMargin = dp(4) }
            })
            row.addView(cb)
            row.addView(infoCol)
            if (f.isVideo) {
                row.addView(makeActionChip("▶ 播放", true) {
                    dialog.dismiss()
                    PlayerActivity.launch(this, snap.infoHash, f.index, f.name)
                })
            }
            listBox.addView(row)
        }
        scroll.addView(listBox)
        root.addView(scroll)

        root.addView(makeActionChip("保存选择", true) {
            engine.setFileSelections(snap.infoHash, selected)
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })

        dialog.setContentView(root)
        dialog.show()
    }

    private fun showTaskMenu(snap: TaskSnapshot) {
        val options = arrayOf(
            if (snap.isSequential) "关闭顺序下载（恢复高速分片）" else "开启顺序下载（适合边下边播）",
            "追加优选 Tracker 并重连加速",
            "任务详情与诊断",
            "复制原始磁力 / Hash",
            "复制完整加速磁力（含优选 Tracker）",
            "删除任务"
        )
        AlertDialog.Builder(this)
            .setTitle(snap.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> engine.toggleSequential(snap.infoHash)
                    1 -> engine.boostTrackers(snap.infoHash)
                    2 -> {
                        val report = engine.getTaskDiagnostics(snap.infoHash)
                        AlertDialog.Builder(this)
                            .setTitle("任务诊断")
                            .setMessage(report)
                            .setPositiveButton("复制诊断") { _, _ ->
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("diag", report))
                                Toast.makeText(this, "已复制诊断信息", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("关闭", null)
                            .show()
                    }
                    3 -> {
                        val uri = snap.magnetUri.ifBlank { "magnet:?xt=urn:btih:${snap.infoHash}" }
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("magnet", uri))
                        Toast.makeText(this, "已复制磁力链接", Toast.LENGTH_SHORT).show()
                    }
                    4 -> {
                        val base = snap.magnetUri.ifBlank { "magnet:?xt=urn:btih:${snap.infoHash}" }
                        val boosted = MagnetUtils.appendTrackers(base, TrackerBooster.getTrackers(this).take(25))
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("magnet", boosted))
                        Toast.makeText(this, "已复制带加速 Tracker 的磁力链接", Toast.LENGTH_SHORT).show()
                    }
                    5 -> confirmDelete(snap)
                }
            }
            .show()
    }

    private fun confirmCleanCompleted() {
        val count = allSnapshots.count { it.isFinished }
        if (count == 0) {
            Toast.makeText(this, "暂无已完成任务可清理", Toast.LENGTH_SHORT).show()
            return
        }
        val cb = CheckBox(this).apply {
            text = "同时删除已下载的本地文件"
            setTextColor(Color.parseColor("#E2E8F0"))
            isChecked = false
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("清理 $count 个已完成任务？")
            .setView(cb)
            .setNegativeButton("取消", null)
            .setPositiveButton("清理") { _, _ ->
                val removed = engine.removeCompletedTasks(cb.isChecked)
                Toast.makeText(this, "已清理 $removed 个任务", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showNetworkDiagnosticsSheet() {
        val dialog = BottomSheetDialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
            background = roundBg(Color.parseColor("#0C1220"), 20, Color.parseColor("#1F2B42"), 1)
        }
        box.addView(TextView(this).apply {
            text = "网络与节点体检"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        val summaryTv = TextView(this).apply {
            text = "当前 DHT 节点：${engine.dhtNodes}  ·  正在探测 Tracker 与缓存站…"
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        box.addView(summaryTv)
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val loadingBar = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(12)
                bottomMargin = dp(12)
            }
        }
        listBox.addView(loadingBar)
        box.addView(listBox)

        val closeBtn = makeActionChip("关闭", true) { dialog.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        box.addView(closeBtn)
        dialog.setContentView(box)
        dialog.show()

        ioExec.execute {
            val probes = TorrentCacheResolver.runNetworkDiagnostics(this)
            runOnUiThread {
                listBox.removeAllViews()
                val okCount = probes.count { it.ok }
                summaryTv.text = "当前 DHT 节点：${engine.dhtNodes}  ·  连通 $okCount / ${probes.size} 项"
                for (p in probes) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = roundBg(Color.parseColor("#101829"), 10, Color.parseColor("#1A263D"), 1)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    }
                    val dot = TextView(this).apply {
                        text = if (p.ok) "●" else "●"
                        textSize = 12f
                        setTextColor(if (p.ok) Color.parseColor("#34D399") else Color.parseColor("#FB7185"))
                        setPadding(0, 0, dp(8), 0)
                    }
                    val col = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    col.addView(TextView(this).apply {
                        text = p.name
                        textSize = 13f
                        setTextColor(Color.parseColor("#E2E8F0"))
                    })
                    col.addView(TextView(this).apply {
                        text = p.detail
                        textSize = 11f
                        setTextColor(Color.parseColor("#94A3B8"))
                    })
                    val lat = TextView(this).apply {
                        text = if (p.latencyMs > 0L) "${p.latencyMs}ms" else ""
                        textSize = 11f
                        setTextColor(Color.parseColor("#64748B"))
                    }
                    row.addView(dot)
                    row.addView(col)
                    row.addView(lat)
                    listBox.addView(row)
                }
                val tip = if (engine.dhtNodes <= 0L) {
                    "提示：DHT 为 0 可能是网络/代理拦截了 UDP，请尝试开关梯子或切换到支持 UDP 的节点。"
                } else {
                    "提示：DHT 正常，若某任务长期 0 节点，通常是该资源本身已无人做种。"
                }
                listBox.addView(TextView(this).apply {
                    text = tip
                    textSize = 11f
                    setTextColor(Color.parseColor("#FBBF24"))
                    setPadding(dp(4), dp(6), dp(4), 0)
                })
            }
        }
    }

    private fun confirmDelete(snap: TaskSnapshot) {
        val cb = CheckBox(this).apply {
            text = "同时删除已下载的本地文件"
            setTextColor(Color.parseColor("#E2E8F0"))
            isChecked = false
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("删除任务？")
            .setMessage(snap.name)
            .setView(cb)
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                engine.removeTask(snap.infoHash, cb.isChecked)
                Toast.makeText(this, "已删除任务", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showSettingsSheet() {
        val cur = repo.loadSettings()
        val dialog = BottomSheetDialog(this)
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(26))
            background = roundBg(Color.parseColor("#0C1220"), 20, Color.parseColor("#1F2B42"), 1)
        }
        box.addView(TextView(this).apply {
            text = "引擎与体验设置"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        })

        // Storage meter
        try {
            val st = StatFs(engine.defaultSaveDir.absolutePath)
            val free = st.availableBytes
            val total = st.totalBytes.coerceAtLeast(1L)
            val usedPct = (((total - free) * 100L) / total).toInt().coerceIn(0, 100)
            box.addView(TextView(this).apply {
                text = "存储空间 · 可用 ${FormatUtils.bytes(free)} / 共 ${FormatUtils.bytes(total)}"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            })
            box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = usedPct
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(6)
                ).apply { topMargin = dp(6) }
            })
        } catch (_: Exception) {
        }

        val maxConcInput = labeledNumberField(box, "同时下载任务数 (1-8)", cur.maxConcurrent.toString())
        val connInput = labeledNumberField(box, "最大节点连接数 (40-500)", cur.connectionsLimit.toString())
        val dlLimitInput = labeledNumberField(box, "下载限速 KB/s（0 为不限速）", cur.downloadLimitKbps.toString())
        val ulLimitInput = labeledNumberField(box, "上传限速 KB/s（0 为不限速）", cur.uploadLimitKbps.toString())

        val swBoost = labeledSwitch(box, "自动注入优选 Tracker 加速", cur.autoBoostTrackers)
        val swClip = labeledSwitch(box, "自动检测剪贴板磁力链接", cur.autoDetectClipboard)
        val swWifi = labeledSwitch(box, "仅在 Wi-Fi 下下载", cur.wifiOnly)
        val swSeq = labeledSwitch(box, "新任务默认顺序下载（方便边下边播）", cur.sequentialByDefault)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        btnRow.addView(makeActionChip("网络体检", false) {
            dialog.dismiss()
            showNetworkDiagnosticsSheet()
        })
        btnRow.addView(spacer(8))
        btnRow.addView(makeActionChip("刷新 Tracker", false) {
            Toast.makeText(this, "正在拉取最新高速 Tracker…", Toast.LENGTH_SHORT).show()
            ioExec.execute {
                try {
                    val count = TrackerBooster.refreshOnline(this)
                    runOnUiThread {
                        Toast.makeText(this, "已更新 $count 个高速 Tracker！", Toast.LENGTH_SHORT).show()
                        engine.boostTrackers(null)
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this, "更新失败：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
        box.addView(btnRow)
        box.addView(makeActionChip("检查更新 v${BuildConfig.VERSION_NAME}", false) {
            checkForUpdatesInteractive()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        box.addView(makeActionChip("查看引擎运行日志", false) {
            val logText = engine.readEngineTrace()
            AlertDialog.Builder(this)
                .setTitle("引擎运行日志")
                .setMessage(logText)
                .setPositiveButton("复制") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("trace", logText))
                    Toast.makeText(this, "已复制引擎日志", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("关闭", null)
                .show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })

        val saveBtn = makeActionChip("保存设置", true) {
            val next = AppSettings(
                maxConcurrent = maxConcInput.text.toString().toIntOrNull()?.coerceIn(1, 8) ?: cur.maxConcurrent,
                connectionsLimit = connInput.text.toString().toIntOrNull()?.coerceIn(40, 500) ?: cur.connectionsLimit,
                downloadLimitKbps = dlLimitInput.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 0,
                uploadLimitKbps = ulLimitInput.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 0,
                autoBoostTrackers = swBoost.isChecked,
                autoDetectClipboard = swClip.isChecked,
                wifiOnly = swWifi.isChecked,
                sequentialByDefault = swSeq.isChecked
            )
            engine.applySettings(next)
            Toast.makeText(this, "设置已生效", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        box.addView(saveBtn)

        scroll.addView(box)
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun checkForUpdatesSilentlyOnLaunch() {
        val prefs = getSharedPreferences("magnetplay_updater", Context.MODE_PRIVATE)
        val ignoredCode = prefs.getInt("ignored_version_code", 0)
        ioExec.execute {
            try {
                val info = MagnetPlayApp.instance.updater.check()
                if (!info.hasUpdate || info.versionCode == ignoredCode) return@execute
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    AlertDialog.Builder(this)
                        .setTitle("发现新版本 v${info.versionName}")
                        .setMessage(info.notes.ifBlank { "包含性能优化与问题修复，是否立即下载更新？" })
                        .setNeutralButton("忽略此版") { _, _ ->
                            prefs.edit().putInt("ignored_version_code", info.versionCode).apply()
                        }
                        .setNegativeButton("稍后", null)
                        .setPositiveButton("立即更新") { _, _ -> startApkDownload(info) }
                        .show()
                }
            } catch (_: Throwable) {
                // Silent when offline or already up-to-date
            }
        }
    }

    private fun checkForUpdatesInteractive() {
        Toast.makeText(this, "正在检查新版本…", Toast.LENGTH_SHORT).show()
        ioExec.execute {
            try {
                val info = MagnetPlayApp.instance.updater.check()
                runOnUiThread {
                    if (!info.hasUpdate) {
                        Toast.makeText(this, "当前已是最新版本 v${BuildConfig.VERSION_NAME}", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    AlertDialog.Builder(this)
                        .setTitle("发现新版本 v${info.versionName}")
                        .setMessage(info.notes.ifBlank { "包含性能优化与体验改进，是否立即更新？" })
                        .setNegativeButton("稍后", null)
                        .setPositiveButton("立即更新") { _, _ -> startApkDownload(info) }
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "检查更新失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun startApkDownload(info: UpdateInfo) {
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("正在下载 v${info.versionName}…")
            .setView(bar)
            .setCancelable(false)
            .show()

        ioExec.execute {
            val res = MagnetPlayApp.instance.updater.downloadAndInstall(info) { pct, _, _ ->
                runOnUiThread { if (pct >= 0) bar.progress = pct }
            }
            runOnUiThread {
                dlg.dismiss()
                res.onFailure {
                    Toast.makeText(this, "更新失败：${it.message}", Toast.LENGTH_LONG).show()
                }
                res.onSuccess { launched ->
                    if (!launched) {
                        Toast.makeText(this, "请授予「安装未知应用」权限后重试更新", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                if (uri.scheme.equals("magnet", ignoreCase = true)) {
                    if (engine.addMagnet(uri.toString())) DownloadService.ensureRunning(this)
                } else {
                    importTorrentUri(uri)
                }
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                val magnets = MagnetUtils.extractMagnets(text)
                if (magnets.isNotEmpty()) {
                    var added = 0
                    magnets.forEach { if (engine.addMagnet(it)) added++ }
                    if (added > 0) DownloadService.ensureRunning(this)
                }
            }
        }
    }

    private fun launchTorrentPicker() {
        try {
            torrentPicker.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*"))
        } catch (_: Exception) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importTorrentUri(uri: Uri) {
        ioExec.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes != null && bytes.isNotEmpty()) {
                    runOnUiThread {
                        if (engine.addTorrentBytes(bytes)) DownloadService.ensureRunning(this)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "读取种子失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun checkClipboardForMagnet() {
        if (!repo.loadSettings().autoDetectClipboard) {
            clipBanner.visibility = View.GONE
            return
        }
        val text = getClipboardText()
        val found = MagnetUtils.extractMagnets(text).firstOrNull()
        if (found != null && found != dismissedClipboardMagnet) {
            lastClipboardMagnet = found
            clipTextTv.text = found
            clipBanner.visibility = View.VISIBLE
        } else {
            clipBanner.visibility = View.GONE
        }
    }

    private fun getClipboardText(): String {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return ""
            if (clip.itemCount <= 0) "" else clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun showLastCrashIfPresent() {
        try {
            val parts = ArrayList<String>()
            val f = MagnetPlayApp.crashLogFile(this)
            if (f.isFile && f.length() > 0L) {
                parts.add(f.readText(Charsets.UTF_8))
            }
            if (engine.safeModeTriggered) {
                parts.add("【安全模式已启用】检测到上次解析任务时进程异常退出，已自动暂停所有任务防止循环闪退。")
            }
            // Capture native C++ crashes (SIGSEGV/SIGABRT) via Android 11+ HistoricalProcessExitReasons
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                val exits = am?.getHistoricalProcessExitReasons(packageName, 0, 3).orEmpty()
                val bad = exits.firstOrNull {
                    it.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        it.reason == android.app.ApplicationExitInfo.REASON_CRASH ||
                        it.reason == android.app.ApplicationExitInfo.REASON_ANR
                }
                if (bad != null) {
                    val reasonName = when (bad.reason) {
                        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH (信号 ${bad.status})"
                        android.app.ApplicationExitInfo.REASON_CRASH -> "JAVA_CRASH (${bad.status})"
                        android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
                        else -> "REASON_${bad.reason}"
                    }
                    val prefs = getSharedPreferences("magnetplay_updater", Context.MODE_PRIVATE)
                    val lastShownTs = prefs.getLong("last_exit_ts", 0L)
                    if (bad.timestamp > lastShownTs) {
                        prefs.edit().putLong("last_exit_ts", bad.timestamp).apply()
                        val trace = try {
                            bad.traceInputStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(2000) }.orEmpty()
                        } catch (_: Throwable) {
                            ""
                        }
                        parts.add(
                            "OS Exit: $reasonName\n" +
                                "Desc: ${bad.description.orEmpty()}\n" +
                                "Device: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
                                if (trace.isNotBlank()) "Trace:\n$trace" else ""
                        )
                    }
                }
            }
            if (parts.isEmpty()) return
            val traceFile = java.io.File(filesDir, "engine_trace.log")
            if (traceFile.isFile && traceFile.length() > 0L) {
                parts.add("【最后执行的引擎步骤】\n" + traceFile.readText(Charsets.UTF_8).takeLast(900))
            }
            val report = parts.joinToString("\n\n---\n\n")
            AlertDialog.Builder(this)
                .setTitle("检测到上次异常退出")
                .setMessage(report.take(1500))
                .setNegativeButton("清除") { _, _ -> f.delete() }
                .setPositiveButton("复制日志") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("crash", report))
                    Toast.makeText(this, "已复制诊断日志，发给我即可精准修复", Toast.LENGTH_SHORT).show()
                    f.delete()
                }
                .show()
        } catch (_: Throwable) {
        }
    }

    private fun labeledNumberField(parent: LinearLayout, label: String, initial: String): EditText {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        return EditText(this).apply {
            setText(initial)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.parseColor("#F8FAFC"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundBg(Color.parseColor("#101829"), 10, Color.parseColor("#24324C"), 1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            parent.addView(this)
        }
    }

    private fun labeledSwitch(parent: LinearLayout, label: String, checked: Boolean): MaterialSwitch {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val sw = MaterialSwitch(this).apply { isChecked = checked }
        row.addView(sw)
        parent.addView(row)
        return sw
    }

    private fun headerIconButton(symbol: String, onClick: (View) -> Unit): TextView = TextView(this).apply {
        text = symbol
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#E2E8F0"))
        background = roundBg(Color.parseColor("#101829"), 12, Color.parseColor("#1F2B42"), 1)
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        setOnClickListener { onClick(it) }
    }

    private fun makeMiniChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 11f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#94A3B8"))
        setPadding(dp(10), dp(4), dp(10), dp(4))
        background = roundBg(Color.parseColor("#0C1220"), 10, Color.parseColor("#1F2B42"), 1)
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    private fun makeActionChip(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        gravity = Gravity.CENTER
        setTypeface(typeface, if (primary) Typeface.BOLD else Typeface.NORMAL)
        setTextColor(if (primary) Color.parseColor("#04111F") else Color.parseColor("#CBD5E1"))
        setPadding(dp(14), dp(9), dp(14), dp(9))
        background = if (primary) {
            roundBg(Color.parseColor("#38BDF8"), 12)
        } else {
            roundBg(Color.parseColor("#162136"), 12, Color.parseColor("#24324C"), 1)
        }
        setOnClickListener { onClick() }
    }

    private fun spacer(widthDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    private fun roundBg(fill: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0) setStroke(dp(strokeDp), stroke)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
