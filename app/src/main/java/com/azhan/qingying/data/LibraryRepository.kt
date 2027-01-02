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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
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
    /** 锁定列表完成：新加密了 [newlyEncrypted] 个，列表现在共有 [totalEncrypted] 个加密文件。 */
    data class Locked(
        val newlyEncrypted: Int,
        val failed: List<String>,
        val totalEncrypted: Int,
    ) : CryptoResult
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
    private val sidecarJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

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
            _folders.value = store.folders.first()
            _progress.value = store.progress.first()
            _prefs.value = store.prefs.first()
        }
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
     * 分组里还有加密文件时必须先解除加密或删除它们 —— 否则密文留在手机上、
     * 包裹密钥的 lock 记录却随分组一起消失，这些文件就永远解不开了。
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
        val docName = runCatching { document?.name }.getOrNull()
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
                cleanupSidecar(video)
                removeFromLibrary(video)
                return@withContext DeleteResult.Deleted(video.title, fileMissing = true)
            }
            return@withContext DeleteResult.Failed(
                deleteError ?: "系统拒绝删除这个文件（可能被其他 App 占用或只读）",
            )
        }

        if (video.encrypted) cleanupSidecar(video, docName)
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
     * 扫描并覆盖该目录的视频清单。
     *
     * 重扫的三条不变量（加密后重扫既不能多出文件，也**绝不能丢掉加密条目**）：
     * - 明文视频来自 [VideoScanner]，保留已有 `durationMs` / `width` / `height`；
     * - 加密条目（隐藏 `.venc` 扫描器看不见）**全部保留**，绝不靠 `exists()` 之类的
     *   试探性检查去删除它们 —— 提供方对隐藏文件报不存在时会把包裹密钥的 lock
     *   一起删掉，密文就永远解不开了（v1.15.0 的真实事故）；外部删掉的密文要清理
     *   由用户在列表里删除该条目，或直接删除密文后自行移除记录；
     * - 隐藏的 `.venc.meta` sidecar 是清单丢失时的恢复来源：密文长度与记录一致才认领，
     *   清单里已有的条目始终优先；老条目没有 sidecar 的会在扫描时补写一份；
     * - 按 id / uri 去重并排除任何命中的密文 uri，保证重扫后条目数与磁盘精确一致。
     */
    private suspend fun scanInto(folderId: String, treeUri: Uri): Int {
        val scan = scanner.scan(treeUri)
        val previous = mutex.withLock {
            _folders.value.firstOrNull { it.id == folderId }?.videos.orEmpty()
        }
        val previousEncrypted = previous.filter { it.encrypted }
        val previousEncryptedIds = previousEncrypted.map { it.id }.toSet()
        val previousEncryptedUris = previousEncrypted.map { it.uri }.toSet()
        val byId = previous.associateBy { it.id }
        val byUri = previous.associateBy { it.uri }
        val now = System.currentTimeMillis()

        val hiddenCiphers = scan.hidden.filter { it.name.endsWith(CIPHER_SUFFIX) }
        val hiddenMetas = scan.hidden.filter { it.name.endsWith(SIDECAR_META_SUFFIX) }
        val cipherByRel = hiddenCiphers.associateBy { it.relPath }
        val cipherByUri = hiddenCiphers.associateBy { it.uri.toString() }
        val metaRelPaths = hiddenMetas.map { it.relPath }.toSet()

        // 1) 从 sidecar 恢复清单里已经丢失的加密条目。密文长度必须与写入时一致，
        //    避免把中途崩溃留下的半截密文认领成完整文件。
        val recovered = ArrayList<VideoItem>()
        for (meta in hiddenMetas) {
            val cipherRel = meta.relPath.removeSuffix(SIDECAR_META_EXTRA_SUFFIX)
            val cipher = cipherByRel[cipherRel] ?: continue
            val sidecar = parseSidecar(meta.uri) ?: continue
            val cipherSize = if (cipher.size > 0L) cipher.size else sizeOfUri(cipher.uri)
            if (sidecar.cipherSize <= 0L || cipherSize != sidecar.cipherSize) continue
            if (sidecar.id in previousEncryptedIds) continue
            if (cipher.uri.toString() in previousEncryptedUris) continue
            recovered += VideoItem(
                id = sidecar.id,
                uri = cipher.uri.toString(),
                folderId = folderId,
                fileName = sidecar.fileName,
                relPath = sidecar.relPath.ifBlank { sidecar.fileName },
                size = sidecar.size,
                modified = sidecar.modified,
                durationMs = sidecar.durationMs,
                width = sidecar.width,
                height = sidecar.height,
                encrypted = true,
                lock = sidecar.lock,
            )
        }

        // 2) 加密条目全部保留：清单原有条目优先，其次才是 sidecar 恢复出来的条目。
        val encryptedFinal = LinkedHashMap<String, VideoItem>()
        for (entry in previousEncrypted) encryptedFinal[entry.id] = entry
        val finalUris = encryptedFinal.values.map { it.uri }.toMutableSet()
        for (item in recovered) {
            if (encryptedFinal.containsKey(item.id)) continue
            if (!finalUris.add(item.uri)) continue
            encryptedFinal[item.id] = item
        }

        // 3) 明文扫描：排除已登记的密文 uri 与被加密条目占用的原始 id
        //    （崩溃后残留的同名明文由第 4 步按密文校验结果清理）。
        val scanned = scan.videos.mapNotNull { item ->
            val uri = item.uri.toString()
            if (uri in previousEncryptedUris) return@mapNotNull null
            if (uri in encryptedFinal.keys) return@mapNotNull null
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
        val seenIds = HashSet<String>()
        val seenUris = HashSet<String>()
        val videos = (scanned + encryptedFinal.values)
            .filter { seenIds.add(it.id) && seenUris.add(it.uri) }
            .sortedWith(compareBy(NaturalOrder) { it.relPath })

        // 4) 补完崩溃残留：加密流程是 写密文 → 写 sidecar → 删明文 → 写清单。
        //    如果 sidecar 校验通过 但 清单还没更新，原明文会作为第二条被扫到：
        //    以校验通过的加密条目为准，把这个同名明文删掉，避免明文暴露。
        if (recovered.isNotEmpty()) {
            val adoptedById = recovered
                .filter { encryptedFinal[it.id]?.uri == it.uri }
                .associateBy { it.id }
            for (plain in scan.videos) {
                val uri = plain.uri.toString()
                if (uri in adoptedById) deleteDoc(uri)
            }
        }

        // 5) 给老条目补写 sidecar：升级前的加密文件只有清单里才有 lock，
        //    补一份隐藏备份后，以后即使清单丢了也能恢复。
        if (hiddenCiphers.isNotEmpty()) {
            val parents = HashMap<String, DocumentFile>()
            for (entry in encryptedFinal.values) {
                val cipher = cipherByUri[entry.uri] ?: continue
                if (cipher.relPath + SIDECAR_META_EXTRA_SUFFIX in metaRelPaths) continue
                val lock = entry.lock ?: continue
                runCatching {
                    val parent = parentDirOf(
                        treeUri.toString(),
                        entry.relPath.ifBlank { entry.fileName },
                        parents,
                    )
                    val cipherSize = if (cipher.size > 0L) cipher.size else sizeOfUri(cipher.uri)
                    if (cipherSize > 0L) writeSidecar(parent, cipher.name, entry, lock, cipherSize)
                }
            }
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

    // ------------------------------------------------------------ 文件加密（每个视频独立）

    /**
     * 设置列表锁定密码（列表还没设过密码时调用）。
     *
     * 密码经 PBKDF2 派生 KEK，只保存：随机盐、被 KEK 包裹的验证密钥（校验密码用）、
     * 以及被设备主密钥包裹的 KEK（[FileLock.kekEnvelope]，供加密免密取用）。
     * 密码本身不落盘、无法找回。之后加密 / 解锁 / 解除加密都用这一个列表密码。
     */
    suspend fun setFolderPassword(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        if (folder.folderLock != null) return CryptoResult.Failed("这个列表已经设置过锁定密码")
        if (password.length < 4) return CryptoResult.Failed("密码至少需要 4 位")

        return withContext(Dispatchers.IO) {
            val salt = PlaylistCrypto.newSalt()
            val kek = PlaylistCrypto.deriveKek(password.toCharArray(), salt, LOCK_ITERATIONS)
            val envelope = DeviceKeyStore.wrap(kek.encoded)
                ?: return@withContext CryptoResult.Failed("无法使用设备密钥库保存密钥，请稍后重试")
            val lock = FileLock(
                salt = Base64.getEncoder().encodeToString(salt),
                wrappedKey = PlaylistCrypto.wrapKeyWith(kek, PlaylistCrypto.newFileKey()),
                iterations = LOCK_ITERATIONS,
                kekEnvelope = envelope,
            )
            mutate { list ->
                list.map { if (it.id == folderId) it.copy(folderLock = lock) else it }
            }
            CryptoResult.PasswordSet
        }
    }

    /**
     * 输入密码解锁一个旧版（列表级）加密分组，并把它迁移成文件级结构。
     * 旧格式所有文件共用一把 key：迁移时把分组的 lock 原样拆给每个加密文件，
     * 磁盘上的密文不需要动，之后就能按文件单独解锁 / 解除加密 / 删除。
     */
    suspend fun unlockFolder(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        if (!folder.encrypted) return CryptoResult.Failed("这个列表没有处于旧版加密锁定状态")
        val legacyLock = folder.lock ?: return CryptoResult.Failed("加密信息已损坏")

        return withContext(Dispatchers.IO) {
            var sessionKey: SecretKeySpec? = null
            val migrated: List<VideoItem> = if (folder.videos.isNotEmpty()) {
                // 旧「解锁态」残留：清单已是明文，直接迁移结构，不需要密码
                folder.videos.map { if (it.encrypted) it.copy(lock = legacyLock) else it }
            } else {
                val payload = folder.encryptedVideos
                    ?: return@withContext CryptoResult.Failed("加密数据缺失")
                val key = unwrapLockKey(legacyLock, password)
                    ?: return@withContext CryptoResult.Failed("密码错误")
                val videos = PlaylistCrypto.openVideos(payload, key)
                    ?: return@withContext CryptoResult.Failed("解密失败，加密数据可能已损坏")
                sessionKey = key
                videos.map { if (it.encrypted) it.copy(lock = legacyLock) else it }
            }

            val encryptedIds = migrated.filter { it.encrypted }.map { it.id }
            // 旧密码沿用为列表锁定密码：仅在密码已校验通过时补设备密钥包裹的 KEK，
            // 这样迁移后加密新文件同样免密（kekEnvelope 必须与密码派生的 KEK 严格一致）
            val migratedFolderLock = if (sessionKey != null) {
                val legacyKek = PlaylistCrypto.deriveKek(
                    password.toCharArray(),
                    Base64.getDecoder().decode(legacyLock.salt),
                    legacyLock.iterations,
                )
                legacyLock.copy(kekEnvelope = DeviceKeyStore.wrap(legacyKek.encoded))
            } else {
                legacyLock
            }
            mutex.withLock {
                val next = _folders.value.map { item ->
                    if (item.id == folderId) {
                        item.copy(
                            videos = migrated,
                            folderLock = migratedFolderLock,
                            encrypted = false,
                            lock = null,
                            encryptedVideos = null,
                            encryptedCount = 0,
                            updatedAt = System.currentTimeMillis(),
                        )
                    } else {
                        item
                    }
                }
                _folders.value = next
                store.saveFolders(next)
            }
            sessionKey?.let { key ->
                encryptedIds.forEach { EncryptionSession.register(it, key) }
                _unlockedVideoIds.value = _unlockedVideoIds.value + encryptedIds.toSet()
            }
            CryptoResult.Unlocked(migrated.count { it.encrypted })
        }
    }

    /**
     * 加密单个视频：改写成隐藏的随机名 `.venc` 密文文件并删除原明文。
     * 直接使用所属列表的锁定密码（从 [FileLock.kekEnvelope] 解出 KEK），**不需要再输入密码**；
     * 列表还没设过密码时请先调用 [setFolderPassword]。
     * 文件本身获得独立的 fileKey（用 KEK 包裹后存在条目上），
     * 所以单文件的锁定、删除依然互不影响。
     */
    suspend fun encryptVideo(videoId: String): CryptoResult {
        val video = findVideo(videoId)
            ?: return CryptoResult.Failed("这个视频已经不在列表里了")
        if (video.encrypted) return CryptoResult.Failed("这个文件已经加密了")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(video.folderId)
            val folder = findFolder(video.folderId)
                ?: return@withContext CryptoResult.Failed("目录不存在")
            val (salt, kek) = folderEncryptKey(folder)
                ?: return@withContext CryptoResult.Failed("请先设置列表锁定密码，或重新添加该目录以刷新设备密钥")

            val encrypted = try {
                _cryptoProgress.value = CryptoProgress(video.folderId, CryptoAction.ENCRYPT, 0, 1, video.fileName)
                encryptOneFile(video, kek, salt, HashMap())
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
     * 直接使用列表的锁定密码（从 [FileLock.kekEnvelope] 解出 KEK），**不需要再输入密码**；
     * 每把文件密钥用它快速包裹（各文件独立，之后可单独锁定 / 删除）。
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
            val (salt, kek) = folderEncryptKey(folder)
                ?: return@withContext CryptoResult.Failed("请先设置列表锁定密码，或重新添加该目录以刷新设备密钥")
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
                        val encrypted = encryptOneFile(original, kek, salt, parents)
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
     * 一键锁定列表：不管列表里的文件当前是否已经加密，都把整个列表置为锁定状态。
     * - 还没加密的视频：用列表密码（免密）逐个加密成密文；
     * - 已加密的视频：清掉本会话的解锁密钥，重新变回「已锁定」。
     * 只要列表设过密码就能用，不需要再输入密码。
     */
    suspend fun lockList(folderId: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        if (folder.folderLock == null) return CryptoResult.Failed("请先设置密码")
        val plainCount = folder.videos.count { !it.encrypted }
        var newlyEncrypted = 0
        var failed: List<String> = emptyList()
        if (plainCount > 0) {
            when (val result = encryptFolder(folderId)) {
                is CryptoResult.Encrypted -> {
                    newlyEncrypted = result.count
                    failed = result.failed
                }
                is CryptoResult.Failed -> return result
                else -> Unit
            }
        }
        lockFolder(folderId)
        val totalEncrypted = mutex.withLock {
            _folders.value.firstOrNull { it.id == folderId }?.encryptedVideoCount ?: 0
        }
        return CryptoResult.Locked(newlyEncrypted, failed, totalEncrypted)
    }

    /**
     * 解锁单个加密视频：输入这个文件自己的密码，把 fileKey 放进内存会话。
     * 不改动磁盘上的密文；其他文件的锁定状态不受影响。
     */
    suspend fun unlockVideo(videoId: String, password: String): CryptoResult {
        val video = findVideo(videoId)
            ?: return CryptoResult.Failed("这个视频已经不在列表里了")
        if (!video.encrypted) return CryptoResult.Failed("这个文件没有加密")
        if (video.id in _unlockedVideoIds.value) return CryptoResult.Unlocked(1)

        val lock = video.lock ?: return CryptoResult.Failed("加密信息已损坏")
        val key = withContext(Dispatchers.IO) { unwrapLockKey(lock, password) }
            ?: return CryptoResult.Failed("列表锁定密码错误")

        EncryptionSession.register(video.id, key)
        _unlockedVideoIds.value = _unlockedVideoIds.value + video.id
        return CryptoResult.Unlocked(1)
    }

    /** 锁定单个文件：清掉内存里这把密钥，播放立即失效（密文文件不动）。 */
    suspend fun lockVideo(videoId: String) {
        EncryptionSession.unregister(videoId)
        _unlockedVideoIds.value = _unlockedVideoIds.value - videoId
    }

    /** 锁定整个列表：清掉该分组所有已解锁文件的密钥。 */
    suspend fun lockFolder(folderId: String) {
        val ids = mutex.withLock {
            _folders.value.firstOrNull { it.id == folderId }
                ?.videos.orEmpty().filter { it.encrypted }.map { it.id }
        }
        EncryptionSession.unregisterAll(ids)
        _unlockedVideoIds.value = _unlockedVideoIds.value - ids.toSet()
    }

    /**
     * 解除单个文件的加密：输入这个文件的密码，把密文还原成原文件名、原子目录的明文，
     * 并删除密文文件。其他文件不受影响。
     */
    suspend fun decryptVideo(videoId: String, password: String): CryptoResult {
        val video = findVideo(videoId)
            ?: return CryptoResult.Failed("这个视频已经不在列表里了")
        if (!video.encrypted) return CryptoResult.Failed("这个文件没有加密")
        val lock = video.lock ?: return CryptoResult.Failed("加密信息已损坏")
        val key = withContext(Dispatchers.IO) { unwrapLockKey(lock, password) }
            ?: return CryptoResult.Failed("列表锁定密码错误")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(video.folderId)
            _cryptoProgress.value = CryptoProgress(video.folderId, CryptoAction.DECRYPT, 0, 1, video.fileName)
            val restored = try {
                decryptOneFile(video, key, HashMap())
            } finally {
                _cryptoProgress.value = null
            }
            applyVideoItem(restored)
            EncryptionSession.unregister(videoId)
            _unlockedVideoIds.value = _unlockedVideoIds.value - videoId
            CryptoResult.Decrypted(1, emptyList())
        }
    }

    /**
     * 解除整个列表的加密：把所有加密视频逐个还原成明文。
     * 密码不匹配的文件（该分组里曾单独设过不同密码）会留在失败列表里，保持加密。
     */
    suspend fun decryptFolder(folderId: String, password: String): CryptoResult {
        val folder = mutex.withLock { _folders.value.firstOrNull { it.id == folderId } }
            ?: return CryptoResult.Failed("目录不存在")
        val targets = folder.videos.filter { it.encrypted }
        if (targets.isEmpty()) return CryptoResult.Failed("列表里没有已加密的视频")

        return withContext(Dispatchers.IO) {
            ensureTreeWritable(folderId)
            val parents = HashMap<String, DocumentFile>()
            val restoredIds = ArrayList<String>(targets.size)
            val failed = ArrayList<String>()
            // 同一把密码 + 同一个 salt 只做一次 PBKDF2：批量加密的文件共享 salt，
            // 单独加密过的文件各有自己的 salt，按 salt 缓存派生结果
            val kekCache = HashMap<String, SecretKeySpec>()
            _cryptoProgress.value = CryptoProgress(folderId, CryptoAction.DECRYPT, 0, targets.size, "")
            try {
                targets.forEachIndexed { index, original ->
                    _cryptoProgress.value = CryptoProgress(
                        folderId, CryptoAction.DECRYPT, index, targets.size, original.fileName,
                    )
                    try {
                        val lock = original.lock
                        if (lock == null) {
                            failed.add("${original.fileName}（加密信息已损坏）")
                        } else {
                            val kek = kekCache.getOrPut(lock.salt) {
                                PlaylistCrypto.deriveKek(
                                    password.toCharArray(),
                                    Base64.getDecoder().decode(lock.salt),
                                    lock.iterations,
                                )
                            }
                            val key = PlaylistCrypto.unwrapKeyWith(kek, lock.wrappedKey)
                            if (key == null) {
                                failed.add("${original.fileName}（列表密码错误）")
                            } else {
                                val restored = decryptOneFile(original, key, parents)
                                applyVideoItem(restored)
                                restoredIds += restored.id
                            }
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
            } finally {
                _cryptoProgress.value = null
            }

            EncryptionSession.unregisterAll(restoredIds)
            _unlockedVideoIds.value = _unlockedVideoIds.value - restoredIds.toSet()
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
     * 取列表加密用的 (salt, KEK)：从 [FileLock.kekEnvelope] 用设备主密钥解出 KEK，
     * 因此加密文件不需要用户输入密码。[salt] 与 folderLock.salt 一致，
     * 之后解锁 / 解除加密时用密码 + 这个 salt 重新派生同一个 KEK 解开文件密钥。
     *
     * 老版本（无 kekEnvelope）或换机导致设备密钥失效时返回 null。
     */
    private fun folderEncryptKey(folder: VideoFolder): Pair<ByteArray, SecretKeySpec>? {
        val lock = folder.folderLock ?: return null
        val envelope = lock.kekEnvelope ?: return null
        val kek = DeviceKeyStore.unwrap(envelope) ?: return null
        val salt = runCatching { Base64.getDecoder().decode(lock.salt) }.getOrNull() ?: return null
        return salt to kek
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

    /**
     * 加密一个文件（不改清单，返回带 lock 的新条目）。
     * 时长 / 分辨率趁明文还在时补齐 —— 加密后 MediaMetadataRetriever 读不了密文。
     * [kek] 必须是用 [salt] + 密码派生的（解锁时会按 lock.salt 重新派生同一个 KEK）；
     * 每把文件密钥独立随机，再用 [kek] 快速包裹（GCM，不需要重新跑 PBKDF2）。
     */
    private suspend fun encryptOneFile(
        original: VideoItem,
        kek: SecretKeySpec,
        salt: ByteArray,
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
        val wrapped = PlaylistCrypto.wrapKeyWith(kek, fileKey)
        val lock = FileLock(
            salt = Base64.getEncoder().encodeToString(salt),
            wrappedKey = wrapped,
            iterations = LOCK_ITERATIONS,
        )
        val encrypted = encryptVideoFile(video, fileKey, lock, parents)
        EncryptionSession.register(video.id, fileKey)
        return encrypted
    }

    /** 解密一个文件（不改清单，返回还原后的条目）。 */
    private fun decryptOneFile(
        video: VideoItem,
        key: SecretKeySpec,
        parents: MutableMap<String, DocumentFile>,
    ): VideoItem = decryptVideoFile(video, key, parents)

    private fun unwrapLockKey(lock: FileLock, password: String): SecretKeySpec? = runCatching {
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
        val name = ".${UUID.randomUUID().toString().replace("-", "")}$CIPHER_SUFFIX"
        return parent.createFile(SIDECAR_MIME, name)
            ?: throw IllegalStateException("无法创建加密文件（可能缺少写权限）")
    }

    private fun deleteDoc(uri: String): Boolean =
        runCatching { DocumentFile.fromSingleUri(context, Uri.parse(uri))?.delete() == true }
            .getOrDefault(false)

    private fun encryptVideoFile(
        video: VideoItem,
        key: SecretKeySpec,
        lock: FileLock,
        parents: MutableMap<String, DocumentFile>,
    ): VideoItem {
        if (video.encrypted) return video
        val parent = parentDirOf(video.folderId, video.relPath, parents)
        var newDoc: DocumentFile? = null
        var cipherName: String? = null
        try {
            newDoc = createHiddenDoc(parent)
            cipherName = newDoc.name
            val input = context.contentResolver.openInputStream(Uri.parse(video.uri))
                ?: throw FileNotFoundException("无法读取原文件")
            input.use { source ->
                val out = context.contentResolver.openOutputStream(newDoc.uri, "wt")
                    ?: throw IllegalStateException("无法写入加密文件")
                out.use { target -> PlaylistCrypto.encryptStream(source, target, key) }
            }
            val encrypted = video.copy(
                uri = newDoc.uri.toString(),
                encrypted = true,
                lock = lock,
            )
            // 防丢备份：在删除明文之前把条目元数据（含被密码包裹的文件密钥）
            // 写成同目录的隐藏 sidecar。即使清单丢失 / 应用数据被清，
            // 重新扫描目录也能恢复条目；写失败不影响加密本身（尽力而为）。
            val actualName = cipherName
            if (actualName != null) {
                val cipherSize = sizeOfUri(newDoc.uri)
                if (cipherSize > 0L) {
                    runCatching { writeSidecar(parent, actualName, encrypted, lock, cipherSize) }
                }
            }
            // 密文完整写好后才删原文件；删不掉则整体回滚，避免留下孤儿密文
            if (!deleteDoc(video.uri)) {
                throw IllegalStateException("无法删除原文件（缺少写权限）")
            }
            return encrypted
        } catch (t: Throwable) {
            runCatching { newDoc?.delete() }
            cipherName?.let { deleteSidecar(parent, it) }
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
        val cipherName = documentNameOf(video.uri)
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
            if (cipherName != null) deleteSidecar(parent, cipherName)
            val actualName = doc.name ?: video.fileName
            val dir = video.relPath.substringBeforeLast('/', "")
            val newRel = if (dir.isEmpty()) actualName else "$dir/$actualName"
            return video.copy(
                uri = doc.uri.toString(),
                fileName = actualName,
                relPath = newRel,
                encrypted = false,
                lock = null,
            )
        } catch (t: Throwable) {
            runCatching { doc.delete() }
            throw t
        }
    }

    // ------------------------------------------------------------ 加密元数据 sidecar

    /**
     * 把加密条目的恢复元数据写成密文同目录的隐藏文件 `<密文名>.meta`。
     * 内容不包含明文视频数据，也与清单里的条目信息一致（lock 仍是密码包裹的）。
     */
    private fun writeSidecar(
        parent: DocumentFile,
        cipherName: String,
        item: VideoItem,
        lock: FileLock,
        cipherSize: Long,
    ) {
        val sidecar = EncryptedSidecar(
            id = item.id,
            fileName = item.fileName,
            relPath = item.relPath,
            size = item.size,
            modified = item.modified,
            durationMs = item.durationMs,
            width = item.width,
            height = item.height,
            lock = lock,
            cipherSize = cipherSize,
        )
        val bytes = sidecarJson
            .encodeToString(EncryptedSidecar.serializer(), sidecar)
            .toByteArray(Charsets.UTF_8)
        val metaName = cipherName + SIDECAR_META_EXTRA_SUFFIX
        val doc = parent.findFile(metaName) ?: parent.createFile(SIDECAR_MIME, metaName) ?: return
        val out = context.contentResolver.openOutputStream(doc.uri, "wt") ?: return
        out.use { it.write(bytes) }
    }

    private fun parseSidecar(uri: Uri): EncryptedSidecar? = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(MAX_SIDECAR_BYTES + 1)
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) break
                off += n
            }
            if (off > MAX_SIDECAR_BYTES) null else buf.copyOf(off)
        } ?: return@runCatching null
        sidecarJson.decodeFromString(EncryptedSidecar.serializer(), String(bytes, Charsets.UTF_8))
    }.getOrNull()

    private fun deleteSidecar(parent: DocumentFile, cipherName: String) {
        runCatching { parent.findFile(cipherName + SIDECAR_META_EXTRA_SUFFIX)?.delete() }
    }

    private fun cleanupSidecar(video: VideoItem, knownCipherName: String? = null) {
        if (!video.encrypted) return
        val cipherName = knownCipherName ?: documentNameOf(video.uri) ?: return
        runCatching {
            val parent = parentDirOf(
                video.folderId,
                video.relPath.ifBlank { video.fileName },
                HashMap(),
            )
            deleteSidecar(parent, cipherName)
        }
    }

    /** 取 document uri 对应的文件名（优先走 DocumentFile，失败时从 uri 末段兜底）。 */
    private fun documentNameOf(uriString: String): String? {
        val uri = Uri.parse(uriString)
        val fromDoc = runCatching { DocumentFile.fromSingleUri(context, uri)?.name }.getOrNull()
        if (!fromDoc.isNullOrBlank()) return fromDoc
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun sizeOfUri(uri: Uri): Long {
        val fromDoc = runCatching { DocumentFile.fromSingleUri(context, uri)?.length() }.getOrNull() ?: 0L
        if (fromDoc > 0L) return fromDoc
        val fromFd = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull() ?: -1L
        if (fromFd > 0L) return fromFd
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()?.takeIf { it > 0L } ?: 0L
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

        /** sidecar 恢复元数据的相对后缀：与密文同目录，名字是 `<密文名>.meta`。 */
        private const val SIDECAR_META_EXTRA_SUFFIX = ".meta"
        private const val SIDECAR_META_SUFFIX = CIPHER_SUFFIX + SIDECAR_META_EXTRA_SUFFIX
        private const val SIDECAR_MIME = "application/octet-stream"
        private const val MAX_SIDECAR_BYTES = 64 * 1024
    }
}
