package com.azhan.qingying.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.azhan.qingying.security.DeviceKeyStore
import com.azhan.qingying.security.EncryptionSession
import com.azhan.qingying.security.PlaylistCrypto
import com.azhan.qingying.util.NaturalOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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

/** 加密 / 解除加密进度。 */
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
    /** 列表密码已设置成功（此时还没加密任何文件）。 */
    data object PasswordSet : CryptoResult
    /** 锁定列表完成：只改列表锁定状态，不加密文件。 */
    data class ListLocked(val totalEncrypted: Int) : CryptoResult
    /** 解锁列表完成：列表恢复可见，并顺带用同一个密码解锁了 [unlockedFiles] 个加密文件。 */
    data class ListUnlocked(val totalEncrypted: Int, val unlockedFiles: Int) : CryptoResult
    data class Failed(val message: String) : CryptoResult
}

/** 删除单个视频文件的结果。 */
sealed interface DeleteResult {
    data class Deleted(val title: String, val fileMissing: Boolean = false) : DeleteResult
    data class Failed(val message: String) : DeleteResult
}

/**
 * 视频库：目录（分组）与视频清单的唯一入口。
 *
 * 目录授权走 SAF（ACTION_OPEN_DOCUMENT_TREE）并 takePersistableUriPermission，
 * 因此不需要任何存储权限，重启后依然可读。
 *
 * 内存里保留一份快照（StateFlow）供 UI 直接读，写路径统一过 [mutate] 串行化，
 * 避免「扫描中又点了删除」这类并发写把 DataStore 里的清单冲掉。
 *
 * 加密是**文件级**的：每个视频独立加密（`.venc` 密文 + 独立 fileKey + 独立密码包裹），
 * 可以单独加密 / 解锁 / 解除加密 / 删除；清单始终明文落盘。
 * 进程重启后所有文件回到锁定状态，输入对应密码解锁后才能播放。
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

    /**
     * 当前会话里已解锁的加密视频 id（[EncryptionSession] 的可观察镜像）。
     * UI 用它判断「这个文件锁着没有」；进程重启后为空 = 全部锁定。
     */
    private val _unlockedVideoIds = MutableStateFlow<Set<String>>(emptySet())
    val unlockedVideoIds: StateFlow<Set<String>> = _unlockedVideoIds.asStateFlow()

    private var progressWriteJob: Job? = null

    init {
        // 只做一次「开机装载」，之后本进程就是这份数据的唯一写入方。
        //
        // 不用 collect 持续回流：DataStore 的写是异步的，乐观更新之后
        // 回流可能先送来旧值，把刚写进去的清单盖回去（扫描/补时长时尤其明显）。
        scope.launch {
            // 启动即锁定：内存里没有任何文件密钥，加密文件都要重新输密码解锁
            EncryptionSession.clear()
            _unlockedVideoIds.value = emptySet()
            // 设过密码的列表默认处于锁定态：每次启动都需要重新输入密码才能进入
            val loadedFolders = store.folders.first()
            val relocked = loadedFolders.map { folder ->
                if (folder.folderLock != null && !folder.locked) folder.copy(locked = true) else folder
            }
            _folders.value = relocked
            if (relocked != loadedFolders) store.saveFolders(relocked)
            _progress.value = store.progress.first()
            val loadedPrefs = store.prefs.first()
            _prefs.value = loadedPrefs
            runCatching { migrateLegacyCrypto(loadedPrefs) }
        }
    }

    /**
     * 旧密文格式（QYVENC01 / QYENC002、sidecar、列表级加密迁移）已整体移除，
     * 升级后一次性清掉与旧格式绑定的状态：移除读不了的旧加密条目、重置列表密码与锁定态。
     * 旧密文文件本身不会被删除（仍隐藏在原目录里，只是新版本不再识别）。
     */
    private suspend fun migrateLegacyCrypto(prefs: AppPrefs) {
        if (prefs.cryptoRevision >= CRYPTO_REVISION) return
        val folders = _folders.value
        val needsReset = folders.any { folder ->
            folder.locked || folder.folderLock != null || folder.videos.any { it.encrypted }
        }
        if (needsReset) {
            val now = System.currentTimeMillis()
            val migrated = folders.map { folder ->
                folder.copy(
                    videos = folder.videos.filter { !it.encrypted },
                    folderLock = null,
                    locked = false,
                    updatedAt = now,
                )
            }
            _folders.value = migrated
            store.saveFolders(migrated)
        }
        val next = prefs.copy(cryptoRevision = CRYPTO_REVISION)
        _prefs.value = next
        store.savePrefs(next)
    }

    /** 这个视频是否处于「加密且本会话未解锁」的状态。 */
    fun isVideoLocked(video: VideoItem): Boolean =
        video.encrypted && video.id !in _unlockedVideoIds.value

    // ------------------------------------------------------------ 目录管理

    /** 添加一个本地文件夹为分组。重复添加同一目录会直接重扫，而不是建第二条记录。 */
    suspend fun addFolder(treeUri: Uri): AddFolderResult = withContext(Dispatchers.IO) {
        val uriString = treeUri.toString()
        val existing = mutex.withLock { _folders.value.firstOrNull { it.treeUri == uriString } }
        if (existing != null) {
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

    /** 重扫一个目录：新增文件入库，已删除的从清单里摘掉（已加密的隐藏密文原样保留）。 */
    suspend fun rescan(folderId: String): Int = withContext(Dispatchers.IO) {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return@withContext 0
        scanInto(folderId, Uri.parse(folder.treeUri))
    }

    suspend fun rescanAll(): Int = withContext(Dispatchers.IO) {
        var total = 0
        for (folder in mutex.withLock { _folders.value }) {
            total += scanInto(folder.id, Uri.parse(folder.treeUri))
        }
        total
    }

    /**
     * 移除目录（只移除分组记录，不删除文件）。
     * 分组里还有加密文件时不允许移除：密文会在列表里失去入口，用户无法知道手机里
     * 还藏着这些文件 —— 需先解除加密或删除它们。
     *
     * @return true 表示已移除；false 表示目录不存在或还有加密文件。
     */
    suspend fun removeFolder(folderId: String): Boolean = withContext(Dispatchers.IO) {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return@withContext false
        if (folder.encryptedVideoCount > 0) return@withContext false
        EncryptionSession.unregisterAll(folder.videos.map { it.id })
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
     * 删除单个视频文件（明文、密文都可以直接删 —— 删除不需要解密）。
     *
     * 密文被删除后，清单里的对应条目与内存密钥一并清掉；正在播放时由 UI 侧
     * 先调用 PlaybackController.forgetVideo 把它从队列摘掉。
     */
    suspend fun deleteVideo(videoId: String): DeleteResult = withContext(Dispatchers.IO) {
        val video = mutex.withLock {
            _folders.value.asSequence().flatMap { it.videos.asSequence() }
                .firstOrNull { it.id == videoId }
        } ?: return@withContext DeleteResult.Failed("这个视频已经不在列表里了")

        ensureTreeWritable(video.folderId)

        val uri = Uri.parse(video.uri)
        val document = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
        var deleteError: String? = null
        val deleted = if (document == null) {
            false
        } else {
            try {
                document.delete()
            } catch (e: SecurityException) {
                return@withContext DeleteResult.Failed(
                    "没有删除权限。回到首页重新选择一次这个文件夹（会重新申请读写授权）再试",
                )
            } catch (t: Throwable) {
                deleteError = t.message
                false
            }
        }
        if (!deleted) {
            // 不用 exists() 判断：部分提供方对隐藏的 `.venc` 会误报不存在，
            // 之前因此出现过「误以为文件已不在，只删了清单记录却留下密文」。
            // 直接看还能不能读到这个文件：读不到才当作本来就不在。
            val stillReadable = runCatching {
                context.contentResolver.openInputStream(uri)?.use { true } ?: false
            }.getOrDefault(false)
            if (!stillReadable) {
                removeFromLibrary(video)
                return@withContext DeleteResult.Deleted(video.title, fileMissing = true)
            }
            return@withContext DeleteResult.Failed(
                deleteError ?: "系统拒绝删除这个文件（可能被其他 App 占用或只读）",
            )
        }

        removeFromLibrary(video)
        DeleteResult.Deleted(video.title)
    }

    private suspend fun removeFromLibrary(video: VideoItem) {
        EncryptionSession.unregister(video.id)
        _unlockedVideoIds.value = _unlockedVideoIds.value - video.id
        mutate { list ->
            list.map { folder ->
                if (folder.id == video.folderId) {
                    folder.copy(videos = folder.videos.filterNot { it.id == video.id })
                } else {
                    folder
                }
            }
        }
        clearProgress(video.id)
    }

    /**
     * 扫描并同步该目录的视频清单。
     *
     * 加密条目与明文一样以**磁盘为准**：
     * - 密文是隐藏的 `.venc` 文件，扫描器会单独收集（[VideoScanner.ScanResult.hidden]）；
     * - 清单里已登记的加密条目，只要密文还在目录里（或还能读出合法的 `QYENC003` 文件头）
     *   就保留；密文已被删掉、或者不是本版本格式的条目会被摘掉；
     * - 目录里新发现的 `.venc`（典型场景：重装应用后重新添加目录）会读出文件头确认是
     *   `QYENC003` 后生成「待解锁」占位条目，输入密码解锁时即可还原真实文件名与内容；
     * - 明文视频照常扫描并保留已探测到的时长 / 分辨率，按 id、uri 去重，
     *   任何密文 uri 都不会再作为明文条目出现。
     */
    private suspend fun scanInto(folderId: String, treeUri: Uri): Int {
        val scan = scanner.scan(treeUri)
        val previous = mutex.withLock {
            _folders.value.firstOrNull { it.id == folderId }?.videos.orEmpty()
        }
        val now = System.currentTimeMillis()
        val hiddenCiphers = scan.hidden.filter { it.name.endsWith(CIPHER_SUFFIX) }

        // 读取文件头并缓存校验结果：只有 magic 为 QYENC003 的才是本版本密文
        val validHeader = HashMap<String, Boolean>()
        fun isCurrentCipher(uri: String): Boolean = validHeader.getOrPut(uri) {
            readCipherHeader(uri) != null
        }

        // 1) 已有加密条目：还能从密文读出合法的 QYENC003 文件头就保留
        //    （不用 exists() 之类的存在性探测，避免部分文件提供方对隐藏文件误报）
        val adopted = ArrayList<VideoItem>()
        val takenIds = HashSet<String>()
        val takenUris = HashSet<String>()
        for (entry in previous) {
            if (!entry.encrypted) continue
            val alive = runCatching { isCurrentCipher(entry.uri) }.getOrDefault(false)
            if (alive && takenIds.add(entry.id) && takenUris.add(entry.uri)) adopted += entry
        }

        // 2) 目录里新发现的本版本密文：生成待解锁占位条目
        for (cipher in hiddenCiphers) {
            val uri = cipher.uri.toString()
            if (uri in takenUris) continue
            if (!isCurrentCipher(uri)) continue
            val placeholder = VideoItem(
                id = uri,
                uri = uri,
                folderId = folderId,
                fileName = PLACEHOLDER_CIPHER_NAME,
                relPath = cipher.relPath,
                size = cipher.size,
                encrypted = true,
            )
            if (takenIds.add(placeholder.id) && takenUris.add(uri)) adopted += placeholder
        }

        // 3) 明文视频：排除密文 uri，保留已探测到的时长 / 分辨率
        val byId = previous.associateBy { it.id }
        val byUri = previous.associateBy { it.uri }
        val plain = scan.videos.mapNotNull { item ->
            val uri = item.uri.toString()
            if (uri in takenUris) return@mapNotNull null
            if (uri in takenIds) return@mapNotNull null
            takenIds += uri
            takenUris += uri
            val old = byId[uri] ?: byUri[uri]
            VideoItem(
                id = uri,
                uri = uri,
                folderId = folderId,
                fileName = item.fileName,
                relPath = item.relPath,
                size = item.size,
                modified = item.modified,
                durationMs = old?.durationMs ?: 0L,
                width = old?.width ?: 0,
                height = old?.height ?: 0,
            )
        }

        val videos = (plain + adopted).sortedWith(compareBy(NaturalOrder) { it.relPath })

        // 被摘掉的加密条目（密文已删除 / 不再兼容的旧格式）：清理会话密钥与进度
        val keptIds = adopted.map { it.id }.toSet()
        val vanished = previous.filter { it.encrypted && it.id !in keptIds }
        if (vanished.isNotEmpty()) {
            val vanishedIds = vanished.map { it.id }
            EncryptionSession.unregisterAll(vanishedIds)
            _unlockedVideoIds.value = _unlockedVideoIds.value - vanishedIds.toSet()
            vanishedIds.forEach { clearProgress(it) }
        }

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

    /** 列表展开时调用：给还没探测过时长的视频补上时长与分辨率（加密文件跳过）。 */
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

    /** 「继续观看」用：按最近播放时间倒序，且过滤掉刚开始看、已经看完以及属于锁定列表的。 */
    fun resumable(): List<Pair<VideoItem, PlayProgress>> {
        val all = _folders.value
            .filter { !it.locked }
            .flatMap { it.videos }
            .associateBy { it.id }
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

    // ------------------------------------------------------------ 文件加密（每个视频独立）

    /**
     * 设置列表密码（列表还没设过密码时调用）。
     *
     * 密码经 PBKDF2-HMAC-SHA256 派生 KEK，只保存：随机盐、被 KEK 加密的校验挑战
     * （校验密码用）、以及被设备主密钥包裹的 KEK（[FileLock.kekEnvelope]，供加密免密取用）。
     * 密码本身不落盘、无法找回。之后加密文件 / 锁定列表都免密直接使用这个 KEK，
     * 解锁 / 解除加密时才需要再次输入密码。
     */
    suspend fun setFolderPassword(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        if (folder.folderLock != null) return CryptoResult.Failed("这个列表已经设置过密码")
        if (password.length < 4) return CryptoResult.Failed("密码至少需要 4 位")

        return withContext(Dispatchers.IO) {
            val salt = PlaylistCrypto.newSalt()
            val kek = PlaylistCrypto.deriveKek(password.toCharArray(), salt, LOCK_ITERATIONS)
            val envelope = DeviceKeyStore.wrap(kek.encoded)
                ?: return@withContext CryptoResult.Failed("无法使用设备密钥库保存密钥，请稍后重试")
            val lock = FileLock(
                salt = Base64.getEncoder().encodeToString(salt),
                wrappedKey = PlaylistCrypto.makePasswordCheck(kek),
                iterations = LOCK_ITERATIONS,
                kekEnvelope = envelope,
            )
            // 设置密码后列表默认进入锁定态：进入列表需要输入这个密码
            val ids = folder.videos.map { it.id }
            EncryptionSession.unregisterAll(ids)
            _unlockedVideoIds.value = _unlockedVideoIds.value - ids.toSet()
            mutate { list ->
                list.map {
                    if (it.id == folderId) it.copy(folderLock = lock, locked = true) else it
                }
            }
            CryptoResult.PasswordSet
        }
    }

    /**
     * 去掉列表锁定密码：取消列表锁定并删除列表密码信息。
     * 已经加密的文件不受影响 —— 每个密文头部仍自带原来的密码参数，之后解锁 / 解除加密
     * 仍需输入原来的密码；想继续给新文件做免密加密则需要重新设置密码。
     */
    suspend fun clearFolderPassword(folderId: String): Boolean {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return false
        if (folder.folderLock == null) return false
        mutate { list ->
            list.map {
                if (it.id == folderId) it.copy(folderLock = null, locked = false) else it
            }
        }
        return true
    }

    /**
     * 加密单个视频：改写成隐藏的随机名 `.venc` 密文文件并删除原明文。
     * 直接使用所属列表密码派生的 KEK（从 [FileLock.kekEnvelope] 解出），**不需要再输入密码**；
     * 列表还没设过密码时请先调用 [setFolderPassword]。
     * 文件本身获得独立的随机 fileKey，其被密码包裹的副本写在密文头部（`QYENC003`），
     * 所以单文件的锁定、删除互不影响，重装后也能凭密码独立恢复。
     */
    suspend fun encryptVideo(videoId: String): CryptoResult {
        val video = findVideo(videoId)
            ?: return CryptoResult.Failed("这个视频已经不在列表里了")
        if (video.encrypted) return CryptoResult.Failed("这个文件已经加密了")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(video.folderId)
            val folder = findFolder(video.folderId)
                ?: return@withContext CryptoResult.Failed("目录不存在")
            val folderKey = folderEncryptKey(folder)
                ?: return@withContext CryptoResult.Failed("请先设置列表密码，或重新添加该目录以刷新设备密钥")

            val encrypted = try {
                _cryptoProgress.value = CryptoProgress(video.folderId, CryptoAction.ENCRYPT, 0, 1, video.fileName)
                encryptOneFile(video, folderKey, HashMap())
            } finally {
                _cryptoProgress.value = null
            }

            // encryptOneFile 内部已把 fileKey 注册进内存会话，这里只把条目写回清单
            applyVideoItem(encrypted)
            _unlockedVideoIds.value = _unlockedVideoIds.value + video.id
            CryptoResult.Encrypted(1, emptyList())
        }
    }

    /**
     * 加密整个列表：对目录内（含子目录）所有还没加密的视频逐个加密。
     * 直接使用列表密码派生的 KEK（从 [FileLock.kekEnvelope] 解出），**不需要再输入密码**；
     * 每个文件独立随机 fileKey，再用 KEK 快速包裹写进各自的密文头部。
     *
     * 中途个别文件失败（例如权限不足）不会丢数据：失败的原文件保持原样，
     * 并在结果里把失败文件名报给用户。
     */
    suspend fun encryptFolder(folderId: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        val targets = folder.videos.filter { !it.encrypted }
        if (targets.isEmpty()) return CryptoResult.Failed("列表里没有可加密的视频")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(folderId)
            val folderKey = folderEncryptKey(folder)
                ?: return@withContext CryptoResult.Failed("请先设置列表密码，或重新添加该目录以刷新设备密钥")
            val parents = HashMap<String, DocumentFile>()
            val updatedIds = ArrayList<String>(targets.size)
            val failed = ArrayList<String>()
            _cryptoProgress.value = CryptoProgress(folderId, CryptoAction.ENCRYPT, 0, targets.size, "")
            try {
                targets.forEachIndexed { index, original ->
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.ENCRYPT, index, targets.size, original.fileName,
                    )
                    try {
                        val encrypted = encryptOneFile(original, folderKey, parents)
                        applyVideoItem(encrypted)
                        updatedIds += encrypted.id
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        failed.add("${original.fileName}（${t.message ?: "加密失败"}）")
                    }
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.ENCRYPT, index + 1, targets.size, original.fileName,
                    )
                }
            } finally {
                _cryptoProgress.value = null
            }

            if (updatedIds.isEmpty()) {
                CryptoResult.Failed("加密失败：${failed.firstOrNull() ?: "没有文件被加密"}")
            } else {
                _unlockedVideoIds.value = _unlockedVideoIds.value + updatedIds.toSet()
                CryptoResult.Encrypted(updatedIds.size, failed)
            }
        }
    }

    /**
     * 锁定列表：只针对**列表**本身，与列表下的文件是否加密无关。
     * - 列表标记为已锁定，UI 隐藏列表内容，需要输入列表密码解锁；
     * - 同时清掉本会话里该列表所有文件的密钥（正在播的加密视频立即失效）；
     * - **不加密任何文件** —— 加密文件是单独的操作用（[encryptVideo] / [encryptFolder]）。
     */
    suspend fun lockList(folderId: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        if (folder.folderLock == null) return CryptoResult.Failed("请先设置密码")
        val ids = folder.videos.map { it.id }
        EncryptionSession.unregisterAll(ids)
        _unlockedVideoIds.value = _unlockedVideoIds.value - ids.toSet()
        val totalEncrypted = folder.encryptedVideoCount
        mutate { list ->
            list.map { if (it.id == folderId) it.copy(locked = true) else it }
        }
        return CryptoResult.ListLocked(totalEncrypted)
    }

    /**
     * 解锁列表：校验列表密码后取消列表锁定，并顺手用同一个密码把列表里所有已加密
     * 文件的 fileKey 解出来放进本会话（一次输入密码即可解锁整个列表）。
     * 不修改任何密文 / 明文文件。
     */
    suspend fun unlockList(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        val guard = folder.folderLock ?: return CryptoResult.Failed("这个列表还没有设置密码")
        if (password.isEmpty()) return CryptoResult.Failed("请输入密码")
        return withContext(Dispatchers.IO) {
            val salt = runCatching { Base64.getDecoder().decode(guard.salt) }.getOrNull()
                ?: return@withContext CryptoResult.Failed("列表密码信息已损坏")
            val kek = PlaylistCrypto.deriveKek(password.toCharArray(), salt, guard.iterations)
            if (!PlaylistCrypto.verifyPasswordCheck(kek, guard.wrappedKey)) {
                return@withContext CryptoResult.Failed("列表密码错误")
            }

            val targets = folder.videos.filter { it.encrypted }
            val kekCache = HashMap<String, SecretKeySpec>()
            kekCache[cacheKey(salt, guard.iterations)] = kek
            val unlockedIds = ArrayList<String>(targets.size)
            val updatedItems = ArrayList<VideoItem>()
            for (video in targets) {
                val header = readCipherHeader(video.uri) ?: continue
                val fileKey = resolveFileKey(header, password, kekCache) ?: continue
                val meta = PlaylistCrypto.decryptMeta(header, fileKey) ?: continue
                EncryptionSession.register(video.id, fileKey)
                unlockedIds += video.id
                val merged = video.withCipherMeta(meta)
                if (merged != video) updatedItems += merged
            }
            if (unlockedIds.isNotEmpty()) {
                _unlockedVideoIds.value = _unlockedVideoIds.value + unlockedIds.toSet()
            }
            val updatedById = updatedItems.associateBy { it.id }
            mutate { list ->
                list.map { item ->
                    if (item.id != folderId) {
                        item
                    } else {
                        item.copy(
                            locked = false,
                            videos = item.videos.map { v -> updatedById[v.id] ?: v },
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                }
            }
            // 校验通过的 KEK 顺手刷新设备密钥包裹（换机 / 重装后 keystore 失效时自愈）
            healFolderLock(folderId, salt, guard.iterations, kek)
            CryptoResult.ListUnlocked(totalEncrypted = targets.size, unlockedFiles = unlockedIds.size)
        }
    }

    /**
     * 解锁单个加密视频：输入列表密码，从密文自描述的头部（salt / iterations / wrappedKey）
     * 派生出 KEK 并解开 fileKey，放进本会话的内存密钥表；同时用元数据补全条目。
     * 密文文件不改动，其他文件不受影响。
     *
     * 不依赖数据库或设备密钥库：重装后重新添加目录扫描出的「待解锁」占位条目，
     * 输入密码即可解锁并还原真实文件名。
     */
    suspend fun unlockVideo(videoId: String, password: String): CryptoResult {
        val video = findVideo(videoId)
            ?: return CryptoResult.Failed("这个视频已经不在列表里了")
        if (!video.encrypted) return CryptoResult.Failed("这个文件没有加密")
        if (video.id in _unlockedVideoIds.value) return CryptoResult.Unlocked(1)

        return withContext(Dispatchers.IO) {
            val header = readCipherHeader(video.uri)
                ?: return@withContext CryptoResult.Failed("无法读取加密文件（可能已损坏或被移除）")
            val kekCache = HashMap<String, SecretKeySpec>()
            val fileKey = resolveFileKey(header, password, kekCache)
                ?: return@withContext CryptoResult.Failed("密码错误")
            val meta = PlaylistCrypto.decryptMeta(header, fileKey)
                ?: return@withContext CryptoResult.Failed("加密文件已损坏")
            EncryptionSession.register(video.id, fileKey)
            _unlockedVideoIds.value = _unlockedVideoIds.value + video.id
            val updated = video.withCipherMeta(meta)
            if (updated != video) applyVideoItem(updated)
            kekCache[cacheKey(header.salt, header.iterations)]?.let { kek ->
                healFolderLock(video.folderId, header.salt, header.iterations, kek)
            }
            CryptoResult.Unlocked(1)
        }
    }

    /**
     * 解除单个文件的加密：输入密码，把密文还原成原文件名、原子目录的明文，
     * 并删除密文文件。其他文件不受影响。
     */
    suspend fun decryptVideo(videoId: String, password: String): CryptoResult {
        val video = findVideo(videoId)
            ?: return CryptoResult.Failed("这个视频已经不在列表里了")
        if (!video.encrypted) return CryptoResult.Failed("这个文件没有加密")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(video.folderId)
            _cryptoProgress.value = CryptoProgress(video.folderId, CryptoAction.DECRYPT, 0, 1, video.fileName)
            val result = try {
                decryptOneFile(video, password, HashMap(), HashMap())
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                return@withContext CryptoResult.Failed(t.message ?: "解除加密失败")
            } finally {
                _cryptoProgress.value = null
            }
            applyVideoItem(result.item)
            EncryptionSession.unregister(videoId)
            _unlockedVideoIds.value = _unlockedVideoIds.value - videoId
            healFolderLock(video.folderId, result.salt, result.iterations, result.kek)
            CryptoResult.Decrypted(1, emptyList())
        }
    }

    /**
     * 解除整个列表的加密：把所有加密视频逐个还原成明文。
     * 密码不匹配的文件会留在失败列表里，保持加密。
     *
     * 性能要点：批量还原时全部完成后只落盘一次清单；每个 (salt, iterations) 只跑一次
     * PBKDF2（同一批加密的文件共享盐值）；正文用 64KB 缓冲循环解密。
     */
    suspend fun decryptFolder(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        val targets = folder.videos.filter { it.encrypted }
        if (targets.isEmpty()) return CryptoResult.Failed("列表里没有已加密的视频")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(folderId)
            val parents = HashMap<String, DocumentFile>()
            val kekCache = HashMap<String, SecretKeySpec>()
            val restoredItems = ArrayList<VideoItem>(targets.size)
            val restoredIds = ArrayList<String>(targets.size)
            val failed = ArrayList<String>()
            var healSalt: ByteArray? = null
            var healIter = LOCK_ITERATIONS
            var healKek: SecretKeySpec? = null
            _cryptoProgress.value = CryptoProgress(folderId, CryptoAction.DECRYPT, 0, targets.size, "")
            var applied = false
            try {
                targets.forEachIndexed { index, original ->
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.DECRYPT, index, targets.size, original.fileName,
                    )
                    try {
                        val done = decryptOneFile(original, password, kekCache, parents)
                        restoredItems += done.item
                        restoredIds += done.item.id
                        if (healSalt == null) {
                            healSalt = done.salt
                            healIter = done.iterations
                            healKek = done.kek
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        failed.add("${original.fileName}（${t.message ?: "解密失败"}）")
                    }
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.DECRYPT, index + 1, targets.size, original.fileName,
                    )
                }
                if (restoredItems.isNotEmpty()) applyVideoItems(restoredItems)
                applied = true
            } finally {
                _cryptoProgress.value = null
                // 取消 / 异常时也把已还原的条目落盘（否则密文已删、清单还指向旧密文）
                if (!applied && restoredItems.isNotEmpty()) {
                    withContext(NonCancellable) { applyVideoItems(restoredItems) }
                }
                EncryptionSession.unregisterAll(restoredIds)
                _unlockedVideoIds.value = _unlockedVideoIds.value - restoredIds.toSet()
            }

            val hs = healSalt
            val hk = healKek
            if (hs != null && hk != null) healFolderLock(folderId, hs, healIter, hk)
            CryptoResult.Decrypted(restoredIds.size, failed)
        }
    }

    // ------------------------------------------------------------ 加密内部实现

    private suspend fun findVideo(videoId: String): VideoItem? = mutex.withLock {
        _folders.value.asSequence().flatMap { it.videos.asSequence() }
            .firstOrNull { it.id == videoId }
    }

    private suspend fun findFolder(folderId: String): VideoFolder? = mutex.withLock {
        _folders.value.firstOrNull { it.id == folderId }
    }

    /**
     * 取列表加密用的 (salt, iterations, KEK)：从 [FileLock.kekEnvelope] 用设备主密钥
     * 解出 KEK，因此加密文件不需要用户输入密码。[salt] 与 folderLock.salt 一致，
     * 之后解锁 / 解除加密时用密码 + 这个 salt 重新派生同一个 KEK 解开文件密钥。
     *
     * 老版本（无 kekEnvelope）或换机导致设备密钥失效时返回 null；此时只要用户输入一次
     * 正确密码解锁任意文件，[healFolderLock] 会重新包裹并自愈。
     */
    private fun folderEncryptKey(folder: VideoFolder): FolderKey? {
        val lock = folder.folderLock ?: return null
        val envelope = lock.kekEnvelope ?: return null
        val kek = DeviceKeyStore.unwrap(envelope) ?: return null
        val salt = runCatching { Base64.getDecoder().decode(lock.salt) }.getOrNull() ?: return null
        return FolderKey(salt, kek, lock.iterations)
    }

    private data class FolderKey(val salt: ByteArray, val kek: SecretKeySpec, val iterations: Int)

    private fun cacheKey(salt: ByteArray, iterations: Int): String =
        "${Base64.getEncoder().encodeToString(salt)}:$iterations"

    /** 读取密文文件头（只读很小一段）；不是 QYENC003 容器或读取失败返回 null。 */
    private fun readCipherHeader(uriString: String): PlaylistCrypto.Header? = runCatching {
        context.contentResolver.openInputStream(Uri.parse(uriString))?.use { input ->
            PlaylistCrypto.readHeader(input)
        }
    }.getOrNull()

    /** 用密码解出文件头里包裹的文件密钥；同一 (salt, iterations) 复用派生出的 KEK。 */
    private fun resolveFileKey(
        header: PlaylistCrypto.Header,
        password: String,
        kekCache: MutableMap<String, SecretKeySpec>,
    ): SecretKeySpec? {
        val key = cacheKey(header.salt, header.iterations)
        val kek = kekCache.getOrPut(key) {
            PlaylistCrypto.deriveKek(password.toCharArray(), header.salt, header.iterations)
        }
        return PlaylistCrypto.unwrapFileKey(header, kek)
    }

    /** 用密文里的元数据补全条目（重装后恢复原名 / 路径 / 时长分辨率）。 */
    private fun VideoItem.withCipherMeta(meta: CipherMeta): VideoItem = copy(
        fileName = meta.fileName.takeIf { it.isNotBlank() } ?: fileName,
        relPath = meta.relPath.takeIf { it.isNotBlank() } ?: relPath,
        size = meta.size.takeIf { it > 0L } ?: size,
        modified = meta.modified.takeIf { it > 0L } ?: modified,
        durationMs = meta.durationMs.takeIf { it > 0L } ?: durationMs,
        width = meta.width.takeIf { it > 0 } ?: width,
        height = meta.height.takeIf { it > 0 } ?: height,
    )

    /**
     * 自愈列表密码信息与设备密钥包裹：
     * - 重装 / 换机后列表没有 folderLock，但用户输入正确密码解开了自描述密文 —— 用这次
     *   派生出的盐与 KEK 重建 folderLock，之后又能免密加密新文件；
     * - folderLock 还在但 kekEnvelope 失效（设备密钥库重建 / 换机）—— 用刚校验过的 KEK
     *   重新包一份，加密免密继续可用；
     * - 盐值不同（例如用户重新设了列表密码后再解旧文件）则不覆盖。
     */
    private suspend fun healFolderLock(
        folderId: String,
        salt: ByteArray,
        iterations: Int,
        kek: SecretKeySpec,
    ) {
        val folder = findFolder(folderId) ?: return
        val current = folder.folderLock
        val saltB64 = Base64.getEncoder().encodeToString(salt)
        val updatedLock: FileLock? = when {
            current == null -> FileLock(
                salt = saltB64,
                wrappedKey = PlaylistCrypto.makePasswordCheck(kek),
                iterations = iterations,
                kekEnvelope = DeviceKeyStore.wrap(kek.encoded),
            )
            current.salt == saltB64 && current.iterations == iterations -> {
                if (current.kekEnvelope != null && DeviceKeyStore.unwrap(current.kekEnvelope) != null) {
                    null
                } else {
                    DeviceKeyStore.wrap(kek.encoded)?.let { current.copy(kekEnvelope = it) }
                }
            }
            else -> null
        }
        if (updatedLock != null && updatedLock != current) {
            mutate { list ->
                list.map { item -> if (item.id == folderId) item.copy(folderLock = updatedLock) else item }
            }
        }
    }

    /** 把单个条目写回清单（明文落盘，清单里本来就只有文件级元数据）。 */
    private suspend fun applyVideoItem(updated: VideoItem) {
        mutate { list ->
            list.map { folder ->
                if (folder.id != updated.folderId) {
                    folder
                } else {
                    folder.copy(
                        videos = folder.videos.map { if (it.id == updated.id) updated else it },
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
        }
    }

    /** 批量写回多个条目：整份清单一共只落盘一次，批量解密时不再每文件写一次。 */
    private suspend fun applyVideoItems(updated: List<VideoItem>) {
        if (updated.isEmpty()) return
        val byId = updated.associateBy { it.id }
        mutate { list ->
            list.map { folder ->
                if (folder.videos.none { it.id in byId }) {
                    folder
                } else {
                    folder.copy(
                        videos = folder.videos.map { byId[it.id] ?: it },
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
        }
    }

    /**
     * 加密一个文件（不改清单，返回带新密文 uri 的条目）。
     * 时长 / 分辨率趁明文还在时补齐 —— 加密后 MediaMetadataRetriever 读不了密文。
     * 每个文件生成独立随机 fileKey 与 fileId，fileKey 用列表 KEK 包裹后写进密文头部。
     */
    private suspend fun encryptOneFile(
        original: VideoItem,
        folderKey: FolderKey,
        parents: MutableMap<String, DocumentFile>,
    ): VideoItem {
        var video = original
        if (video.durationMs <= 0L) {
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
        val fileKey = PlaylistCrypto.newFileKey()
        val fileId = PlaylistCrypto.newFileId()
        val wrapped = PlaylistCrypto.wrapFileKey(
            kek = folderKey.kek,
            fileKey = fileKey,
            salt = folderKey.salt,
            iterations = folderKey.iterations,
            fileId = fileId,
        )
        val meta = CipherMeta(
            fileName = video.fileName,
            relPath = video.relPath,
            size = video.size,
            modified = video.modified,
            durationMs = video.durationMs,
            width = video.width,
            height = video.height,
        )
        val encrypted = encryptVideoFile(video, folderKey, fileKey, fileId, wrapped, meta, parents)
        EncryptionSession.register(video.id, fileKey)
        return encrypted
    }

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
        val name = ".${UUID.randomUUID().toString().replace("-", "")}$CIPHER_SUFFIX"
        return parent.createFile(CIPHER_MIME, name)
            ?: throw IllegalStateException("无法创建加密文件（可能缺少写权限）")
    }

    private fun deleteDoc(uri: String): Boolean =
        runCatching { DocumentFile.fromSingleUri(context, Uri.parse(uri))?.delete() == true }
            .getOrDefault(false)

    private fun encryptVideoFile(
        video: VideoItem,
        folderKey: FolderKey,
        fileKey: SecretKeySpec,
        fileId: ByteArray,
        wrappedKey: ByteArray,
        meta: CipherMeta,
        parents: MutableMap<String, DocumentFile>,
    ): VideoItem {
        if (video.encrypted) return video
        val parent = parentDirOf(video.folderId, video.relPath.ifBlank { video.fileName }, parents)
        var newDoc: DocumentFile? = null
        try {
            val doc = createHiddenDoc(parent)
            newDoc = doc
            val input = context.contentResolver.openInputStream(Uri.parse(video.uri))
                ?: throw FileNotFoundException("无法读取原文件")
            input.buffered(IO_BUFFER).use { source ->
                val out = context.contentResolver.openOutputStream(doc.uri, "wt")
                    ?: throw IllegalStateException("无法写入加密文件")
                out.buffered(IO_BUFFER).use { target ->
                    PlaylistCrypto.encryptStream(
                        input = source,
                        output = target,
                        fileKey = fileKey,
                        salt = folderKey.salt,
                        iterations = folderKey.iterations,
                        fileId = fileId,
                        wrappedKey = wrappedKey,
                        meta = meta,
                    )
                }
            }
            // 密文完整写好后才删原文件；删不掉则整体回滚，避免留下孤儿密文
            if (!deleteDoc(video.uri)) {
                throw IllegalStateException("无法删除原文件（缺少写权限）")
            }
            return video.copy(
                uri = doc.uri.toString(),
                encrypted = true,
            )
        } catch (t: Throwable) {
            runCatching { newDoc?.delete() }
            throw t
        }
    }

    private data class DecryptedFile(
        val item: VideoItem,
        val salt: ByteArray,
        val iterations: Int,
        val kek: SecretKeySpec,
    )

    /**
     * 解除一个文件的加密（不改清单）。一次打开密文流完成：读头 → 校验密码解 fileKey →
     * 解开元数据 → 64KB 缓冲解密正文 → 写明文 → 删密文。
     *
     * 失败时抛出带中文原因的异常（密码错误 / 已损坏 / 缺少权限等），由调用方决定是否继续。
     */
    private fun decryptOneFile(
        video: VideoItem,
        password: String,
        kekCache: MutableMap<String, SecretKeySpec>,
        parents: MutableMap<String, DocumentFile>,
    ): DecryptedFile {
        val input = context.contentResolver.openInputStream(Uri.parse(video.uri))
            ?: throw FileNotFoundException("无法读取加密文件")
        input.buffered(IO_BUFFER).use { stream ->
            val header = PlaylistCrypto.readHeader(stream)
                ?: throw IllegalStateException("不是有效的轻影加密文件")
            val cacheKey = cacheKey(header.salt, header.iterations)
            val kek = kekCache.getOrPut(cacheKey) {
                PlaylistCrypto.deriveKek(password.toCharArray(), header.salt, header.iterations)
            }
            val fileKey = PlaylistCrypto.unwrapFileKey(header, kek)
                ?: throw IllegalArgumentException("密码错误")
            val meta = PlaylistCrypto.decryptMeta(header, fileKey)
                ?: throw IllegalStateException("加密文件已损坏")
            val iv = PlaylistCrypto.bodyIvOf(meta)
                ?: throw IllegalStateException("加密文件已损坏")

            val targetName = meta.fileName.ifBlank { video.fileName }
            val targetRel = meta.relPath.ifBlank { video.relPath.ifBlank { targetName } }
            val parent = parentDirOf(video.folderId, targetRel, parents)
            val doc = parent.createFile(mimeFor(targetName), targetName)
                ?: throw IllegalStateException("无法还原文件（可能缺少写权限）")
            try {
                val out = context.contentResolver.openOutputStream(doc.uri, "wt")
                    ?: throw IllegalStateException("无法写入还原文件")
                out.buffered(IO_BUFFER).use { plain ->
                    PlaylistCrypto.decryptBody(stream, plain, fileKey, iv)
                }
                if (!deleteDoc(video.uri)) {
                    throw IllegalStateException("无法删除加密文件")
                }
                val actualName = doc.name ?: targetName
                val dir = targetRel.substringBeforeLast('/', "")
                val newRel = if (dir.isEmpty()) actualName else "$dir/$actualName"
                return DecryptedFile(
                    item = video.copy(
                        uri = doc.uri.toString(),
                        fileName = actualName,
                        relPath = newRel,
                        size = meta.size.takeIf { it > 0L } ?: video.size,
                        modified = meta.modified.takeIf { it > 0L } ?: video.modified,
                        durationMs = meta.durationMs.takeIf { it > 0L } ?: video.durationMs,
                        width = meta.width.takeIf { it > 0 } ?: video.width,
                        height = meta.height.takeIf { it > 0 } ?: video.height,
                        encrypted = false,
                    ),
                    salt = header.salt,
                    iterations = header.iterations,
                    kek = kek,
                )
            } catch (t: Throwable) {
                runCatching { doc.delete() }
                throw t
            }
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

    /** 串行化所有对清单的写入：改内存快照 → 落盘。清单始终明文。 */
    private suspend fun mutate(transform: (List<VideoFolder>) -> List<VideoFolder>) {
        mutex.withLock {
            val next = transform(_folders.value)
            _folders.value = next
            store.saveFolders(next)
        }
    }

    companion object {
        /** 每批探测这么多视频就落一次盘，进度可见、又不至于频繁写文件。 */
        private const val PROBE_BATCH = 24

        /** 进度写盘防抖：快速拖动进度条时不会疯狂写库。 */
        private const val PROGRESS_DEBOUNCE_MS = 800L

        /** PBKDF2 迭代次数：与同系列一致，兼顾老设备解锁速度与暴力破解成本。 */
        private const val LOCK_ITERATIONS = 120_000

        /** 密文文件后缀（隐藏随机名 `.xxx.venc`）。 */
        private const val CIPHER_SUFFIX = ".venc"

        /** 自描述密文被重新扫描发现、但还没输入密码解锁时的占位文件名。 */
        private const val PLACEHOLDER_CIPHER_NAME = "加密视频（待解锁）"

        /** 创建隐藏密文用的 MIME（不引导系统按媒体类型索引）。 */
        private const val CIPHER_MIME = "application/octet-stream"

        /** 文件流缓冲：减少经 SAF 的细碎读写（加密 / 解密 / 读头都走它）。 */
        private const val IO_BUFFER = 256 * 1024

        /** 当前加密架构代号（对应 QYENC003）；低于它的存量数据启动时一次性重置。 */
        private const val CRYPTO_REVISION = 3
    }
}
