package com.azhan.qingying.data

import kotlinx.serialization.Serializable

/**
 * 一个视频。所有路径都用 SAF 的 content URI 字符串表示，避免申请任何存储权限。
 *
 * @param id        稳定标识。扫描时等于视频文件的 document uri；加密后仍保留旧 id，
 *                  这样播放进度（继续观看）不会因为文件被加密而失效
 * @param uri       实际播放 / 还原 / 删除用的 document uri。加密后指向隐藏的 `.venc` 密文文件
 * @param folderId  所属目录（= 目录树 uri），用于反查分组
 * @param relPath   原文件相对目录树根的路径，形如 "第一季/01.mp4"；加密后也保持不变，
 *                  还原时按它回到原来的子目录与原文件名
 * @param encrypted 视频文件是否已被 AES-256-CTR 加密
 * @param lock      该文件自己的密钥包裹信息：wrappedKey 是用**所属列表的锁定密码**
 *                  包裹的文件 fileKey（salt / iterations 与列表 folderLock 一致）。
 *                  文件间密钥互相独立，所以单文件锁定、删除互不影响；
 *                  但解锁 / 加密 / 解除加密输入的都是列表的锁定密码
 */
@Serializable
data class VideoItem(
    val id: String,
    val uri: String,
    val folderId: String,
    val fileName: String,
    val relPath: String = "",
    val size: Long = 0L,
    val modified: Long = 0L,
    /** 扫描时不探测，列表展开后在后台补齐；0 表示未知。 */
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val encrypted: Boolean = false,
    val lock: FileLock? = null,
) {
    /** 去掉扩展名的显示名。 */
    val title: String get() = fileName.substringBeforeLast('.').trim().ifBlank { fileName }

    val ext: String get() = fileName.substringAfterLast('.', "").lowercase()

    /** 加密视频没有可直接交给系统取帧的明文 URI，缩略图退化为占位图标。 */
    val thumbnailUri: String get() = if (encrypted) "" else uri

    /**
     * 搜索匹配：按**文件名 / 相对路径**做忽略大小写的子串匹配。
     *
     * 只比对路径就够了 —— `relPath` 形如 "第一季/01.mp4"，末尾就是文件名，
     * 所以「按文件名搜」和「按子目录搜」是同一条规则。
     * 不匹配文件夹名：搜的是**列表里的文件**，不是分组。
     */
    fun matches(query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return relPath.contains(q, ignoreCase = true) || fileName.contains(q, ignoreCase = true)
    }

    /** 形如 "1080P" 的清晰度标签；未知时返回 null。 */
    val qualityLabel: String?
        get() = when {
            height >= 2160 -> "4K"
            height >= 1440 -> "2K"
            height >= 1080 -> "1080P"
            height >= 720 -> "720P"
            height >= 480 -> "480P"
            height > 0 -> "${height}P"
            else -> null
        }
}

/**
 * 加密密码的元数据（列表锁定密码 / 文件密钥包裹共用同一套结构）。
 * 只保存公开的盐值 / 迭代次数与被包裹的密钥，密码本身不落盘，也无法找回。
 *
 * 作为列表的 [VideoFolder.folderLock] 时：
 * - wrappedKey 包裹的是一把随机的「验证密钥」，仅用于校验输入的锁定密码是否正确；
 * - kekEnvelope 是用 [com.azhan.qingying.security.DeviceKeyStore] 设备主密钥包裹的 KEK，
 *   让加密文件可以直接取用 KEK、不必再输一次密码；解密 / 解锁仍走密码派生 KEK。
 *
 * 作为单个文件的 [VideoItem.lock] 时，kekEnvelope 为 null，wrappedKey 包裹该文件的 fileKey。
 */
@Serializable
data class FileLock(
    val salt: String,
    val wrappedKey: String,
    val iterations: Int = 120_000,
    val kekEnvelope: String? = null,
)

/**
 * 一个分组 = 用户添加的一个本地文件夹。列表名就是文件夹名（需求 1）。
 *
 * 加密粒度是**文件级**，但密码是**列表级**的：
 * [folderLock] 是这个列表的锁定密码元数据（salt + 被密码包裹的验证密钥），
 * 列表下所有加密文件都使用同一个锁定密码 —— 单文件加密 / 解锁 / 解除加密时
 * 输入的都是它。每个加密文件仍有自己独立的 fileKey（用锁定密码包裹后存在条目上），
 * 所以单文件锁定、删除依然互不影响。
 *
 * [encrypted] / [lock] / [encryptedVideos] / [encryptedCount] 是**旧版列表级加密**
 * （v1.13.0 之前）的遗留字段：仅用于读取并迁移旧数据，新数据不再写入
 * （解锁旧分组时会转换成文件级结构，见 LibraryRepository）。
 */
@Serializable
data class VideoFolder(
    val id: String,
    val name: String,
    val treeUri: String,
    val addedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val videos: List<VideoItem> = emptyList(),
    /** 这个列表的锁定密码元数据；null 表示还没设置过密码。 */
    val folderLock: FileLock? = null,
    /**
     * 列表本身是否处于锁定状态。
     *
     * 「锁定」是**列表级**开关：「锁定列表」只把列表锁起来（内容隐藏、需密码解锁），
     * 不会去加密文件；「加密」是**文件级**操作（单个文件 / 列表下全部未加密文件）。
     * 两者相互独立：列表没锁也可以有加密文件，列表锁着也可能全是明文文件。
     */
    val locked: Boolean = false,
    /** 旧版遗留：整个分组曾以列表级方式加密（清单还在 encryptedVideos 密文里）。 */
    val encrypted: Boolean = false,
    val lock: FileLock? = null,
    val encryptedVideos: String? = null,
    val encryptedCount: Int = 0,
) {
    val count: Int get() = videos.size

    val totalSize: Long get() = videos.sumOf { it.size }

    val totalDurationMs: Long get() = videos.sumOf { it.durationMs }

    /** 分组里还有多少个加密文件（新旧结构都按条目统计）。 */
    val encryptedVideoCount: Int get() = videos.count { it.encrypted }
}

/**
 * 自描述密文（QYENC002）里用 fileKey 再做一层 AES-GCM 包裹的明文元数据。
 *
 * 密文头部只放公开的安全参数（salt + iterations + wrappedKey），原文件名、
 * 相对路径、时长分辨率等原始信息都放进这里，所以每个密文文件都能独立恢复，
 * 不依赖应用数据库，也不依赖设备密钥库（重装后 keystore 失效也不影响）。
 */
@Serializable
data class CipherMeta(
    val version: Int = 1,
    /** 原明文条目的稳定 id（原文件 uri）；用于恢复后延续播放进度。 */
    val id: String = "",
    val fileName: String = "",
    val relPath: String = "",
    val size: Long = 0L,
    val modified: Long = 0L,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    /** AES-CTR 初始计数器（Base64 编码的 16 字节）。 */
    val ctrIv: String = "",
)

/**
 * 加密随附元数据（sidecar）：旧格式（QYVENC01）时期放在密文旁的隐藏文件 `<密文名>.meta`。
 *
 * 仅用于兼容读取旧格式密文的防丢恢复；新版 QYENC002 密文已自描述（元数据在密文内部），
 * 不再写 sidecar。`lock` 里的 fileKey 仍是被列表密码派生出的 KEK 包裹的。
 */
@Serializable
data class EncryptedSidecar(
    val version: Int = 1,
    /** 原明文条目的稳定 id（原文件 uri）；恢复后播放进度、清单去重都靠它。 */
    val id: String,
    val fileName: String,
    val relPath: String,
    val size: Long = 0L,
    val modified: Long = 0L,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val lock: FileLock,
    /** 写入时密文的字节数：恢复时只有实际长度一致才认，避免认领写到一半的密文。 */
    val cipherSize: Long = 0L,
)

/**
 * 旧版列表级加密的锁定态：清单还在密文里，需要输入密码解锁并迁移成文件级结构。
 */
val VideoFolder.isLegacyLocked: Boolean get() = encrypted && videos.isEmpty()

/** 单个视频的播放进度，用于「继续观看」。 */
@Serializable
data class PlayProgress(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAt: Long = 0L,
) {
    /** 播放比例。时长未知时返回 0。 */
    val fraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    /** 算不算「看过一点」：超过 5 秒且没看完（末尾 15 秒内视为看完）。 */
    val isResumable: Boolean
        get() = positionMs > 5_000L && (durationMs <= 0L || positionMs < durationMs - 15_000L)
}

/** 倒计时到点后的动作。 */
enum class SleepAction { PAUSE, EXIT }

/** 倒计时模式。 */
enum class SleepMode { OFF, COUNTDOWN, END_OF_VIDEO }

/** 应用偏好。 */
@Serializable
data class AppPrefs(
    /**
     * 外壳（列表 / 设置页）是否用深色。**默认浅色**，播放页不受此项影响（恒为近黑）。
     *
     * 注意：这是**默认值**。老版本装过一次之后，DataStore 里已经存了显式的
     * `darkShell = true`，所以升级上来仍是深色 —— 尊重用户已经落盘的选择，不强制迁移。
     */
    val darkShell: Boolean = false,
    /** 打开视频时是否自动续播上次位置。 */
    val autoResume: Boolean = true,
    /** 默认倍速。 */
    val playbackSpeed: Float = 1.0f,
    /** 横向滑动整屏对应的时长（毫秒）：决定快进/快退的幅度。 */
    val seekSensitivityMs: Long = 120_000L,
    /** 倒计时结束后的默认动作。 */
    val sleepAction: SleepAction = SleepAction.EXIT,
)
