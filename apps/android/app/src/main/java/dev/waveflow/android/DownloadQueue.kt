package dev.waveflow.android

import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.waveflow_mobile.LibraryEntry
import uniffi.waveflow_mobile.MediaException
import uniffi.waveflow_mobile.MediaLibrary
import uniffi.waveflow_mobile.Original

internal class DownloadQueue(
    private val source: MediaSource,
    private val app: WaveFlowApp,
    private val scope: CoroutineScope,
    private val library: VideoLibrary,
    private val accounts: SavedServers,
    private val downloader: OriginalDownload,
    private val refresh: suspend () -> Unit,
) {
    private val offline get() = app.offline
    private val owner get() = source.owner
    private val session get() = source.session
    private val activeServer get() = source.activeServer
    private val servers get() = source.servers
    private val posters get() = source.posters
    private val sidecarCaptions get() = source.sidecarCaptions
    var slot: TransferSlot? = null
        private set
    private var captionJob: Job? = null
    var captionStatus by mutableStateOf<CaptionStatus?>(null)
        private set
    val fetchingCaptions get() = captionStatus?.label == R.string.fetching_subtitles
    var removing by mutableStateOf(false)
        private set
    var removeFailed by mutableStateOf(false)
        private set
    private var transfer: Job? = null
    private var resumeJob: Job? = null
    private var resumeTargets by mutableStateOf(emptySet<String>())
    private var pauseRequested = false
    var downloads by mutableStateOf(emptyList<Download>())
        private set
    var restoring by mutableStateOf(true)
        private set
    val running get() = resumeTargets.isNotEmpty() || transferring
    private val transferring get() = downloads.any { it.error == null || it.error == R.string.queued }

    fun restore() {
        scope.launch {
            try {
                downloads = downloader.restore()
                refresh()
            } finally {
                restoring = false
                resumePending()
            }
        }
    }

    /** 单集和整季共用版本隔离规则，原片变化的旧任务必须单独确认重下。 */
    fun enqueue(entries: List<Pair<LibraryEntry, Original>>, path: List<Folder>, captions: Boolean): Boolean {
        val identity = owner ?: return false
        val directory = path.lastOrNull() ?: return false
        val season = directory.seasons.find { it.key == directory.key }
        val label = if (season == null) {
            path.takeLast(2).joinToString(" · ") { it.title }
        } else {
            "${directory.title} · ${season.name}"
        }
        val tasks = entries.mapNotNull { (video, version) ->
            val id = downloadId(identity, video.key, version.id)
            val existing = downloads.find { it.id == id }
            if (existing?.error == R.string.changed) {
                return@mapNotNull null
            }
            val number = video.detail.removePrefix("#").toIntOrNull()
            val episode = if (directory.last != null && number != null) {
                Episode(downloadId(identity, directory.key, "season"), number, directory.last, label,
                    seriesGroup(identity, directory.key))
            } else {
                null
            }
            existing?.copy(captions = sidecarCaptions && captions, info = video.info())
                ?: Download(id, video.key, video.name, version, episode = episode, captions = sidecarCaptions && captions, info = video.info())
        }
        return start(tasks, restart = false)
    }

    /** 在请求原片前核对登录身份，绝不向新来源发送旧任务的影片标识。 */
    fun matches(task: Download): Boolean {
        val identity = owner ?: return false
        return downloadId(identity, task.item, task.version.id) == task.id
    }

    /** 已保存登录的任务不需要先进入对应服务器，可直接从断点继续。 */
    fun resumable(task: Download): Boolean =
        matches(task) || (task.error != R.string.server_expired && task.error != R.string.wrong_account &&
            savedServer(task.account) != null)

    /** 仅版本无法校验时提供显式重下，普通重试保留文件。 */
    fun retry(task: Download) {
        val restart = task.error == R.string.changed
        if (matches(task)) {
            start(listOf(task), restart)
        } else {
            resumeSaved(listOf(task.copy(autoResume = true)), restart, announce = true)
        }
    }

    /** 一次仅恢复当前来源或已保存账号下已暂停的任务，版本冲突和失败项不自动重试。 */
    fun resumeAll() {
        val paused = downloads.filter { it.error == R.string.download_paused }
        val current = paused.filter(::matches)
        if (current.isNotEmpty()) {
            val others = paused.filterNot(::matches).filter { savedServer(it.account) != null }
            if (start(current, restart = false) && others.isNotEmpty()) {
                val batch = transfer ?: return
                scope.launch {
                    batch.join()
                    if (!batch.isCancelled && !pauseRequested && transfer === batch && app.foreground) {
                        resumeSaved(others.filter { it in downloads }, restart = false, announce = true)
                    }
                }
            }
            return
        }
        resumeSaved(paused.filter { savedServer(it.account) != null }.map { it.copy(autoResume = true) },
            restart = false, announce = true)
    }

    /** 下载页只在任务状态变化后读取分区容量，不跟随每次写入刷新。 */
    suspend fun freeSpace(): Long = withContext(Dispatchers.IO) { downloader.available() }

    /** 只检查当前页面需要的副本，包含首页紧邻集；页面关闭时终止余下的检查。 */
    suspend fun inspectCopies(copies: List<Video>, verifyCaptions: Boolean): Map<Uri, CopyCheck> = withContext(Dispatchers.IO) {
        copies.associate { video ->
            ensureActive()
            video.uri to library.inspect(video, verifyCaptions)
        }
    }

    /** 只接受片库中仍存在的下载副本，跨页和旋转不打断已经确认的清理。 */
    fun removeCopies(selected: List<Video>) {
        if (removing || restoring || running || fetchingCaptions) {
            return
        }
        val keys = selected.map { it.uri }.toSet()
        val copies = app.videos.filter { it.downloaded && it.uri in keys }
        if (copies.isEmpty()) {
            return
        }
        removing = true
        removeFailed = false
        scope.launch {
            try {
                for (video in copies) {
                    try {
                        library.forget(video)
                        if (captionStatus?.uri == video.uri) {
                            captionStatus = null
                        }
                    } catch (_: IOException) {
                        removeFailed = true
                    }
                }
            } finally {
                refresh()
                removing = false
            }
        }
    }

    fun canRepair(video: Video): Boolean {
        val task = library.repairTask(video) ?: return false
        return resumable(task) && downloads.none { it.id == task.id }
    }

    fun repairNeedsLogin(video: Video): Boolean {
        val task = library.repairTask(video) ?: return false
        return !resumable(task) && downloads.none { it.id == task.id }
    }

    fun repair(video: Video): Boolean {
        if (offline || running || removing || restoring || fetchingCaptions || !canRepair(video)) {
            return false
        }
        val task = library.repairTask(video) ?: return false
        return if (matches(task)) {
            start(listOf(task), restart = true)
        } else {
            resumeSaved(listOf(task), restart = true, announce = true)
        }
    }

    fun canFetchCaptions(video: Video): Boolean {
        if (offline) {
            return false
        }
        if (sidecarCaptions && owner?.let { library.copyKey(video, it) } != null) {
            return true
        }
        val server = savedServer(library.repairTask(video)?.account) ?: return false
        return server.type.mediaServer || server.type == Provider.DLNA
    }

    /** 解析已下载的精确版本，只请求字幕候选，不打开视频流。 */
    fun fetchCaptions(video: Video) {
        if (!canFetchCaptions(video) || removing || restoring || running || captionJob?.isCompleted == false) {
            return
        }
        val active = session?.takeIf { sidecarCaptions && owner?.let { library.copyKey(video, it) } != null }
        val server = savedServer(library.repairTask(video)?.account)
        captionStatus = CaptionStatus(video.uri, R.string.fetching_subtitles)
        captionJob = scope.launch {
            var restored: MediaLibrary? = null
            val label = try {
                val network = downloader.transport.downloadNetwork()
                val connection = active ?: server?.let { accounts.restore(it).also { value -> restored = value } }
                    ?: throw DownloadError(R.string.server_expired)
                val identity = connection.downloadScope()
                val key = library.copyKey(video, identity) ?: throw DownloadError(R.string.wrong_account)
                if (network != downloader.transport.downloadNetwork()) {
                    throw DownloadError(R.string.network_changed)
                }
                val source = connection.transfer(key.item, key.version)
                if ("${source.server}\u0000${source.account}" != identity) {
                    throw DownloadError(R.string.wrong_account)
                }
                if (source.captions.isEmpty()) {
                    R.string.subtitles_missing
                } else {
                    val count = withContext(Dispatchers.IO) {
                        downloader.transport.withDownload(network) { client ->
                            library.captions.fetch(key.id, source, client)
                        }
                    }
                    if (count > 0) { R.string.subtitles_saved } else { R.string.subtitles_failed }
                }
            } catch (failure: DownloadError) {
                failure.label
            } catch (failure: MediaException) {
                failure.label()
            } catch (_: IOException) {
                R.string.subtitles_failed
            } catch (_: SecurityException) {
                R.string.local_permission
            } finally {
                restored?.close()
            }
            ensureActive()
            captionStatus = CaptionStatus(video.uri, label)
        }
    }

    /** 已暂停的任务只在用户确认后清除，失败保留记录。 */
    fun discard(task: Download) {
        if (running || restoring) {
            return
        }
        restoring = true
        scope.launch {
            try {
                downloader.discard(task.id)
                downloads = downloads.filterNot { it.id == task.id }
            } catch (_: IOException) {
                update(task.copy(error = R.string.delete_failed))
            } finally {
                restoring = false
            }
        }
    }

    /** 活动任务排在最前，其他已暂停任务保持原顺序。 */
    private fun update(task: Download) {
        downloads = listOf(task) + downloads.filterNot { it.id == task.id }
    }

    private fun savedServer(account: String?): SavedServer? =
        account?.let { id -> servers.firstOrNull { it.id == id } }

    /** 冷启动、回到前台或恢复不计流量 Wi-Fi 时检查可自动继续的已保存账号任务。 */
    fun resumePending() {
        if (!app.foreground || source.listingServers || offline || restoring || removing || running) {
            return
        }
        val tasks = downloads.filter {
            it.error == R.string.download_paused && it.autoResume && savedServer(it.account) != null
        }
        resumeSaved(tasks, restart = false, announce = false)
    }

    /** 按已保存账号逐个恢复会话；后台续传不改变当前浏览的服务器。 */
    private fun resumeSaved(tasks: List<Download>, restart: Boolean, announce: Boolean): Boolean {
        if (offline || removing || restoring || tasks.isEmpty() || transfer?.isCompleted == false ||
            resumeJob?.isCompleted == false
        ) {
            return false
        }
        val grouped = tasks.groupBy { it.account }.mapNotNull { (account, group) ->
            savedServer(account)?.let { server -> server to group }
        }
        if (grouped.isEmpty()) {
            return false
        }
        val network = runCatching { downloader.transport.downloadNetwork() }
        if (network.isFailure) {
            if (announce) {
                val label = (network.exceptionOrNull() as? DownloadError)?.label ?: R.string.download_wifi
                Toast.makeText(app, label, Toast.LENGTH_SHORT).show()
            }
            return false
        }
        resumeTargets = grouped.flatMap { it.second }.map { it.id }.toSet()
        resumeJob = scope.launch {
            try {
                for ((server, group) in grouped) {
                    if (offline || restoring || removing || transfer?.isCompleted == false || (!announce && !app.foreground)) {
                        break
                    }
                    if (runCatching { downloader.transport.downloadNetwork() }.isFailure) {
                        break
                    }
                    val connection = try {
                        accounts.restore(server)
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (_: DownloadError) {
                        disableResume(group, R.string.server_expired)
                        continue
                    } catch (_: MediaException) {
                        disableResume(group, R.string.server_expired)
                        continue
                    }
                    val identity = connection.downloadScope()
                    val (matching, invalid) = group.partition { downloadId(identity, it.item, it.version.id) == it.id }
                    if (invalid.isNotEmpty()) {
                        disableResume(invalid, R.string.wrong_account)
                    }
                    if (matching.isEmpty()) {
                        connection.close()
                        continue
                    }
                    var handedOff = false
                    try {
                        ensureActive()
                        if (savedServer(server.id) != server || (!announce && !app.foreground)) {
                            continue
                        }
                        handedOff = startWith(connection, identity, matching, restart, server.id, true, announce)
                        if (handedOff) {
                            val job = transfer
                            job?.join()
                        }
                    } finally {
                        if (!handedOff) {
                            connection.close()
                        }
                    }
                }
            } finally {
                resumeTargets = emptySet()
                resumeJob = null
                app.releaseIfIdle()
            }
        }
        return true
    }

    private fun disableResume(tasks: List<Download>, label: Int) {
        val ids = tasks.map { it.id }.toSet()
        if (tasks.any { it.repair && downloads.none { pending -> pending.id == it.id } }) {
            Toast.makeText(app, label, Toast.LENGTH_SHORT).show()
        }
        downloads = downloads.map { task ->
            if (task.id in ids) { task.copy(error = label, autoResume = false) } else { task }
        }
        downloader.disarm(ids)
    }

    /** 下载前重新解析所选版本；认证请求仅在本次传输调用栈内存活。 */
    private fun start(tasks: List<Download>, restart: Boolean): Boolean {
        val connection = session ?: return false
        val identity = owner ?: return false
        val account = activeServer?.id
        val prepared = tasks.map { it.copy(account = it.account ?: account, autoResume = true) }
        return startWith(connection, identity, prepared, restart, account, false, announce = true)
    }

    private fun startWith(
        connection: MediaLibrary,
        identity: String,
        tasks: List<Download>,
        restart: Boolean,
        account: String?,
        ownsConnection: Boolean,
        announce: Boolean,
    ): Boolean {
        if (offline || removing || tasks.isEmpty() || transferring || restoring ||
            (!ownsConnection && resumeTargets.isNotEmpty()) || transfer?.isCompleted == false ||
            tasks.any { downloadId(identity, it.item, it.version.id) != it.id }
        ) {
            return false
        }
        val network = try {
            downloader.transport.downloadNetwork()
        } catch (failure: DownloadError) {
            if (announce) {
                Toast.makeText(app, failure.label, Toast.LENGTH_SHORT).show()
            }
            return false
        }
        val prepared = tasks.map { it.copy(account = it.account ?: account, autoResume = true, error = R.string.queued) }
        val ids = tasks.map { it.id }.toSet()
        downloads = prepared + downloads.filterNot { it.id in ids }
        var current = prepared.first().copy(error = null)
        update(current)
        pauseRequested = false
        val job = scope.launch {
            try {
                downloader.save(prepared, downloads)
                if (downloader.transport.downloadNetwork() != network) {
                    throw DownloadError(R.string.network_changed)
                }
                val system = TransferSlot(app, network)
                slot = system
                system.acquire()
                for ((index, task) in prepared.withIndex()) {
                    ensureActive()
                    current = task.copy(received = if (restart) { 0 } else { task.received }, error = null)
                    update(current)
                    if (downloader.transport.downloadNetwork() != network) {
                        throw DownloadError(R.string.network_changed)
                    }
                    try {
                        val poster = posters.get(connection, identity, task.item, task.info.tag, network)
                        if (downloader.transport.downloadNetwork() != network) {
                            throw DownloadError(R.string.network_changed)
                        }
                        val source = connection.transfer(task.item, task.version.id)
                        val file = downloader.receive(source, task, network, restart) { bytes, length ->
                            current = current.copy(received = bytes, total = length)
                            update(current)
                            system.progress((index * 100 + current.percent) / prepared.size)
                        }
                        withContext(NonCancellable) {
                            library.downloaded(file, task, poster)
                            downloader.clear(task.id)
                            refresh()
                            downloads = downloads.filterNot { it.id == task.id }
                        }
                    } catch (_: MediaException.Missing) {
                        ensureActive()
                        disableResume(listOf(current), R.string.wrong_version)
                    } catch (failure: DownloadError) {
                        ensureActive()
                        if (failure.label !in listOf(R.string.changed, R.string.wrong_version,
                                R.string.stream_unavailable, R.string.download_failed)) {
                            throw failure
                        }
                        disableResume(listOf(current), failure.label)
                    }
                }
            } catch (failure: MediaException) {
                ensureActive()
                current = current.copy(error = failure.label(), autoResume = false)
                update(current)
                withContext(NonCancellable) { runCatching { downloader.arm(current.id, false) } }
            } catch (failure: DownloadError) {
                ensureActive()
                if (failure.label != R.string.network_changed && failure.label != R.string.download_wifi) {
                    current = current.copy(error = failure.label, autoResume = false)
                    update(current)
                    withContext(NonCancellable) { runCatching { downloader.arm(current.id, false) } }
                }
            } catch (_: IOException) {
                ensureActive()
                current = current.copy(error = R.string.download_failed, autoResume = false)
                update(current)
                withContext(NonCancellable) { runCatching { downloader.arm(current.id, false) } }
            } catch (_: SecurityException) {
                current = current.copy(error = R.string.local_permission, autoResume = false)
                update(current)
                withContext(NonCancellable) { runCatching { downloader.arm(current.id, false) } }
            } finally {
                slot?.finish()
                slot = null
                withContext(NonCancellable) {
                    if (downloads.any { it.id == current.id && it.error == null }) {
                        val paused = withContext(Dispatchers.IO) { downloader.paused(current) }
                        val auto = current.autoResume && !pauseRequested
                        if (!auto) {
                            downloader.arm(current.id, false)
                        }
                        update(paused.copy(autoResume = auto))
                    }
                    val auto = current.autoResume && !pauseRequested
                    val queued = downloads.filter { it.error == R.string.queued }
                    if (queued.isNotEmpty()) {
                        val stopped = queued.associate { it.id to it.copy(error = R.string.download_paused, autoResume = auto) }
                        if (!auto) {
                            for (id in stopped.keys) {
                                downloader.arm(id, false)
                            }
                        }
                        downloads = downloads.map { task -> stopped[task.id] ?: task }
                    }
                    if (ownsConnection) {
                        connection.close()
                    }
                    app.releaseIfIdle()
                }
            }
        }
        transfer = job
        return true
    }

    /** 暂停保留已落盘的部分，等旧任务关闭输出流后才能继续。 */
    fun pause() {
        val pending = downloads.filter { it.id in resumeTargets && it.error == R.string.download_paused }
        if (transfer?.isCompleted == false || resumeTargets.isNotEmpty()) {
            pauseRequested = true
        }
        if (pending.isNotEmpty()) {
            disableResume(pending, R.string.download_paused)
        }
        interrupt()
    }

    /** 系统因网络约束中止传输时保留自动续传标记，不当作手动暂停。 */
    fun interrupt() {
        resumeJob?.cancel()
        transfer?.cancel()
    }

    fun suspendNetwork() {
        interrupt()
        captionJob?.cancel()
    }

    fun disconnect() {
        captionJob?.cancel()
        captionStatus = null
        pause()
    }
}
