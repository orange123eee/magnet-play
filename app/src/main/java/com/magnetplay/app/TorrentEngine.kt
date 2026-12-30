package com.magnetplay.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Environment
import android.os.Handler
import android.os.Looper
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.MetadataReceivedAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.alerts.TorrentFinishedAlert
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * High-speed native C++ libtorrent 2.0 session manager with:
 * - Full DHT / PEX / LSD / uTP / TCP peering
 * - Automatic live tracker injection & boost
 * - Fast-resume persistence across app restarts
 * - Piece-deadline sequential scheduler for instant online streaming & seeking
 */
class TorrentEngine(context: Context, val repo: TaskRepository) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineExec = Executors.newSingleThreadExecutor()
    private val cacheExec = Executors.newCachedThreadPool()

    private val session = SessionManager()
    private val handles = ConcurrentHashMap<String, TorrentHandle>()
    private val metas = ConcurrentHashMap<String, SavedTaskMeta>()
    private val errors = ConcurrentHashMap<String, String>()
    private val speedHistories = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val lastReboostAt = ConcurrentHashMap<String, Long>()
    private val lastHttpProbeNote = ConcurrentHashMap<String, String>()
    private val cacheAttempted = ConcurrentHashMap.newKeySet<String>()
    private val listeners = ArrayList<Listener>()

    @Volatile
    private var started = false

    @Volatile
    var startError: String = ""
        private set

    @Volatile
    var safeModeTriggered: Boolean = false
        private set

    @Volatile
    private var lastGlobalTick = 0L

    private val crashLockFile = File(appContext.filesDir, "engine_active.lock")
    private val traceLogFile = File(appContext.filesDir, "engine_trace.log")
    private val traceBuf = ArrayDeque<String>(24)

    /** Synchronously append a breadcrumb line so even SIGSEGV pinpoints the exact native call. */
    private fun trace(step: String) {
        try {
            val line = "${System.currentTimeMillis() % 100000} $step"
            synchronized(traceBuf) {
                traceBuf.addLast(line)
                while (traceBuf.size > 20) traceBuf.removeFirst()
                val text = traceBuf.joinToString("\n")
                java.io.FileOutputStream(traceLogFile, false).use { fos ->
                    fos.write(text.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** Safely look up an owned TorrentHandle from session by infoHash (never keep dangling alert.handle() refs). */
    private fun findOwnedHandle(infoHash: String): TorrentHandle? {
        return try {
            if (!started || !session.isRunning) return null
            val clean = infoHash.lowercase(Locale.ROOT)
            if (clean.length != 40) return null
            val th = session.find(Sha1Hash.parseHex(clean))
            if (th != null && th.isValid) {
                handles[clean] = th
                th
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    init {
        // Pre-load saved task records synchronously so task history is never lost even if engine startup is delayed/fails
        try {
            repo.loadTasks().forEach { meta ->
                metas[meta.infoHash] = meta
            }
            // Detect prior native crash (SIGSEGV/SIGABRT) during active torrent session to break crash loops
            if (crashLockFile.isFile) {
                safeModeTriggered = true
                metas.forEach { (hash, meta) ->
                    metas[hash] = meta.copy(isPaused = true)
                }
                repo.saveTasks(metas.values.toList())
            }
        } catch (_: Throwable) {
        }
    }

    @Volatile
    var totalDownloadRate: Long = 0L
        private set

    @Volatile
    var totalUploadRate: Long = 0L
        private set

    @Volatile
    var dhtNodes: Long = 0L
        private set

    interface Listener {
        fun onSnapshotsUpdated(list: List<TaskSnapshot>, totalDl: Long, totalUl: Long, dht: Long)
        fun onEventToast(message: String)
    }

    val defaultSaveDir: File
        get() {
            val base = try {
                appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            } catch (_: Throwable) {
                null
            } ?: File(appContext.filesDir, "downloads")
            return File(base, "MagnetPlay").apply {
                try {
                    mkdirs()
                } catch (_: Throwable) {
                }
            }
        }

    fun addListener(l: Listener) {
        synchronized(listeners) {
            if (!listeners.contains(l)) listeners.add(l)
        }
        pushSnapshotsAsync()
    }

    private fun pushSnapshotsAsync() {
        if (started && session.isRunning) {
            engineExec.execute {
                try {
                    val snaps = buildSnapshots()
                    val dl = totalDownloadRate
                    val ul = totalUploadRate
                    val dht = dhtNodes
                    mainHandler.post {
                        synchronized(listeners) {
                            listeners.forEach { it.onSnapshotsUpdated(snaps, dl, ul, dht) }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        } else {
            mainHandler.post {
                try {
                    val snaps = buildMetaOnlySnapshots()
                    val dl = totalDownloadRate
                    val ul = totalUploadRate
                    val dht = dhtNodes
                    synchronized(listeners) {
                        listeners.forEach { it.onSnapshotsUpdated(snaps, dl, ul, dht) }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun buildMetaOnlySnapshots(): List<TaskSnapshot> {
        return metas.values.map { meta ->
            val err = errors[meta.infoHash].orEmpty().ifBlank { startError }
            TaskSnapshot(
                infoHash = meta.infoHash,
                name = meta.name,
                magnetUri = meta.magnetUri,
                totalSize = 0L,
                downloadedSize = 0L,
                progress = 0f,
                downloadRate = 0L,
                uploadRate = 0L,
                numSeeds = 0,
                numPeers = 0,
                stateLabel = if (err.isNotBlank()) "引擎异常" else if (meta.isPaused) "已暂停" else "引擎启动中…",
                isPaused = meta.isPaused,
                isFinished = false,
                hasMetadata = false,
                isSequential = meta.isSequential,
                errorMsg = err,
                saveDir = meta.saveDir,
                primaryVideoIndex = -1,
                fileCount = 0,
                speedHistory = emptyList(),
                addedAt = meta.addedAt
            )
        }.sortedByDescending { it.addedAt }
    }

    fun removeListener(l: Listener) {
        synchronized(listeners) {
            listeners.remove(l)
        }
    }

    private fun emitToast(msg: String) {
        mainHandler.post {
            synchronized(listeners) {
                listeners.forEach { it.onEventToast(msg) }
            }
        }
    }

    fun startAsync() {
        if (started) return
        engineExec.execute {
            if (started) return@execute
            try {
                val cfg = repo.loadSettings()
                val sp = SettingsPack().apply {
                    setEnableDht(true)
                    setEnableLsd(true)
                    setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
                    setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
                    setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), false)
                    // Announce to ALL trackers & tiers simultaneously for faster discovery
                    setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
                    setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
                    // Disable static OpenSSL CA cert check (libtorrent4j on Android lacks system CA bundle)
                    setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
                    setInteger(settings_pack.int_types.alert_queue_size.swigValue(), 2000)
                    setInteger(settings_pack.int_types.connection_speed.swigValue(), 30)
                    setInteger(settings_pack.int_types.request_timeout.swigValue(), 12)
                    setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 10)
                    setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 1000)
                    setDhtBootstrapNodes(
                        "router.bittorrent.com:6881," +
                            "router.utorrent.com:6881," +
                            "dht.transmissionbt.com:6881," +
                            "dht.aelitis.com:6881," +
                            "router.bitcomet.com:6881," +
                            "dht.libtorrent.org:25401"
                    )
                    activeDownloads(cfg.maxConcurrent)
                    activeLimit(maxOf(8, cfg.maxConcurrent * 2))
                    connectionsLimit(cfg.connectionsLimit)
                    downloadRateLimit(cfg.downloadLimitKbps * 1024)
                    uploadRateLimit(cfg.uploadLimitKbps * 1024)
                }

                // Use POSIX disk I/O instead of mmap to prevent SIGSEGV/SIGBUS on Android FUSE / Scoped Storage
                val params = SessionParams(sp).apply {
                    setPosixDiskIO()
                }
                trace("session.addListener")
                session.addListener(alertListener)
                trace("session.start(posix)")
                session.start(params)
                trace("session.started")
                started = true
                startError = ""
                if (safeModeTriggered) {
                    emitToast("检测到上次异常退出，已暂停所有任务防止循环闪退")
                } else if (metas.values.any { !it.isPaused }) {
                    markEngineActive()
                }
                trace("restoreSavedTasks")
                restoreSavedTasks()
                trace("scheduleTick")
                scheduleTick()
                // Clear crash lock after 8s of healthy operation
                mainHandler.postDelayed({ clearCrashLock() }, 8000L)
            } catch (t: Throwable) {
                started = false
                startError = "${t.javaClass.simpleName}: ${t.message.orEmpty()}".take(180)
                emitToast("引擎启动失败: $startError")
                pushSnapshotsAsync()
            }
        }
    }

    private fun markEngineActive() {
        try {
            crashLockFile.writeText(System.currentTimeMillis().toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private fun clearCrashLock() {
        try {
            if (crashLockFile.isFile) crashLockFile.delete()
        } catch (_: Throwable) {
        }
    }

    private val alertListener = object : AlertListener {
        override fun types(): IntArray = intArrayOf(
            AlertType.ADD_TORRENT.swig(),
            AlertType.METADATA_RECEIVED.swig(),
            AlertType.TORRENT_FINISHED.swig(),
            AlertType.TORRENT_ERROR.swig(),
            AlertType.SAVE_RESUME_DATA.swig()
        )

        override fun alert(alert: Alert<*>) {
            // Strictly extract plain strings only on alertsLoop; never store alert.handle() or mutate JNI here
            try {
                when (alert) {
                    is AddTorrentAlert -> {
                        val hash = try {
                            alert.handle()?.infoHash()?.toHex()?.lowercase(Locale.ROOT)
                        } catch (_: Throwable) {
                            null
                        } ?: return
                        trace("alert:ADD_TORRENT:${hash.take(8)}")
                        engineExec.execute {
                            try {
                                val th = findOwnedHandle(hash) ?: return@execute
                                val meta = metas[hash]
                                if (meta != null) {
                                    if (meta.isPaused) {
                                        trace("th.pause:${hash.take(8)}")
                                        th.pause()
                                    }
                                    if (meta.isSequential) {
                                        trace("th.setSeq:${hash.take(8)}")
                                        th.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                                    }
                                }
                                if (repo.loadSettings().autoBoostTrackers) {
                                    injectTrackers(th)
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    is MetadataReceivedAlert -> {
                        val hash = try {
                            alert.handle()?.infoHash()?.toHex()?.lowercase(Locale.ROOT)
                        } catch (_: Throwable) {
                            null
                        } ?: return
                        trace("alert:METADATA_RECEIVED:${hash.take(8)}")
                        engineExec.execute {
                            try {
                                val th = findOwnedHandle(hash) ?: return@execute
                                val ti = th.torrentFile() ?: return@execute
                                metas[hash]?.let { cur ->
                                    metas[hash] = cur.copy(name = ti.name().ifBlank { cur.name })
                                }
                                persistMetas()
                                trace("th.saveResumeMeta:${hash.take(8)}")
                                th.saveResumeData()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    is SaveResumeDataAlert -> {
                        val hash = try {
                            alert.handle()?.infoHash()?.toHex()?.lowercase(Locale.ROOT)
                        } catch (_: Throwable) {
                            null
                        } ?: return
                        trace("alert:SAVE_RESUME:${hash.take(8)}")
                        val buf = try {
                            AddTorrentParams.writeResumeDataBuf(alert.params())
                        } catch (_: Throwable) {
                            null
                        } ?: return
                        if (buf.isNotEmpty()) {
                            cacheExec.execute {
                                try {
                                    repo.resumeFileFor(hash).writeBytes(buf)
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                    is TorrentFinishedAlert -> {
                        val hash = try {
                            alert.handle()?.infoHash()?.toHex()?.lowercase(Locale.ROOT)
                        } catch (_: Throwable) {
                            null
                        } ?: return
                        trace("alert:FINISHED:${hash.take(8)}")
                        val name = metas[hash]?.name ?: hash.take(8)
                        emitToast("下载完成：$name")
                    }
                    is TorrentErrorAlert -> {
                        val hash = try {
                            alert.handle()?.infoHash()?.toHex()?.lowercase(Locale.ROOT)
                        } catch (_: Throwable) {
                            null
                        } ?: return
                        errors[hash] = alert.message().orEmpty()
                        trace("alert:ERROR:${hash.take(8)}")
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun restoreSavedTasks() {
        val saved = repo.loadTasks()
        for (meta in saved) {
            metas[meta.infoHash] = meta
            val saveDir = if (meta.saveDir.isNotBlank()) File(meta.saveDir) else defaultSaveDir
            try {
                saveDir.mkdirs()
            } catch (_: Throwable) {
            }
            var flags = torrent_flags_t().or_(TorrentFlags.AUTO_MANAGED)
            if (meta.isPaused) flags = flags.or_(TorrentFlags.PAUSED)
            if (meta.isSequential) flags = flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)

            try {
                if (!session.isRunning) return
                val tf = repo.torrentFileFor(meta.infoHash)
                val rf = repo.resumeFileFor(meta.infoHash)
                when {
                    tf.isFile && tf.length() > 0L -> {
                        val ti = TorrentInfo(tf)
                        session.download(ti, saveDir, if (rf.isFile) rf else null, null, null, flags)
                    }
                    meta.magnetUri.isNotBlank() -> {
                        // Keep initial magnet URI compact (≤15 trackers); AddTorrentAlert injects the full list safely
                        val boosted = if (repo.loadSettings().autoBoostTrackers) {
                            MagnetUtils.appendTrackers(meta.magnetUri, TrackerBooster.getTrackers(appContext).take(15))
                        } else {
                            meta.magnetUri
                        }
                        session.download(boosted, saveDir, flags)
                    }
                }
            } catch (t: Throwable) {
                errors[meta.infoHash] = "${t.javaClass.simpleName}: ${t.message ?: "恢复任务失败"}"
            }
        }
    }

    private fun injectTrackers(th: TorrentHandle): Int {
        val existingUrls = try {
            th.trackers()?.mapNotNull { it.url()?.trim()?.lowercase(Locale.ROOT) }?.toHashSet() ?: HashSet()
        } catch (_: Throwable) {
            HashSet()
        }
        val trackers = TrackerBooster.getTrackers(appContext).take(30)
        var added = 0
        for (tr in trackers) {
            if (tr.lowercase(Locale.ROOT) in existingUrls) continue
            try {
                th.addTracker(AnnounceEntry(tr))
                existingUrls.add(tr.lowercase(Locale.ROOT))
                added++
            } catch (_: Throwable) {
            }
        }
        try {
            trace("th.forceReannounce(+$added)")
            th.forceReannounce(0)
        } catch (_: Throwable) {
        }
        return added
    }

    fun readEngineTrace(): String {
        return try {
            if (traceLogFile.isFile) traceLogFile.readText(Charsets.UTF_8).ifBlank { "暂无引擎日志" }
            else "暂无引擎日志"
        } catch (_: Throwable) {
            "读取日志失败"
        }
    }

    fun applySettings(newSettings: AppSettings) {
        repo.saveSettings(newSettings)
        engineExec.execute {
            if (!started) return@execute
            try {
                val sp = SettingsPack().apply {
                    activeDownloads(newSettings.maxConcurrent)
                    activeLimit(maxOf(8, newSettings.maxConcurrent * 2))
                    connectionsLimit(newSettings.connectionsLimit)
                    downloadRateLimit(newSettings.downloadLimitKbps * 1024)
                    uploadRateLimit(newSettings.uploadLimitKbps * 1024)
                }
                session.applySettings(sp)
                enforceWifiOnlyIfNeeded(newSettings)
            } catch (_: Exception) {
            }
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun enforceWifiOnlyIfNeeded(settings: AppSettings) {
        if (settings.wifiOnly && !isOnWifi()) {
            pauseAllInternal()
        }
    }

    fun addMagnet(rawMagnet: String): Boolean {
        val cfg = repo.loadSettings()
        if (cfg.wifiOnly && !isOnWifi()) {
            emitToast("已开启「仅 Wi-Fi 下载」，当前为移动网络")
            return false
        }
        val hash = MagnetUtils.extractInfoHash(rawMagnet)
        if (hash == null) {
            emitToast("无效的磁力链接或 InfoHash")
            return false
        }
        if (metas.containsKey(hash)) {
            emitToast("该任务已在列表中")
            return false
        }
        val displayName = MagnetUtils.extractDisplayName(rawMagnet) ?: "正在获取元数据 (${hash.take(8)})"

        // Keep initial magnet URI compact (≤15 trackers); AddTorrentAlert appends the full list safely
        val boosted = if (cfg.autoBoostTrackers) {
            MagnetUtils.appendTrackers(rawMagnet, TrackerBooster.getTrackers(appContext).take(15))
        } else {
            rawMagnet
        }
        val saveDir = defaultSaveDir
        val meta = SavedTaskMeta(
            infoHash = hash,
            magnetUri = rawMagnet,
            name = displayName,
            saveDir = saveDir.absolutePath,
            addedAt = System.currentTimeMillis(),
            isPaused = false,
            isSequential = cfg.sequentialByDefault
        )
        metas[hash] = meta
        try {
            persistMetas()
        } catch (_: Throwable) {
        }
        // Immediately start libtorrent download (0ms) AND run parallel Kotlin HTTP tracker + cache booster
        pushSnapshotsAsync()
        emitToast("已添加，正在多路连接节点与 HTTPS Tracker…")

        engineExec.execute {
            try {
                if (!started || !session.isRunning) {
                    if (startError.isNotBlank()) {
                        errors[hash] = startError
                        emitToast("引擎未就绪：$startError")
                        pushSnapshotsAsync()
                    }
                    return@execute
                }
                var flags = torrent_flags_t().or_(TorrentFlags.AUTO_MANAGED)
                if (cfg.sequentialByDefault) flags = flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                lastReboostAt[hash] = System.currentTimeMillis()
                markEngineActive()
                trace("session.download.magnet:${hash.take(8)}:len=${boosted.length}")
                session.download(boosted, saveDir, flags)
                trace("session.download.done:${hash.take(8)}")
                pushSnapshotsAsync()
                mainHandler.postDelayed({ clearCrashLock() }, 8000L)
            } catch (t: Throwable) {
                val msg = "${t.javaClass.simpleName}: ${t.message ?: "添加失败"}"
                errors[hash] = msg
                emitToast("添加失败: $msg")
                pushSnapshotsAsync()
            }
        }
        // Launch Kotlin HttpURLConnection peer discovery immediately (uses Android Conscrypt TLS + VPN/proxy!)
        triggerHttpPeerBoost(hash, announceToast = true)
        return true
    }

    private fun triggerHttpPeerBoost(hash: String, announceToast: Boolean) {
        cacheExec.execute {
            try {
                // 1) Parallel .torrent cache fetch (saves & safely applies when user's proxy reaches itorrents.org)
                val curMeta = metas[hash]
                val curHandle = findOwnedHandle(hash)
                val needsMeta = curHandle == null || (try {
                    curHandle.status()?.state() == TorrentStatus.State.DOWNLOADING_METADATA
                } catch (_: Throwable) {
                    true
                })
                if (needsMeta && curMeta != null && cacheAttempted.add(hash)) {
                    val bytes = TorrentCacheResolver.tryFetchTorrentBytes(hash, timeoutMs = 8000)
                    if (bytes != null) {
                        try {
                            val ti = TorrentInfo(bytes)
                            if (ti.infoHash().toHex().lowercase(Locale.ROOT) == hash) {
                                val tf = repo.torrentFileFor(hash)
                                tf.writeBytes(bytes)
                                engineExec.execute {
                                    val latestMeta = metas[hash] ?: return@execute
                                    metas[hash] = latestMeta.copy(
                                        name = ti.name().ifBlank { latestMeta.name },
                                        torrentFilePath = tf.absolutePath
                                    )
                                    persistMetas()
                                    emitToast("⚡ 已拉取到种子缓存：${ti.name().ifBlank { hash.take(8) }}")
                                    // Safely swap magnet task for cached TorrentInfo with a 400ms gap
                                    val old = findOwnedHandle(hash)
                                    try {
                                        if (old != null && old.isValid && old.status()?.state() == TorrentStatus.State.DOWNLOADING_METADATA) {
                                            session.remove(old)
                                            handles.remove(hash)
                                            mainHandler.postDelayed({
                                                engineExec.execute {
                                                    try {
                                                        val m = metas[hash] ?: return@execute
                                                        var flags = torrent_flags_t().or_(TorrentFlags.AUTO_MANAGED)
                                                        if (m.isPaused) flags = flags.or_(TorrentFlags.PAUSED)
                                                        if (m.isSequential) flags = flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                                                        session.download(ti, File(m.saveDir).apply { mkdirs() }, null, null, null, flags)
                                                        pushSnapshotsAsync()
                                                    } catch (_: Throwable) {
                                                    }
                                                }
                                            }, 500L)
                                        }
                                    } catch (_: Throwable) {
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }

                // 2) Parallel Kotlin HTTP/HTTPS tracker announce (filtered to real peer IPs only)
                val res = HttpTrackerBooster.announceForPeers(hash, TrackerBooster.getTrackers(appContext))
                val filterNote = if (res.filteredFakeCount > 0) "（过滤代理假IP ${res.filteredFakeCount}）" else ""
                val summary = "HTTP直连 ${res.okTrackers}/${res.totalTrackers} 有效 · 真实节点 ${res.peers.size}$filterNote · 最高做种 ${res.totalSeeds}" +
                    if (res.okTrackers == 0 && res.lastError.isNotBlank()) "（${res.lastError}）" else ""
                lastHttpProbeNote[hash] = summary
                if (res.peers.isNotEmpty()) {
                    engineExec.execute {
                        try {
                            val th = findOwnedHandle(hash) ?: return@execute
                            var injected = 0
                            for ((ip, port) in res.peers.take(40)) {
                                try {
                                    th.swig().connect_peer(TcpEndpoint(ip, port).swig())
                                    injected++
                                } catch (_: Throwable) {
                                }
                            }
                            trace("http.connectPeer:$injected/${res.peers.size}")
                            if (announceToast && injected > 0) {
                                emitToast("直连发现 $injected 个真实节点（来自 ${res.okTrackers} 个 Tracker）")
                            }
                        } catch (_: Throwable) {
                        }
                    }
                } else if (announceToast) {
                    emitToast(summary)
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun addTorrentBytes(torrentBytes: ByteArray): Boolean {
        return try {
            val ti = TorrentInfo(torrentBytes)
            val hash = ti.infoHash().toHex().lowercase(Locale.ROOT)
            if (metas.containsKey(hash)) {
                emitToast("该种子任务已在列表中")
                return false
            }
            val tf = repo.torrentFileFor(hash)
            tf.writeBytes(torrentBytes)
            val saveDir = defaultSaveDir
            val cfg = repo.loadSettings()
            val meta = SavedTaskMeta(
                infoHash = hash,
                magnetUri = "",
                name = ti.name().ifBlank { hash.take(10) },
                saveDir = saveDir.absolutePath,
                addedAt = System.currentTimeMillis(),
                isPaused = false,
                isSequential = cfg.sequentialByDefault,
                torrentFilePath = tf.absolutePath
            )
            metas[hash] = meta
            persistMetas()
            engineExec.execute {
                try {
                    if (!started || !session.isRunning) {
                        errors[hash] = startError.ifBlank { "引擎未就绪" }
                        pushSnapshotsAsync()
                        return@execute
                    }
                    var flags = torrent_flags_t().or_(TorrentFlags.AUTO_MANAGED)
                    if (cfg.sequentialByDefault) flags = flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                    session.download(ti, saveDir, null, null, null, flags)
                } catch (t: Throwable) {
                    errors[hash] = "${t.javaClass.simpleName}: ${t.message ?: "添加种子失败"}"
                    pushSnapshotsAsync()
                }
            }
            pushSnapshotsAsync()
            emitToast("已添加种子：${meta.name}")
            true
        } catch (t: Throwable) {
            emitToast("解析 .torrent 失败: ${t.message ?: "文件损坏"}")
            false
        }
    }

    fun togglePause(infoHash: String) {
        val hash = infoHash.lowercase(Locale.ROOT)
        engineExec.execute {
            try {
                val th = findOwnedHandle(hash) ?: return@execute
                val st = th.status() ?: return@execute
                val paused = st.flags().and_(TorrentFlags.PAUSED).non_zero()
                if (paused) {
                    safeModeTriggered = false
                    th.resume()
                    metas[hash]?.let { metas[hash] = it.copy(isPaused = false) }
                } else {
                    th.pause()
                    if (st.state() != TorrentStatus.State.DOWNLOADING_METADATA) th.saveResumeData()
                    metas[hash]?.let { metas[hash] = it.copy(isPaused = true) }
                }
                persistMetas()
            } catch (_: Throwable) {
            }
        }
    }

    fun pauseAll() {
        engineExec.execute { pauseAllInternal() }
    }

    private fun pauseAllInternal() {
        metas.keys.forEach { hash ->
            try {
                val th = findOwnedHandle(hash) ?: return@forEach
                val st = th.status()
                th.pause()
                if (st != null && st.state() != TorrentStatus.State.DOWNLOADING_METADATA) th.saveResumeData()
                metas[hash]?.let { metas[hash] = it.copy(isPaused = true) }
            } catch (_: Throwable) {
            }
        }
        persistMetas()
    }

    fun resumeAll() {
        engineExec.execute {
            safeModeTriggered = false
            metas.keys.forEach { hash ->
                try {
                    val th = findOwnedHandle(hash) ?: return@forEach
                    th.resume()
                    metas[hash]?.let { metas[hash] = it.copy(isPaused = false) }
                } catch (_: Throwable) {
                }
            }
            persistMetas()
        }
    }

    fun boostTrackers(infoHash: String? = null) {
        engineExec.execute {
            if (infoHash != null) {
                val hash = infoHash.lowercase(Locale.ROOT)
                val th = findOwnedHandle(hash)
                if (th != null) {
                    val added = injectTrackers(th)
                    emitToast(if (added > 0) "已新增 $added 条优选 Tracker 并启动直连探测" else "正在执行 HTTP/HTTPS 节点与种子缓存探测…")
                }
                cacheAttempted.remove(hash)
                triggerHttpPeerBoost(hash, announceToast = true)
            } else {
                var n = 0
                var totalAdded = 0
                metas.keys.forEach { hash ->
                    val th = findOwnedHandle(hash) ?: return@forEach
                    totalAdded += injectTrackers(th)
                    triggerHttpPeerBoost(hash, announceToast = false)
                    n++
                }
                emitToast(
                    when {
                        n == 0 -> "暂无运行中的任务"
                        totalAdded > 0 -> "已为 $n 个任务新增 $totalAdded 条 Tracker 并启动直连探测"
                        else -> "已为 $n 个任务触发直连节点探测"
                    }
                )
            }
        }
    }

    fun toggleSequential(infoHash: String) {
        val hash = infoHash.lowercase(Locale.ROOT)
        engineExec.execute {
            try {
                val th = findOwnedHandle(hash) ?: return@execute
                val cur = metas[hash]?.isSequential ?: false
                if (cur) {
                    th.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                    emitToast("已切换为常规高速分片模式")
                } else {
                    th.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                    emitToast("已开启顺序下载（适合边下边播）")
                }
                metas[hash]?.let { metas[hash] = it.copy(isSequential = !cur) }
                persistMetas()
            } catch (_: Throwable) {
            }
        }
    }

    fun removeTask(infoHash: String, deleteFiles: Boolean) {
        val hash = infoHash.lowercase(Locale.ROOT)
        metas.remove(hash)
        errors.remove(hash)
        speedHistories.remove(hash)
        lastReboostAt.remove(hash)
        cacheAttempted.remove(hash)
        lastHttpProbeNote.remove(hash)
        persistMetas()
        engineExec.execute {
            val th = handles.remove(hash)
            if (th != null && th.isValid) {
                try {
                    if (deleteFiles) session.remove(th, SessionHandle.DELETE_FILES)
                    else session.remove(th)
                } catch (_: Exception) {
                }
            }
            repo.deleteMetaFiles(hash)
        }
    }

    fun removeCompletedTasks(deleteFiles: Boolean): Int {
        val finishedHashes = buildSnapshots().filter { it.isFinished }.map { it.infoHash }
        finishedHashes.forEach { removeTask(it, deleteFiles) }
        return finishedHashes.size
    }

    /** Returns a natural-sorted list of video files in a torrent (for auto-playing next episode). */
    fun getSortedVideos(infoHash: String): List<FileEntry> {
        return getFiles(infoHash)
            .filter { it.isVideo }
            .sortedWith { a, b -> FormatUtils.naturalCompare(a.relativePath.ifBlank { a.name }, b.relativePath.ifBlank { b.name }) }
    }

    /** Returns human-readable diagnostic summary for one task. */
    fun getTaskDiagnostics(infoHash: String): String {
        val hash = infoHash.lowercase(Locale.ROOT)
        val meta = metas[hash]
        val th = findOwnedHandle(hash)
        val st = try {
            th?.status()
        } catch (_: Throwable) {
            null
        }
        val trackersCount = try {
            th?.trackers()?.size ?: 0
        } catch (_: Throwable) {
            0
        }
        val uploaded = try {
            st?.allTimeUpload() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        val downloaded = try {
            st?.allTimeDownload() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        val stateName = st?.state()?.name ?: "未挂载"
        val err = errors[hash].orEmpty().ifBlank { "无" }
        return buildString {
            appendLine("名称：${meta?.name ?: hash.take(10)}")
            appendLine("InfoHash：$hash")
            appendLine("引擎状态：$stateName")
            appendLine("DHT 节点：$dhtNodes")
            appendLine("Tracker 数：$trackersCount 条")
            lastHttpProbeNote[hash]?.let { appendLine("直连探测：$it") }
            appendLine("种子 / 节点：${st?.numSeeds() ?: 0} / ${st?.numPeers() ?: 0}")
            appendLine("当前速率：↓ ${FormatUtils.speed(st?.downloadPayloadRate()?.toLong() ?: 0L)} / ↑ ${FormatUtils.speed(st?.uploadPayloadRate()?.toLong() ?: 0L)}")
            appendLine("累计传输：↓ ${FormatUtils.bytes(downloaded)} / ↑ ${FormatUtils.bytes(uploaded)}（分享率 ${FormatUtils.shareRatio(uploaded, downloaded)}）")
            appendLine("下载目录：${meta?.saveDir ?: defaultSaveDir.absolutePath}")
            append("最近错误：$err")
        }
    }

    fun getFiles(infoHash: String): List<FileEntry> {
        return try {
            val th = findOwnedHandle(infoHash) ?: return emptyList()
            val st = th.status() ?: return emptyList()
            if (st.state() == TorrentStatus.State.DOWNLOADING_METADATA) return emptyList()
            val ti = th.torrentFile() ?: return emptyList()
            val fs = ti.files() ?: return emptyList()
            val count = fs.numFiles()
            val progress = try {
                th.fileProgress()
            } catch (_: Throwable) {
                LongArray(count)
            }
            val priorities = try {
                th.filePriorities()
            } catch (_: Throwable) {
                Priority.array(Priority.DEFAULT, count)
            }
            val out = ArrayList<FileEntry>(count)
            for (i in 0 until count) {
                val name = fs.fileName(i).orEmpty()
                val rel = fs.filePath(i).orEmpty()
                val size = fs.fileSize(i)
                val dl = progress.getOrNull(i) ?: 0L
                val pri = priorities.getOrNull(i) ?: Priority.DEFAULT
                out.add(
                    FileEntry(
                        index = i,
                        name = name,
                        relativePath = rel,
                        sizeBytes = size,
                        downloadedBytes = dl,
                        selected = pri != Priority.IGNORE,
                        isVideo = MagnetUtils.isVideoFile(name)
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun setFileSelections(infoHash: String, selectedIndices: Set<Int>) {
        engineExec.execute {
            try {
                val th = findOwnedHandle(infoHash) ?: return@execute
                val st = th.status() ?: return@execute
                if (st.state() == TorrentStatus.State.DOWNLOADING_METADATA) return@execute
                val ti = th.torrentFile() ?: return@execute
                val count = ti.numFiles()
                val prios = Array(count) { idx ->
                    if (idx in selectedIndices) Priority.DEFAULT else Priority.IGNORE
                }
                th.prioritizeFiles(prios)
                th.saveResumeData()
                emitToast("已更新下载文件选择（${selectedIndices.size}/$count）")
            } catch (_: Throwable) {
            }
        }
    }

    data class StreamFileHandle(
        val file: File,
        val sizeBytes: Long,
        val fileOffsetInTorrent: Long,
        val pieceLength: Int,
        val numPieces: Int,
        val torrentHandle: TorrentHandle,
        val fileName: String
    )

    /** Lightweight stream handle lookup for HTTP Range seeks without resetting piece deadlines. */
    fun getStreamFileHandle(infoHash: String, fileIndex: Int): StreamFileHandle? {
        return try {
            val hash = infoHash.lowercase(Locale.ROOT)
            val th = findOwnedHandle(hash) ?: return null
            val st = th.status() ?: return null
            if (st.state() == TorrentStatus.State.DOWNLOADING_METADATA) return null
            val ti = th.torrentFile() ?: return null
            val fs = ti.files() ?: return null
            if (fileIndex < 0 || fileIndex >= fs.numFiles()) return null
            StreamFileHandle(
                file = File(th.savePath(), fs.filePath(fileIndex)),
                sizeBytes = fs.fileSize(fileIndex),
                fileOffsetInTorrent = fs.fileOffset(fileIndex),
                pieceLength = ti.pieceLength(),
                numPieces = ti.numPieces(),
                torrentHandle = th,
                fileName = fs.fileName(fileIndex).orEmpty()
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Enable sequential streaming mode and prioritize head (2MB) + tail (1MB MP4 moov) for instant playback. */
    fun prepareStream(infoHash: String, fileIndex: Int): StreamFileHandle? {
        val hash = infoHash.lowercase(Locale.ROOT)
        val sf = getStreamFileHandle(hash, fileIndex) ?: return null
        val th = sf.torrentHandle
        val ti = th.torrentFile() ?: return null
        val fs = ti.files() ?: return null
        val size = sf.sizeBytes
        val offset = sf.fileOffsetInTorrent
        val pieceLen = sf.pieceLength
        val numPieces = sf.numPieces

        // Ensure streaming task is running, sequential, and target file has TOP_PRIORITY
        th.resume()
        th.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        metas[hash]?.let { metas[hash] = it.copy(isPaused = false, isSequential = true) }
        try {
            val curPrios = th.filePriorities()
            val next = Array(fs.numFiles()) { idx ->
                when {
                    idx == fileIndex -> Priority.TOP_PRIORITY
                    curPrios.getOrNull(idx) == Priority.IGNORE -> Priority.IGNORE
                    else -> Priority.LOW
                }
            }
            th.prioritizeFiles(next)
            th.clearPieceDeadlines()
            // Prioritize head (~2 MB) for container header
            val headPieces = FormatUtils.byteRangeToPieces(offset, 0L, minOf(size, 2L * 1024 * 1024), pieceLen, numPieces)
            headPieces.forEachIndexed { i, p ->
                th.piecePriority(p, Priority.TOP_PRIORITY)
                th.setPieceDeadline(p, i * 150)
            }
            // Prioritize tail (~1 MB) for MP4 moov atom at EOF
            if (size > 1024 * 1024) {
                val tailStart = (size - 1024 * 1024).coerceAtLeast(0L)
                val tailPieces = FormatUtils.byteRangeToPieces(offset, tailStart, size - tailStart, pieceLen, numPieces)
                tailPieces.forEachIndexed { i, p ->
                    th.piecePriority(p, Priority.SIX)
                    th.setPieceDeadline(p, 500 + i * 200)
                }
            }
            th.forceReannounce(0)
        } catch (_: Exception) {
        }
        persistMetas()

        return sf
    }

    /** Block until pieces covering [rangeStart, rangeStart+readLen) are downloaded, or return false on cancel/timeout. */
    fun awaitByteRange(
        sf: StreamFileHandle,
        rangeStart: Long,
        readLen: Long,
        isCancelled: () -> Boolean,
        timeoutMs: Long = 45_000L
    ): Boolean {
        val th = sf.torrentHandle
        if (!th.isValid) return false
        val activePieces = FormatUtils.byteRangeToPieces(
            sf.fileOffsetInTorrent, rangeStart, readLen, sf.pieceLength, sf.numPieces
        )
        if (activePieces.isEmpty()) return true

        // Sliding lookahead window (+12 pieces ahead)
        val lookaheadLast = (activePieces.last + 12).coerceAtMost(sf.numPieces - 1)
        try {
            for (p in activePieces) {
                if (!th.havePiece(p)) {
                    th.piecePriority(p, Priority.TOP_PRIORITY)
                    th.setPieceDeadline(p, 0)
                }
            }
            for ((idx, p) in ((activePieces.last + 1)..lookaheadLast).withIndex()) {
                if (!th.havePiece(p)) {
                    th.piecePriority(p, Priority.SIX)
                    th.setPieceDeadline(p, 200 + idx * 150)
                }
            }
        } catch (_: Exception) {
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isCancelled() || !th.isValid) return false
            val allHave = try {
                activePieces.all { th.havePiece(it) }
            } catch (_: Exception) {
                false
            }
            if (allHave && sf.file.exists()) return true
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    fun getFileProgressFraction(infoHash: String, fileIndex: Int): Pair<Float, Long> {
        return try {
            val th = findOwnedHandle(infoHash) ?: return Pair(0f, 0L)
            val st = th.status() ?: return Pair(0f, 0L)
            if (st.state() == TorrentStatus.State.DOWNLOADING_METADATA) return Pair(0f, st.downloadPayloadRate().toLong())
            val ti = th.torrentFile() ?: return Pair(0f, 0L)
            val size = ti.files().fileSize(fileIndex)
            val done = th.fileProgress().getOrNull(fileIndex) ?: 0L
            val frac = if (size > 0L) (done.toFloat() / size.toFloat()).coerceIn(0f, 1f) else 0f
            val rate = st.downloadPayloadRate().toLong()
            Pair(frac, rate)
        } catch (_: Throwable) {
            Pair(0f, 0L)
        }
    }

    fun findBestVideoIndex(infoHash: String): Int {
        return try {
            val th = findOwnedHandle(infoHash) ?: return -1
            val st = th.status() ?: return -1
            if (st.state() == TorrentStatus.State.DOWNLOADING_METADATA) return -1
            findBestVideoIndex(th.torrentFile() ?: return -1)
        } catch (_: Throwable) {
            -1
        }
    }

    private fun findBestVideoIndex(ti: TorrentInfo): Int {
        val fs = ti.files() ?: return -1
        var bestIdx = -1
        var bestSize = -1L
        for (i in 0 until fs.numFiles()) {
            val name = fs.fileName(i).orEmpty()
            if (MagnetUtils.isVideoFile(name)) {
                val sz = fs.fileSize(i)
                if (sz > bestSize) {
                    bestSize = sz
                    bestIdx = i
                }
            }
        }
        return bestIdx
    }

    fun buildSnapshots(): List<TaskSnapshot> {
        val out = ArrayList<TaskSnapshot>(metas.size)
        var sumDl = 0L
        var sumUl = 0L
        for ((hash, meta) in metas) {
            val th = findOwnedHandle(hash)
            val st = if (th != null) {
                try {
                    if (th.isValid) {
                        trace("snap.status:${hash.take(8)}")
                        th.status()
                    } else null
                } catch (_: Throwable) {
                    handles.remove(hash)
                    null
                }
            } else null
            val ti = if (th != null && st != null) {
                try {
                    if (th.isValid && st.state() != TorrentStatus.State.DOWNLOADING_METADATA) {
                        trace("snap.torrentFile:${hash.take(8)}")
                        th.torrentFile()
                    } else null
                } catch (_: Throwable) {
                    null
                }
            } else null
            val hasMeta = ti != null && ti.numFiles() > 0
            val total = st?.totalWanted()?.takeIf { it > 0L } ?: ti?.totalSize() ?: 0L
            val done = st?.totalWantedDone() ?: 0L
            val prog = st?.progress() ?: 0f
            val dlRate = st?.downloadPayloadRate()?.toLong() ?: 0L
            val ulRate = st?.uploadPayloadRate()?.toLong() ?: 0L
            val paused = st?.flags()?.and_(TorrentFlags.PAUSED)?.non_zero() ?: meta.isPaused
            val finished = (st?.isFinished == true) || (st?.isSeeding == true) || (hasMeta && total > 0 && done >= total)
            sumDl += dlRate
            sumUl += ulRate

            val hist = speedHistories.getOrPut(hash) { ArrayDeque(24) }
            synchronized(hist) {
                hist.addLast(dlRate)
                while (hist.size > 24) hist.removeFirst()
            }

            val label = when {
                errors.containsKey(hash) -> "出错"
                paused -> "已暂停"
                finished -> "已完成"
                st == null || !hasMeta || st.state() == TorrentStatus.State.DOWNLOADING_METADATA -> {
                    val peers = st?.numPeers() ?: 0
                    if (peers > 0) "已连 $peers 节点 · 拉取索引…" else "寻找节点中 (DHT $dhtNodes)"
                }
                st.state() == TorrentStatus.State.CHECKING_FILES || st.state() == TorrentStatus.State.CHECKING_RESUME_DATA -> "校验文件"
                dlRate > 0L -> "极速下载中"
                else -> "等待节点"
            }

            val videoIdx = if (ti != null && hasMeta) findBestVideoIndex(ti) else -1
            out.add(
                TaskSnapshot(
                    infoHash = hash,
                    name = (st?.name()?.takeIf { it.isNotBlank() } ?: meta.name),
                    magnetUri = meta.magnetUri,
                    totalSize = total,
                    downloadedSize = done,
                    progress = if (finished) 1f else prog.coerceIn(0f, 1f),
                    downloadRate = dlRate,
                    uploadRate = ulRate,
                    numSeeds = st?.numSeeds() ?: 0,
                    numPeers = st?.numPeers() ?: 0,
                    stateLabel = label,
                    isPaused = paused,
                    isFinished = finished,
                    hasMetadata = hasMeta,
                    isSequential = meta.isSequential,
                    errorMsg = errors[hash].orEmpty(),
                    saveDir = meta.saveDir,
                    primaryVideoIndex = videoIdx,
                    fileCount = ti?.numFiles() ?: 0,
                    speedHistory = synchronized(hist) { hist.toList() },
                    addedAt = meta.addedAt
                )
            )
        }
        totalDownloadRate = sumDl
        totalUploadRate = sumUl
        dhtNodes = try {
            session.dhtNodes()
        } catch (_: Exception) {
            0L
        }
        return out.sortedByDescending { it.addedAt }
    }

    private fun persistMetas() {
        repo.saveTasks(metas.values.toList())
    }

    private fun scheduleTick() {
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!started) return
                engineExec.execute {
                    val snaps = try {
                        buildSnapshots()
                    } catch (_: Throwable) {
                        buildMetaOnlySnapshots()
                    }
                    val now = System.currentTimeMillis()
                    // Gentle auto-reboost for stalled unpaused tasks every 45s
                    if (repo.loadSettings().autoBoostTrackers) {
                        handles.forEach { (hash, th) ->
                            try {
                                if (!th.isValid) return@forEach
                                val st = th.status() ?: return@forEach
                                val paused = st.flags().and_(TorrentFlags.PAUSED).non_zero()
                                if (paused || st.isFinished) return@forEach
                                val stalled = st.state() == TorrentStatus.State.DOWNLOADING_METADATA || st.downloadPayloadRate() <= 0
                                val last = lastReboostAt[hash] ?: 0L
                                if (stalled && now - last > 45_000L) {
                                    lastReboostAt[hash] = now
                                    injectTrackers(th)
                                    triggerHttpPeerBoost(hash, announceToast = false)
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    if (now - lastGlobalTick > 15_000L) {
                        lastGlobalTick = now
                        handles.values.forEach { th ->
                            try {
                                // Only request resume data when metadata has already been received
                                val st = if (th.isValid) th.status() else null
                                if (st != null && st.state() != TorrentStatus.State.DOWNLOADING_METADATA && !st.isFinished) {
                                    trace("tick.saveResume")
                                    th.saveResumeData()
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    val dl = totalDownloadRate
                    val ul = totalUploadRate
                    val dht = dhtNodes
                    mainHandler.post {
                        synchronized(listeners) {
                            listeners.forEach { it.onSnapshotsUpdated(snaps, dl, ul, dht) }
                        }
                    }
                }
                mainHandler.postDelayed(this, 1000L)
            }
        }, 500L)
    }

    fun hasActiveDownloads(): Boolean {
        return handles.values.any { th ->
            if (!th.isValid) return@any false
            val st = th.status() ?: return@any false
            !st.isFinished && !st.flags().and_(TorrentFlags.PAUSED).non_zero()
        }
    }

    fun shutdown() {
        started = false
        clearCrashLock()
        try {
            handles.values.forEach { if (it.isValid) it.saveResumeData() }
            session.stop()
        } catch (_: Throwable) {
        }
        engineExec.shutdownNow()
        cacheExec.shutdownNow()
    }
}
