package com.magnetplay.app

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * Full-screen hardware-accelerated ExoPlayer for instant magnet streaming with:
 * - Head/tail moov priority pre-buffering + live speed overlay
 * - Swipe gestures (brightness, volume, horizontal seek preview)
 * - Double-tap ±10s / play-pause, long-press 2× speed boost
 * - Playback speed selector (0.5×–3.0×), aspect toggle, screen lock, orientation switch
 * - Auto-resume playback position & one-tap external player launch
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var topBar: LinearLayout
    private lateinit var titleTv: TextView
    private lateinit var statsTv: TextView
    private lateinit var lockBtn: TextView
    private lateinit var speedBtn: TextView
    private lateinit var aspectBtn: TextView
    private lateinit var rotateBtn: TextView
    private lateinit var nextEpBtn: TextView
    private lateinit var episodesBtn: TextView
    private lateinit var pipBtn: TextView
    private lateinit var gestureHud: TextView
    private lateinit var bufferOverlay: LinearLayout
    private lateinit var bufferText: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var infoHash: String = ""
    private var fileIndex: Int = 0
    private var streamUrl: String = ""
    private var videoTitle: String = ""
    private var playlistVideos: List<FileEntry> = emptyList()
    private var nextEpisodeEntry: FileEntry? = null
    private var isLocked: Boolean = false
    private var isLandscape: Boolean = true
    private var aspectModeIdx: Int = 0
    private var currentSpeedIdx: Int = 2 // 1.0x
    private var longPressSpeedActive: Boolean = false
    private var resumeRestored: Boolean = false

    private val speedOptions = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)
    private val aspectModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL
    )
    private val aspectLabels = arrayOf("适应", "裁切", "拉伸")

    private lateinit var audioManager: AudioManager
    private var maxVolume: Int = 15

    // Gesture tracking
    private var gestureMode: Int = 0 // 0=none, 1=bright, 2=vol, 3=seek
    private var downX = 0f
    private var downY = 0f
    private var startVol = 0
    private var startBright = 0.5f
    private var startSeekPos = 0L
    private var pendingSeekTarget = -1L

    private val statsTicker = object : Runnable {
        override fun run() {
            val (frac, rate) = MagnetPlayApp.instance.engine.getFileProgressFraction(infoHash, fileIndex)
            val pct = (frac * 100f)
            val msg = "↓ ${FormatUtils.speed(rate)}  ·  已缓冲 ${"%.1f".format(pct)}%"
            statsTv.text = msg
            if (bufferOverlay.visibility == View.VISIBLE) {
                bufferText.text = "正在极速预缓冲…\n$msg"
            }
            player?.let { p ->
                if (p.currentPosition > 3000L) {
                    MagnetPlayApp.instance.repo.savePlaybackPosition(infoHash, fileIndex, p.currentPosition)
                }
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private val hideHudRunnable = Runnable {
        gestureHud.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        enterImmersive()

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        infoHash = intent.getStringExtra(EXTRA_INFO_HASH).orEmpty().lowercase()
        fileIndex = intent.getIntExtra(EXTRA_FILE_INDEX, 0)
        videoTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "在线播放" }

        if (infoHash.length != 40) {
            Toast.makeText(this, "无效的视频任务", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // Prepare sequential + head/tail moov priority once before launching ExoPlayer
        MagnetPlayApp.instance.engine.prepareStream(infoHash, fileIndex)
        streamUrl = MagnetPlayApp.instance.streamServer.streamUrlFor(infoHash, fileIndex)
        playlistVideos = MagnetPlayApp.instance.engine.getSortedVideos(infoHash)
        val curPos = playlistVideos.indexOfFirst { it.index == fileIndex }
        nextEpisodeEntry = if (curPos >= 0 && curPos + 1 < playlistVideos.size) playlistVideos[curPos + 1] else null

        val savedSpeed = MagnetPlayApp.instance.repo.loadPlaybackSpeed()
        currentSpeedIdx = speedOptions.indices.minByOrNull { abs(speedOptions[it] - savedSpeed) } ?: 2
        aspectModeIdx = MagnetPlayApp.instance.repo.loadAspectMode()

        setContentView(buildUi())
        speedBtn.text = "${speedOptions[currentSpeedIdx]}×"
        aspectBtn.text = aspectLabels[aspectModeIdx]
        playerView.resizeMode = aspectModes[aspectModeIdx]
        nextEpBtn.visibility = if (nextEpisodeEntry != null) View.VISIBLE else View.GONE
        episodesBtn.visibility = if (playlistVideos.size > 1) View.VISIBLE else View.GONE
        pipBtn.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) View.VISIBLE else View.GONE
        initPlayer()
        handler.post(statsTicker)
    }

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctrl.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        playerView = PlayerView(this).apply {
            useController = true
            controllerAutoShow = true
            controllerShowTimeoutMs = 3500
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { vis ->
                topBar.visibility = if (isLocked) View.GONE else vis
            })
        }

        val gestureLayer = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setupGestures(gestureLayer)

        // Top overlay bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(12), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#CC05080F"), Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val backBtn = iconChip("←") { finish() }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        titleTv = TextView(this).apply {
            text = videoTitle
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statsTv = TextView(this).apply {
            text = "正在连接节点…"
            textSize = 11f
            setTextColor(Color.parseColor("#38BDF8"))
        }
        titleCol.addView(titleTv)
        titleCol.addView(statsTv)

        episodesBtn = textChip("选集") { showEpisodesSheet() }
        nextEpBtn = textChip("下一集 ⏭") { playNextEpisode() }
        pipBtn = textChip("小窗") { enterPipMode() }
        speedBtn = textChip("1.0×") { cycleSpeed() }
        aspectBtn = textChip("适应") { cycleAspect() }
        rotateBtn = iconChip("↻") { toggleOrientation() }
        val extBtn = textChip("外部") { openExternalPlayer() }
        lockBtn = iconChip("🔓") { toggleLock() }

        topBar.addView(backBtn)
        topBar.addView(titleCol)
        topBar.addView(episodesBtn)
        topBar.addView(spacer(6))
        topBar.addView(nextEpBtn)
        topBar.addView(spacer(6))
        topBar.addView(pipBtn)
        topBar.addView(spacer(6))
        topBar.addView(speedBtn)
        topBar.addView(spacer(6))
        topBar.addView(aspectBtn)
        topBar.addView(spacer(6))
        topBar.addView(extBtn)
        topBar.addView(spacer(6))
        topBar.addView(rotateBtn)
        topBar.addView(spacer(6))
        topBar.addView(lockBtn)

        // Floating unlock pill when locked
        val unlockFab = textChip("🔒 点击解锁") { toggleLock() }.apply {
            tag = "unlock_fab"
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL or Gravity.START
            ).apply { marginStart = dp(18) }
        }

        // Gesture HUD
        gestureHud = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = roundBg(Color.parseColor("#CC0C1220"), 14, Color.parseColor("#4438BDF8"), 1)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        // Pre-buffer overlay
        bufferOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(18), dp(24), dp(18))
            background = roundBg(Color.parseColor("#D90C1220"), 16, Color.parseColor("#3338BDF8"), 1)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        bufferOverlay.addView(ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#38BDF8"))
        })
        bufferText = TextView(this).apply {
            text = "正在极速预缓冲首帧与索引…"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        bufferOverlay.addView(bufferText)
        bufferOverlay.addView(textChip("⚡ 加速重连") {
            MagnetPlayApp.instance.engine.boostTrackers(infoHash)
            Toast.makeText(this, "已注入优选 Tracker 并触发重连", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })

        root.addView(playerView)
        root.addView(gestureLayer)
        root.addView(topBar)
        root.addView(unlockFab)
        root.addView(bufferOverlay)
        root.addView(gestureHud)

        return root
    }

    private fun initPlayer() {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(30_000)
            .setReadTimeoutMs(45_000)
            .setAllowCrossProtocolRedirects(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(10_000, 60_000, 1_500, 3_000)
            .build()

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> bufferOverlay.visibility = View.VISIBLE
                    Player.STATE_READY -> {
                        bufferOverlay.visibility = View.GONE
                        if (!resumeRestored) {
                            resumeRestored = true
                            val savedPos = MagnetPlayApp.instance.repo.loadPlaybackPosition(infoHash, fileIndex)
                            if (savedPos > 5000L && exo.duration > savedPos + 5000L) {
                                exo.seekTo(savedPos)
                                showHud("已续播至 ${FormatUtils.duration(savedPos)}", 1800)
                            }
                        }
                    }
                    Player.STATE_ENDED -> {
                        bufferOverlay.visibility = View.GONE
                        MagnetPlayApp.instance.repo.savePlaybackPosition(infoHash, fileIndex, 0L)
                        if (nextEpisodeEntry != null) {
                            showHud("即将播放下一集：${nextEpisodeEntry!!.name.take(18)}", 2200)
                            handler.postDelayed({ playNextEpisode() }, 2000L)
                        }
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                bufferOverlay.visibility = View.GONE
                Toast.makeText(
                    this@PlayerActivity,
                    "内置解码失败（${error.errorCodeName}），可点右上角「外部」用 VLC / MX 播放",
                    Toast.LENGTH_LONG
                ).show()
            }
        })

        player = exo
        playerView.player = exo
        exo.playbackParameters = PlaybackParameters(speedOptions[currentSpeedIdx])
        exo.setMediaItem(MediaItem.fromUri(streamUrl))
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun setupGestures(target: View) {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isLocked) {
                    val fab = (window.decorView.findViewWithTag<View>("unlock_fab"))
                    fab?.visibility = if (fab.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    return true
                }
                if (playerView.isControllerFullyVisible) playerView.hideController()
                else playerView.showController()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isLocked) return true
                val p = player ?: return true
                val w = target.width.coerceAtLeast(1)
                when {
                    e.x < w * 0.33f -> {
                        val next = (p.currentPosition - 10_000L).coerceAtLeast(0L)
                        p.seekTo(next)
                        showHud("↺ 快退 10s", 900)
                    }
                    e.x > w * 0.67f -> {
                        val next = (p.currentPosition + 10_000L).coerceAtMost(p.duration.coerceAtLeast(0L))
                        p.seekTo(next)
                        showHud("快进 10s ↻", 900)
                    }
                    else -> {
                        if (p.isPlaying) {
                            p.pause()
                            showHud("已暂停", 900)
                        } else {
                            p.play()
                            showHud("继续播放", 900)
                        }
                    }
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (isLocked) return
                val p = player ?: return
                longPressSpeedActive = true
                p.playbackParameters = PlaybackParameters(2.0f)
                showHud("» 2.0× 极速播放中", 0)
            }
        })

        target.setOnTouchListener { v, ev ->
            detector.onTouchEvent(ev)
            if (isLocked) return@setOnTouchListener true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    gestureMode = 0
                    pendingSeekTarget = -1L
                    startVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    startBright = window.attributes.screenBrightness.let { if (it < 0f) 0.5f else it }
                    startSeekPos = player?.currentPosition ?: 0L
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    val slop = dp(18).toFloat()
                    if (gestureMode == 0 && (abs(dx) > slop || abs(dy) > slop)) {
                        gestureMode = if (abs(dx) > abs(dy)) 3 else if (downX < v.width / 2f) 1 else 2
                    }
                    when (gestureMode) {
                        1 -> {
                            val delta = (-dy / v.height.coerceAtLeast(1)) * 1.4f
                            val next = (startBright + delta).coerceIn(0.02f, 1f)
                            window.attributes = window.attributes.apply { screenBrightness = next }
                            showHud("亮度 ${(next * 100).toInt()}%", 0)
                        }
                        2 -> {
                            val delta = ((-dy / v.height.coerceAtLeast(1)) * maxVolume * 1.2f).toInt()
                            val next = (startVol + delta).coerceIn(0, maxVolume)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                            showHud("音量 ${(next * 100 / maxVolume)}%", 0)
                        }
                        3 -> {
                            val p = player ?: return@setOnTouchListener true
                            val dur = p.duration.coerceAtLeast(0L)
                            if (dur > 0L) {
                                val deltaMs = ((dx / v.width.coerceAtLeast(1)) * 120_000L).toLong()
                                val targetPos = (startSeekPos + deltaMs).coerceIn(0L, dur)
                                pendingSeekTarget = targetPos
                                val sign = if (deltaMs >= 0) "+" else ""
                                showHud("${FormatUtils.duration(targetPos)} / ${FormatUtils.duration(dur)} ($sign${deltaMs / 1000}s)", 0)
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (longPressSpeedActive) {
                        longPressSpeedActive = false
                        player?.playbackParameters = PlaybackParameters(speedOptions[currentSpeedIdx])
                        gestureHud.visibility = View.GONE
                    }
                    if (gestureMode == 3 && pendingSeekTarget >= 0L) {
                        player?.seekTo(pendingSeekTarget)
                    }
                    if (gestureMode != 0) {
                        handler.postDelayed(hideHudRunnable, 700L)
                    }
                    gestureMode = 0
                    pendingSeekTarget = -1L
                }
            }
            true
        }
    }

    private fun cycleSpeed() {
        currentSpeedIdx = (currentSpeedIdx + 1) % speedOptions.size
        val sp = speedOptions[currentSpeedIdx]
        player?.playbackParameters = PlaybackParameters(sp)
        MagnetPlayApp.instance.repo.savePlaybackSpeed(sp)
        speedBtn.text = "${sp}×"
        showHud("倍速 ${sp}×", 900)
    }

    private fun playNextEpisode() {
        val next = nextEpisodeEntry ?: return
        MagnetPlayApp.instance.repo.savePlaybackPosition(infoHash, fileIndex, 0L)
        launch(this, infoHash, next.index, next.name)
        finish()
    }

    private fun cycleAspect() {
        aspectModeIdx = (aspectModeIdx + 1) % aspectModes.size
        playerView.resizeMode = aspectModes[aspectModeIdx]
        MagnetPlayApp.instance.repo.saveAspectMode(aspectModeIdx)
        aspectBtn.text = aspectLabels[aspectModeIdx]
        showHud("画面：${aspectLabels[aspectModeIdx]}", 900)
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Throwable) {
                Toast.makeText(this, "当前系统不支持画中画小窗", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            topBar.visibility = View.GONE
            playerView.useController = false
            gestureHud.visibility = View.GONE
        } else {
            playerView.useController = !isLocked
            topBar.visibility = if (isLocked) View.GONE else View.VISIBLE
        }
    }

    private fun showEpisodesSheet() {
        val latest = MagnetPlayApp.instance.engine.getSortedVideos(infoHash).ifEmpty { playlistVideos }
        if (latest.isEmpty()) return
        val labels = latest.mapIndexed { idx, f ->
            val curMark = if (f.index == fileIndex) "▶ " else ""
            val pct = (f.progress * 100f).toInt()
            "$curMark${idx + 1}. ${f.name}  (${FormatUtils.bytes(f.sizeBytes)} · $pct%)"
        }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("选集播放（${latest.size}）")
            .setItems(labels) { _, which ->
                val target = latest[which]
                if (target.index != fileIndex) {
                    MagnetPlayApp.instance.repo.savePlaybackPosition(infoHash, fileIndex, player?.currentPosition ?: 0L)
                    launch(this, infoHash, target.index, target.name)
                    finish()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun toggleOrientation() {
        isLandscape = !isLandscape
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun toggleLock() {
        isLocked = !isLocked
        val fab = window.decorView.findViewWithTag<View>("unlock_fab")
        if (isLocked) {
            topBar.visibility = View.GONE
            playerView.useController = false
            fab?.visibility = View.VISIBLE
            showHud("已锁屏", 900)
        } else {
            playerView.useController = true
            topBar.visibility = View.VISIBLE
            fab?.visibility = View.GONE
            showHud("已解锁", 900)
        }
    }

    private fun openExternalPlayer() {
        try {
            val mime = MagnetUtils.guessMimeType(videoTitle)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(streamUrl), mime)
                putExtra("title", videoTitle)
            }
            startActivity(Intent.createChooser(intent, "选择外部播放器"))
        } catch (_: Exception) {
            Toast.makeText(this, "未找到可用的外部播放器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showHud(text: String, autoHideMs: Long) {
        handler.removeCallbacks(hideHudRunnable)
        gestureHud.text = text
        gestureHud.visibility = View.VISIBLE
        if (autoHideMs > 0L) {
            handler.postDelayed(hideHudRunnable, autoHideMs)
        }
    }

    private fun iconChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = roundBg(Color.parseColor("#550C1220"), 10, Color.parseColor("#33FFFFFF"), 1)
        setOnClickListener { onClick() }
    }

    private fun textChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#E2E8F0"))
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = roundBg(Color.parseColor("#660C1220"), 10, Color.parseColor("#33FFFFFF"), 1)
        setOnClickListener { onClick() }
    }

    private fun spacer(widthDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    private fun roundBg(fill: Int, radiusDp: Int, stroke: Int, strokeDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(strokeDp), stroke)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onPause() {
        super.onPause()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        player?.let {
            if (it.currentPosition > 3000L) {
                MagnetPlayApp.instance.repo.savePlaybackPosition(infoHash, fileIndex, it.currentPosition)
            }
            if (!inPip) it.pause()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_INFO_HASH = "info_hash"
        const val EXTRA_FILE_INDEX = "file_index"
        const val EXTRA_TITLE = "title"

        fun launch(ctx: Context, infoHash: String, fileIndex: Int, title: String) {
            ctx.startActivity(
                Intent(ctx, PlayerActivity::class.java).apply {
                    putExtra(EXTRA_INFO_HASH, infoHash)
                    putExtra(EXTRA_FILE_INDEX, fileIndex)
                    putExtra(EXTRA_TITLE, title)
                }
            )
        }
    }
}
