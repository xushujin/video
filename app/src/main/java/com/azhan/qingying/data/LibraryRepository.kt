package com.azhan.qingying.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.azhan.qingying.security.EncryptionSession
import com.azhan.qingying.security.PlaylistCrypto
import com.azhan.qingying.util.NaturalOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.Base64
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

data class AddFolderResult(
    val folderId: String?,
    val folderName: String,
    val addedCount: Int,
    val alreadyExists: Boolean = false,
    val error: String? = null,
) {
    val isSuccess: Boolean get() = error == null
}

/** 分组加密 / 解除加密进度。 */
enum class CryptoAction { ENCRYPT, DECRYPT }

data class CryptoProgress(
    val folderId: String,
    val action: CryptoAction,
    val completed: Int,
    val total: Int,
    val currentName: String,
)

/** 加密 / 解锁 / 解除加密的结果。 */
sealed interface CryptoResult {
    data class Encrypted(val count: Int, val failed: List<String>) : CryptoResult
    data class Unlocked(val count: Int) : CryptoResult
    data class Decrypted(val count: Int, val failed: List<String>) : CryptoResult
    data class Failed(val message: String) : CryptoResult
}

/**
 * 视频库：目录（分组）与视频清单的唯一入口。
 *
 * 目录授权走 SAF（ACTION_OPEN_DOCUMENT_TREE）并 takePersistableUriPermission，
 * 因此不需要任何存储权限，重启后依然可读。
 *
 * 内存里保留一份快照（StateFlow）供 UI 直接读，写路径统一过 [mutate] 串行化，
 * 避免「扫描中又点了删除」这类并发写把 DataStore 里的清单冲掉。
 */
class LibraryRepository(
    private val context: Context,
    private val store: VideoStore,
    private val scanner: VideoScanner,
    private val scope: CoroutineScope,
) {

    private val mutex = Mutex()

    private val _folders = MutableStateFlow<List<VideoFolder>>(emptyList())
    val folders: StateFlow<List<VideoFolder>> = _folders.asStateFlow()

    private val _progress = MutableStateFlow<Map<String, PlayProgress>>(emptyMap())
    val progress: StateFlow<Map<String, PlayProgress>> = _progress.asStateFlow()

    private val _prefs = MutableStateFlow(AppPrefs())
    val prefs: StateFlow<AppPrefs> = _prefs.asStateFlow()

    /** 正在补时长的目录 id，UI 用它显示「正在读取时长…」。 */
    private val _probing = MutableStateFlow<Set<String>>(emptySet())
    val probing: StateFlow<Set<String>> = _probing.asStateFlow()

    /** 加密 / 解除加密进度（UI 用来显示不可取消的进度弹窗）。 */
    private val _cryptoProgress = MutableStateFlow<CryptoProgress?>(null)
    val cryptoProgress: StateFlow<CryptoProgress?> = _cryptoProgress.asStateFlow()

    private var progressWriteJob: Job? = null

    init {
        // 只做一次「开机装载」，之后本进程就是这份数据的唯一写入方。
        //
        // 不用 collect 持续回流：DataStore 的写是异步的，乐观更新之后
        // 回流可能先送来旧值，把刚写进去的清单盖回去（扫描/补时长时尤其明显）。
        scope.launch {
            EncryptionSession.clear()
            // 加密分组启动时一律回到锁定状态：视频清单只存在密文里，等用户输入密码再解密到内存
            _folders.value = store.folders.first().map { folder ->
                if (folder.encrypted) folder.copy(videos = emptyList()) else folder
            }
            _progress.value = store.progress.first()
            _prefs.value = store.prefs.first()
        }
    }

    // ------------------------------------------------------------ 目录管理

    /** 添加一个本地文件夹为分组。重复添加同一目录会直接重扫，而不是建第二条记录。 */
    suspend fun addFolder(treeUri: Uri): AddFolderResult = withContext(Dispatchers.IO) {
        val uriString = treeUri.toString()
        val existing = mutex.withLock { _folders.value.firstOrNull { it.treeUri == uriString } }
        if (existing != null) {
            if (existing.encrypted) {
                return@withContext AddFolderResult(
                    folderId = existing.id,
                    folderName = existing.name,
                    addedCount = 0,
                    alreadyExists = true,
                    error = "已加密的文件夹请先解除加密后再扫描",
                )
            }
            // 顺便补上写权限：老版本只持久化了读权限，重新选择一次目录即可升级
            persistTreePermission(treeUri)
            val added = scanInto(existing.id, treeUri)
            return@withContext AddFolderResult(
                folderId = existing.id,
                folderName = existing.name,
                addedCount = added,
                alreadyExists = true,
            )
        }

        persistTreePermission(treeUri)

        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: return@withContext AddFolderResult(null, "", 0, error = "无法读取该目录")

        val name = root.name?.takeIf { it.isNotBlank() } ?: "未命名目录"
        val folder = VideoFolder(
            id = uriString,
            name = name,
            treeUri = uriString,
            addedAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )
        mutate { it + folder }
        val added = scanInto(folder.id, treeUri)
        AddFolderResult(folderId = folder.id, folderName = name, addedCount = added)
    }

    /** 重扫一个目录：新增文件入库，已删除的从清单里摘掉。 */
    suspend fun rescan(folderId: String): Int = withContext(Dispatchers.IO) {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return@withContext 0
        if (folder.encrypted) return@withContext 0
        scanInto(folderId, Uri.parse(folder.treeUri))
    }

    suspend fun rescanAll(): Int = withContext(Dispatchers.IO) {
        var total = 0
        for (folder in mutex.withLock { _folders.value }) {
            if (folder.encrypted) continue
            total += scanInto(folder.id, Uri.parse(folder.treeUri))
        }
        total
    }

    /**
     * 移除目录（只移除分组记录，不删除文件）。
     * 已加密的目录必须先解除加密，否则密文文件留在手机上再也解不开。
     *
     * @return true 表示已移除；false 表示目录不存在或处于加密状态。
     */
    suspend fun removeFolder(folderId: String): Boolean = withContext(Dispatchers.IO) {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return@withContext false
        if (folder.encrypted) return@withContext false
        EncryptionSession.unregister(folderId)
        mutate { list -> list.filterNot { it.id == folderId } }
        runCatching {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(folder.treeUri),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }.onFailure {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(folder.treeUri),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        true
    }

    /**
     * 扫描并覆盖该目录的视频清单。
     *
     * 保留已有视频的 `durationMs` / `width` / `height` —— 这些是后台探测补上的，
     * 每次重扫都丢掉的话，用户每重扫一次就要重新等一遍。
     */
    private suspend fun scanInto(folderId: String, treeUri: Uri): Int {
        val raw = scanner.scan(treeUri)
        val previous = mutex.withLock {
            _folders.value.firstOrNull { it.id == folderId }?.videos.orEmpty()
                .associateBy { it.id }
        }
        val now = System.currentTimeMillis()
        val videos = raw.map { item ->
            val old = previous[item.uri.toString()]
            VideoItem(
                id = item.uri.toString(),
                uri = item.uri.toString(),
                folderId = folderId,
                fileName = item.fileName,
                relPath = item.relPath,
                size = item.size,
                modified = item.modified,
                durationMs = old?.durationMs ?: 0L,
                width = old?.width ?: 0,
                height = old?.height ?: 0,
            )
        }.sortedWith(compareBy(NaturalOrder) { it.relPath })

        mutate { list ->
            list.map { folder ->
                if (folder.id == folderId) {
                    folder.copy(videos = videos, updatedAt = now)
                } else {
                    folder
                }
            }
        }
        return videos.size
    }

    // ------------------------------------------------------------ 时长探测

    /** 列表展开时调用：给还没探测过时长的视频补上时长与分辨率。 */
    suspend fun probeDurations(folderId: String) {
        val pending = mutex.withLock {
            _folders.value.firstOrNull { it.id == folderId }
                ?.videos.orEmpty()
                .filter { !it.encrypted && it.durationMs <= 0L }
        }
        if (pending.isEmpty()) return
        _probing.value = _probing.value + folderId
        try {
            val resolved = HashMap<String, VideoScanner.ProbeResult>(pending.size)
            pending.chunked(PROBE_BATCH).forEach { batch ->
                for (video in batch) {
                    val result = scanner.probe(Uri.parse(video.uri)) ?: continue
                    if (result.durationMs > 0L) resolved[video.id] = result
                }
                if (resolved.isEmpty()) return@forEach
                applyProbeResults(folderId, resolved)
            }
        } finally {
            _probing.value = _probing.value - folderId
        }
    }

    private suspend fun applyProbeResults(
        folderId: String,
        resolved: Map<String, VideoScanner.ProbeResult>,
    ) {
        mutate { list ->
            list.map { folder ->
                if (folder.id != folderId) return@map folder
                folder.copy(
                    videos = folder.videos.map { video ->
                        val result = resolved[video.id] ?: return@map video
                        video.copy(
                            durationMs = result.durationMs,
                            width = result.width,
                            height = result.height,
                        )
                    },
                )
            }
        }
    }

    // ------------------------------------------------------------ 播放进度

    /**
     * 记录播放进度。播放中每几秒调一次，所以先在内存里改，再防抖落盘 ——
     * 否则 DataStore 每秒写一次文件。
     */
    fun saveProgress(videoId: String, positionMs: Long, durationMs: Long) {
        if (videoId.isBlank()) return
        val snapshot = _progress.value.toMutableMap()
        snapshot[videoId] = PlayProgress(
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            updatedAt = System.currentTimeMillis(),
        )
        _progress.value = snapshot
        progressWriteJob?.cancel()
        progressWriteJob = scope.launch {
            kotlinx.coroutines.delay(PROGRESS_DEBOUNCE_MS)
            store.saveProgress(_progress.value)
        }
    }

    suspend fun clearProgress(videoId: String) {
        _progress.value = _progress.value - videoId
        store.saveProgress(_progress.value)
    }

    fun clearAllProgress() {
        _progress.value = emptyMap()
        progressWriteJob?.cancel()
        progressWriteJob = scope.launch { store.saveProgress(emptyMap()) }
    }

    /** 「继续观看」用：按最近播放时间倒序，且过滤掉刚开始看和已经看完的。 */
    fun resumable(): List<Pair<VideoItem, PlayProgress>> {
        val all = _folders.value.flatMap { it.videos }.associateBy { it.id }
        return _progress.value
            .filterValues { it.isResumable }
            .entries
            .sortedByDescending { it.value.updatedAt }
            .mapNotNull { entry -> all[entry.key]?.let { it to entry.value } }
    }

    // ------------------------------------------------------------ 偏好

    suspend fun updatePrefs(transform: (AppPrefs) -> AppPrefs) {
        val next = transform(_prefs.value)
        _prefs.value = next
        store.savePrefs(next)
    }

    // ------------------------------------------------------------ 分组加密

    fun isUnlocked(folderId: String): Boolean = EncryptionSession.isUnlocked(folderId)

    /**
     * 加密一个分组：把目录内（含子目录）每个视频改写成隐藏的随机名 `.venc` 密文文件，
     * 删除原明文文件，并把视频清单用 fileKey 加密后落盘。
     *
     * 中途个别文件失败（例如权限不足）不会丢数据：失败的原文件保持原样，分组仍会加密，
     * 并在结果里把失败文件名报给用户。
     */
    suspend fun encryptFolder(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        if (folder.encrypted) return CryptoResult.Failed("这个列表已经加密了")
        if (folder.videos.isEmpty()) return CryptoResult.Failed("目录里没有可加密的视频")
        if (password.length < 4) return CryptoResult.Failed("密码至少需要 4 位")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(folderId)
            val key = PlaylistCrypto.newFileKey()
            val salt = PlaylistCrypto.newSalt()
            val iterations = LOCK_ITERATIONS
            val wrapped = PlaylistCrypto.wrapKey(key, password.toCharArray(), salt, iterations)
            val lock = FolderLock(
                salt = Base64.getEncoder().encodeToString(salt),
                wrappedKey = wrapped,
                iterations = iterations,
            )

            val videos = folder.videos
            val parents = HashMap<String, DocumentFile>()
            val updated = ArrayList<VideoItem>(videos.size)
            val failed = ArrayList<String>()
            _cryptoProgress.value = CryptoProgress(folderId, CryptoAction.ENCRYPT, 0, videos.size, "")
            try {
                videos.forEachIndexed { index, original ->
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.ENCRYPT, index, videos.size, original.fileName,
                    )
                    try {
                        // 加密后无法再让 MediaMetadataRetriever 读密文，时长/分辨率趁明文还在时补齐
                        var video = original
                        if (!video.encrypted && video.durationMs <= 0L) {
                            scanner.probe(Uri.parse(video.uri))?.let { probe ->
                                if (probe.durationMs > 0L) {
                                    video = video.copy(
                                        durationMs = probe.durationMs,
                                        width = probe.width,
                                        height = probe.height,
                                    )
                                }
                            }
                        }
                        updated.add(encryptVideoFile(video, key, parents))
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        updated.add(original)
                        failed.add("${original.fileName}（${t.message ?: "加密失败"}）")
                    }
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.ENCRYPT, index + 1, videos.size, original.fileName,
                    )
                }

                if (updated.none { it.encrypted }) {
                    return@withContext CryptoResult.Failed(
                        "加密失败：${failed.firstOrNull() ?: "没有文件被加密"}"
                    )
                }

                EncryptionSession.register(folderId, key)
                val sealed = PlaylistCrypto.sealVideos(updated, key)
                val now = System.currentTimeMillis()
                mutex.withLock {
                    val next = _folders.value.map { item ->
                        if (item.id == folderId) {
                            item.copy(
                                videos = updated,
                                encrypted = true,
                                lock = lock,
                                encryptedVideos = sealed,
                                encryptedCount = updated.size,
                                updatedAt = now,
                            )
                        } else {
                            item
                        }
                    }
                    _folders.value = next
                    store.saveFolders(redactForStorage(next))
                }
                CryptoResult.Encrypted(updated.count { it.encrypted }, failed)
            } finally {
                _cryptoProgress.value = null
            }
        }
    }

    /** 输入密码解锁列表：只把视频清单解密到内存，不改动磁盘上的密文文件。 */
    suspend fun unlockFolder(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        if (!folder.encrypted) return CryptoResult.Failed("这个列表没有加密")
        if (folder.videos.isNotEmpty()) return CryptoResult.Unlocked(folder.videos.size)

        return withContext(Dispatchers.IO) {
            val lock = folder.lock ?: return@withContext CryptoResult.Failed("加密信息已损坏")
            val key = unwrapLockKey(lock, password)
                ?: return@withContext CryptoResult.Failed("密码错误")
            val payload = folder.encryptedVideos
                ?: return@withContext CryptoResult.Failed("加密数据缺失")
            val videos = PlaylistCrypto.openVideos(payload, key)
                ?: return@withContext CryptoResult.Failed("解密失败，加密数据可能已损坏")

            EncryptionSession.register(folderId, key)
            mutex.withLock {
                _folders.value = _folders.value.map { item ->
                    if (item.id == folderId) item.copy(videos = videos) else item
                }
            }
            CryptoResult.Unlocked(videos.size)
        }
    }

    /** 立即锁定：清掉内存里的视频清单与密钥；流式解密没有明文缓存需要清理。 */
    suspend fun lockFolder(folderId: String) {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } } ?: return
        if (!folder.encrypted) return
        EncryptionSession.unregister(folderId)
        mutex.withLock {
            val next = _folders.value.map { item ->
                if (item.id == folderId) item.copy(videos = emptyList()) else item
            }
            _folders.value = next
            store.saveFolders(redactForStorage(next))
        }
    }

    /**
     * 解除加密：输入密码后把每个加密视频还原回原来的子目录与文件名，并删除密文文件。
     * 全部还原成功后移除加密信息，目录恢复成普通明文分组。
     */
    suspend fun decryptFolder(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        if (!folder.encrypted) return CryptoResult.Failed("这个列表没有加密")
        val lock = folder.lock ?: return CryptoResult.Failed("加密信息已损坏")
        val key = unwrapLockKey(lock, password)
            ?: return CryptoResult.Failed("密码错误")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(folderId)
            val videos = folder.videos.ifEmpty {
                val payload = folder.encryptedVideos
                    ?: return@withContext CryptoResult.Failed("加密数据缺失")
                PlaylistCrypto.openVideos(payload, key)
                    ?: return@withContext CryptoResult.Failed("解密失败，加密数据可能已损坏")
            }
            EncryptionSession.register(folderId, key)

            val parents = HashMap<String, DocumentFile>()
            val out = ArrayList<VideoItem>(videos.size)
            val failed = ArrayList<String>()
            _cryptoProgress.value = CryptoProgress(folderId, CryptoAction.DECRYPT, 0, videos.size, "")
            try {
                videos.forEachIndexed { index, video ->
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.DECRYPT, index, videos.size, video.fileName,
                    )
                    try {
                        out.add(decryptVideoFile(video, key, parents))
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        out.add(video)
                        failed.add("${video.fileName}（${t.message ?: "解密失败"}）")
                    }
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.DECRYPT, index + 1, videos.size, video.fileName,
                    )
                }

                val leftEncrypted = out.any { it.encrypted }
                mutex.withLock {
                    val now = System.currentTimeMillis()
                    val next = _folders.value.map { item ->
                        if (item.id != folderId) {
                            item
                        } else if (!leftEncrypted) {
                            item.copy(
                                videos = out,
                                encrypted = false,
                                lock = null,
                                encryptedVideos = null,
                                encryptedCount = 0,
                                updatedAt = now,
                            )
                        } else {
                            item.copy(
                                videos = out,
                                encryptedVideos = PlaylistCrypto.sealVideos(out, key),
                                encryptedCount = out.size,
                                updatedAt = now,
                            )
                        }
                    }
                    _folders.value = next
                    store.saveFolders(redactForStorage(next))
                }

                if (!leftEncrypted) {
                    EncryptionSession.unregister(folderId)
                    CryptoResult.Decrypted(out.size, failed)
                } else {
                    CryptoResult.Decrypted(out.count { !it.encrypted }, failed)
                }
            } finally {
                _cryptoProgress.value = null
            }
        }
    }

    private fun unwrapLockKey(lock: FolderLock, password: String): SecretKeySpec? = runCatching {
        val salt = Base64.getDecoder().decode(lock.salt)
        PlaylistCrypto.unwrapKey(lock.wrappedKey, password.toCharArray(), salt, lock.iterations)
    }.getOrNull()

    private fun persistTreePermission(treeUri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }.onFailure {
            // 少数提供方只给读权限：至少保住读取，加密时会给出明确的写权限失败提示
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
    }

    private fun ensureTreeWritable(treeUri: String) {
        persistTreePermission(Uri.parse(treeUri))
    }

    private fun parentDirOf(
        treeUri: String,
        relPath: String,
        cache: MutableMap<String, DocumentFile>,
    ): DocumentFile {
        val dirRel = relPath.substringBeforeLast('/', "")
        cache[dirRel]?.let { return it }
        val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
            ?: throw IllegalStateException("无法访问目录")
        var dir = root
        if (dirRel.isNotEmpty()) {
            for (segment in dirRel.split('/').filter { it.isNotEmpty() }) {
                dir = dir.findFile(segment)?.takeIf { it.isDirectory }
                    ?: throw IllegalStateException("找不到子目录 $segment")
            }
        }
        cache[dirRel] = dir
        return dir
    }

    private fun createHiddenDoc(parent: DocumentFile): DocumentFile {
        val name = ".${UUID.randomUUID().toString().replace("-", "")}.venc"
        return parent.createFile("application/octet-stream", name)
            ?: throw IllegalStateException("无法创建加密文件（可能缺少写权限）")
    }

    private fun deleteDoc(uri: String): Boolean =
        runCatching { DocumentFile.fromSingleUri(context, Uri.parse(uri))?.delete() == true }
            .getOrDefault(false)

    private fun encryptVideoFile(
        video: VideoItem,
        key: SecretKeySpec,
        parents: MutableMap<String, DocumentFile>,
    ): VideoItem {
        if (video.encrypted) return video
        val parent = parentDirOf(video.folderId, video.relPath, parents)
        var newDoc: DocumentFile? = null
        try {
            newDoc = createHiddenDoc(parent)
            val input = context.contentResolver.openInputStream(Uri.parse(video.uri))
                ?: throw FileNotFoundException("无法读取原文件")
            input.use { source ->
                val out = context.contentResolver.openOutputStream(newDoc.uri, "wt")
                    ?: throw IllegalStateException("无法写入加密文件")
                out.use { target -> PlaylistCrypto.encryptStream(source, target, key) }
            }
            // 密文完整写好后才删原文件；删不掉则整体回滚，避免留下孤儿密文
            if (!deleteDoc(video.uri)) {
                throw IllegalStateException("无法删除原文件（缺少写权限）")
            }
            return video.copy(
                uri = newDoc.uri.toString(),
                encrypted = true,
            )
        } catch (t: Throwable) {
            runCatching { newDoc?.delete() }
            throw t
        }
    }

    private fun decryptVideoFile(
        video: VideoItem,
        key: SecretKeySpec,
        parents: MutableMap<String, DocumentFile>,
    ): VideoItem {
        if (!video.encrypted) return video
        val parent = parentDirOf(video.folderId, video.relPath, parents)
        val doc = parent.createFile(mimeFor(video.fileName), video.fileName)
            ?: throw IllegalStateException("无法还原文件（可能缺少写权限）")
        try {
            val input = context.contentResolver.openInputStream(Uri.parse(video.uri))
                ?: throw FileNotFoundException("无法读取加密文件")
            input.use { encrypted ->
                val out = context.contentResolver.openOutputStream(doc.uri, "wt")
                    ?: throw IllegalStateException("无法写入还原文件")
                out.use { plain -> PlaylistCrypto.decryptStream(encrypted, plain, key) }
            }
            if (!deleteDoc(video.uri)) {
                throw IllegalStateException("无法删除加密文件")
            }
            val actualName = doc.name ?: video.fileName
            val dir = video.relPath.substringBeforeLast('/', "")
            val newRel = if (dir.isEmpty()) actualName else "$dir/$actualName"
            return video.copy(
                uri = doc.uri.toString(),
                fileName = actualName,
                relPath = newRel,
                encrypted = false,
            )
        } catch (t: Throwable) {
            runCatching { doc.delete() }
            throw t
        }
    }

    private fun mimeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v", "f4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "flv" -> "video/x-flv"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "3gp" -> "video/3gpp"
        "3g2" -> "video/3gpp2"
        "wmv", "asf" -> "video/x-ms-wmv"
        "mpg", "mpeg", "vob" -> "video/mpeg"
        "ogv" -> "video/ogg"
        "rm", "rmvb" -> "application/vnd.rn-realmedia"
        else -> "video/*"
    }

    // ------------------------------------------------------------ 内部

    /** 串行化所有对清单的写入：改内存快照 → 落盘。 */
    private suspend fun mutate(transform: (List<VideoFolder>) -> List<VideoFolder>) {
        mutex.withLock {
            val next = transform(_folders.value)
            _folders.value = next
            store.saveFolders(redactForStorage(next))
        }
    }

    /**
     * 写盘前脱敏：加密分组永远不把明文视频清单写入 DataStore。
     * 已解锁且有视频时先用 fileKey 重新加密清单，再清空 videos 字段；
     * 已锁定（内存里没有密钥）时只保留原有密文。
     */
    private fun redactForStorage(list: List<VideoFolder>): List<VideoFolder> = list.map { folder ->
        if (!folder.encrypted) {
            folder
        } else {
            val key = EncryptionSession.key(folder.id)
            if (key != null && folder.videos.isNotEmpty()) {
                folder.copy(
                    videos = emptyList(),
                    encryptedVideos = PlaylistCrypto.sealVideos(folder.videos, key),
                    encryptedCount = folder.videos.size,
                )
            } else {
                folder.copy(videos = emptyList())
            }
        }
    }

    companion object {
        /** 每批探测这么多视频就落一次盘，进度可见、又不至于频繁写文件。 */
        private const val PROBE_BATCH = 24

        /** 进度写盘防抖：快速拖动进度条时不会疯狂写库。 */
        private const val PROGRESS_DEBOUNCE_MS = 800L

        /** PBKDF2 迭代次数：与同系列一致，兼顾老设备解锁速度与暴力破解成本。 */
        private const val LOCK_ITERATIONS = 120_000
    }
}
