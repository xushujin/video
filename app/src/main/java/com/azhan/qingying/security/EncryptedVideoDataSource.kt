package com.azhan.qingying.security

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec

/**
 * 加密视频在播放队列里的自定义地址：
 * `qingying-enc://video?file=<视频 id>&src=<密文 content uri>`。
 *
 * 地址里只有文件标识和密文位置，不含密钥；密钥在打开时从内存会话
 * [EncryptionSession] 里按文件取，该文件被锁定后立即失效。
 */
object EncryptedMedia {

    const val SCHEME = "qingying-enc"
    const val HOST = "video"
    private const val PARAM_FILE = "file"
    private const val PARAM_SRC = "src"

    fun buildUri(videoId: String, encryptedFileUri: String): String =
        Uri.Builder()
            .scheme(SCHEME)
            .authority(HOST)
            .appendQueryParameter(PARAM_FILE, videoId)
            .appendQueryParameter(PARAM_SRC, encryptedFileUri)
            .build()
            .toString()

    fun videoIdOf(uri: Uri): String? = uri.getQueryParameter(PARAM_FILE)

    fun sourceUriOf(uri: Uri): String? = uri.getQueryParameter(PARAM_SRC)
}

/**
 * 加密视频的流式解密数据源：边读边解，不把明文落盘。
 * 同时支持自描述新格式 `QYENC002`（头部含 salt/iterations/wrappedKey 与 GCM 元数据）
 * 和旧格式 `QYVENC01`（头部只含 IV）。
 *
 * AES-CTR 的密钥流按 16 字节块递增，支持随机定位：ExoPlayer 要读明文偏移
 * `position` 时，把初始计数器往后推 `position / 16` 块，先解开第一个块并丢掉块内
 * 前 `position % 16` 字节，再顺序解密即可。seek 到任意位置都会走同一条路径，
 * 因此 mp4 / mkv 的拖动、快进都与普通文件一样，也不会占用和视频等大的缓存空间。
 */
@SuppressLint("UnsafeOptInUsageError", "UnstableApiUsage")
class EncryptedVideoDataSource(private val context: Context) : BaseDataSource(/* isNetwork = */ false) {

    private var input: InputStream? = null
    private var cipher: Cipher? = null
    private var uri: Uri? = null
    private var bytesRemaining: Long = 0L
    private var opened = false

    /** 定位到非 16 字节对齐的位置时，第一个块里剩下的明文先放这里，再吐给调用方。 */
    private var pendingPlain = ByteArray(0)
    private var pendingPos = 0
    private var pendingLen = 0

    /** 读密文用的复用缓冲，避免每次 read 都新建 byte[]。 */
    private val cipherBuffer = ByteArray(IO_BUFFER_SIZE)

    override fun getUri(): Uri? = uri

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            openInternal(dataSpec)
        } catch (t: Throwable) {
            closeQuietly()
            if (t is IOException) throw t
            throw IOException(t.message ?: "无法打开加密视频", t)
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    @SuppressLint("UnsafeOptInUsageError")
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining <= 0L) return C.RESULT_END_OF_INPUT
        val stream = input ?: return C.RESULT_END_OF_INPUT
        val max = minOf(length.toLong(), bytesRemaining).toInt()
        var out = 0

        if (pendingPos < pendingLen) {
            val n = minOf(max - out, pendingLen - pendingPos)
            System.arraycopy(pendingPlain, pendingPos, buffer, offset + out, n)
            pendingPos += n
            out += n
            if (out == max) {
                bytesRemaining -= out
                bytesTransferred(out)
                return out
            }
        }

        val c = cipher ?: return if (out > 0) out else C.RESULT_END_OF_INPUT
        while (out < max) {
            val want = minOf(max - out, IO_BUFFER_SIZE)
            val n = stream.read(cipherBuffer, 0, want)
            // 文件比预期短：停止读取，避免把不完整的明文交给解码器
            if (n < 0) break
            if (n == 0) continue
            val plain = c.update(cipherBuffer, 0, n) ?: continue
            if (plain.isEmpty()) continue
            val take = minOf(plain.size, max - out)
            System.arraycopy(plain, 0, buffer, offset + out, take)
            out += take
            if (take < plain.size) {
                pendingPlain = plain
                pendingPos = take
                pendingLen = plain.size
            }
        }

        if (out == 0) return C.RESULT_END_OF_INPUT
        bytesRemaining -= out
        bytesTransferred(out)
        return out
    }

    override fun close() {
        val wasOpened = opened
        closeQuietly()
        if (wasOpened) {
            opened = false
            transferEnded()
        }
    }

    private fun closeQuietly() {
        runCatching { input?.close() }
        input = null
        cipher = null
        uri = null
        bytesRemaining = 0L
        pendingPlain = ByteArray(0)
        pendingPos = 0
        pendingLen = 0
        opened = false
    }

    private fun openInternal(dataSpec: DataSpec) {
        val parsed = dataSpec.uri
        uri = parsed
        if (parsed.scheme != EncryptedMedia.SCHEME) throw IOException("不支持的加密视频地址")
        val videoId = EncryptedMedia.videoIdOf(parsed)?.takeIf { it.isNotBlank() }
            ?: throw IOException("缺少文件标识")
        val source = EncryptedMedia.sourceUriOf(parsed)?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            ?: throw IOException("缺少加密文件地址")
        val key = EncryptionSession.key(videoId)
            ?: throw IOException("这个视频已锁定，输入密码解锁后再播放")

        val position = dataSpec.position
        if (position < 0L) throw IOException("无效的播放位置")

        val stream = context.contentResolver.openInputStream(source)
            ?: throw IOException("无法读取加密文件")
        input = stream

        // 新旧两种密文格式都支持：头部读完流正好停在正文起点。
        val header = PlaylistCrypto.readHeader(stream)
            ?: throw IOException("不是轻影加密视频文件")
        val headerSize = header.headerSize
        val iv = when (header) {
            is PlaylistCrypto.Header.Legacy -> header.iv
            is PlaylistCrypto.Header.V2 -> {
                // 自描述格式：CTR 初始计数器在被 fileKey 包裹的元数据里
                val meta = PlaylistCrypto.decodeMeta(header.metaBlob, key)
                    ?: throw IOException("加密文件元数据损坏")
                runCatching { Base64.getDecoder().decode(meta.ctrIv) }.getOrNull()
                    ?: throw IOException("加密文件元数据损坏")
            }
        }

        val plainLength = rawFileSize(source) - headerSize
        if (plainLength < 0L) throw IOException("加密文件长度异常")
        if (position >= plainLength) {
            bytesRemaining = 0L
            return
        }

        val blockIndex = position / COUNTER_BLOCK_SIZE
        val intra = (position % COUNTER_BLOCK_SIZE).toInt()
        skipFully(stream, blockIndex * COUNTER_BLOCK_SIZE)

        val blockStart = blockIndex * COUNTER_BLOCK_SIZE
        val blockLen = minOf(COUNTER_BLOCK_SIZE, plainLength - blockStart).toInt()
        val firstCipher = ByteArray(blockLen)
        if (!readFully(stream, firstCipher)) throw IOException("加密文件数据不完整")

        val c = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, IvParameterSpec(advanceCounter(iv, blockIndex)))
        }
        cipher = c
        val firstPlain = c.update(firstCipher)
            ?: throw IOException("解密初始化失败")
        if (firstPlain.size < blockLen) throw IOException("解密初始化失败")
        pendingPlain = firstPlain
        pendingPos = intra
        pendingLen = firstPlain.size

        val available = plainLength - position
        val requested = dataSpec.length
        bytesRemaining = if (requested == C.LENGTH_UNSET.toLong() || requested < 0L) {
            available
        } else {
            minOf(available, requested)
        }
    }

    private fun rawFileSize(uri: Uri): Long {
        val fromFd = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull()
        if (fromFd != null && fromFd > 0L) return fromFd
        val fromAsset = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()
        if (fromAsset != null && fromAsset > 0L) return fromAsset
        val fromDoc = runCatching {
            DocumentFile.fromSingleUri(context, uri)?.length() ?: 0L
        }.getOrDefault(0L)
        if (fromDoc > 0L) return fromDoc
        throw IOException("无法获取加密文件大小")
    }

    /** 把 16 字节计数器当作大端 128 位整数，加上 [blocks] 个块。 */
    private fun advanceCounter(iv: ByteArray, blocks: Long): ByteArray {
        val out = iv.copyOf()
        var carry = blocks
        var i = out.size - 1
        while (i >= 0 && carry != 0L) {
            val sum = (out[i].toLong() and 0xFFL) + (carry and 0xFFL)
            out[i] = (sum and 0xFFL).toByte()
            carry = (carry ushr 8) + (sum ushr 8)
            i--
        }
        return out
    }

    private fun skipFully(stream: InputStream, bytes: Long) {
        var remaining = bytes
        var scratch: ByteArray? = null
        while (remaining > 0L) {
            val skipped = runCatching { stream.skip(remaining) }.getOrDefault(0L)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            if (scratch == null) scratch = ByteArray(IO_BUFFER_SIZE)
            val want = minOf(remaining, scratch.size.toLong()).toInt()
            val n = stream.read(scratch, 0, want)
            if (n < 0) throw IOException("加密文件数据不完整")
            remaining -= n
        }
    }

    private fun readFully(stream: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = stream.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    class Factory(private val context: Context) : DataSource.Factory {
        override fun createDataSource(): DataSource = EncryptedVideoDataSource(context)
    }

    private companion object {
        const val COUNTER_BLOCK_SIZE = 16L
        const val IO_BUFFER_SIZE = 64 * 1024
    }
}
