package com.azhan.qingying.security

import com.azhan.qingying.data.CipherMeta
import com.azhan.qingying.data.VideoItem
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 文件加密用到的密码学原语。
 *
 * 密文格式（v1.18 起为新格式 `QYENC002`，同时兼容旧的 `QYVENC01`）：
 * - `QYENC002` 是**自描述**的：文件头携带公开的安全参数 salt + iterations + wrappedKey
 *   （wrappedKey 是用密码派生 KEK 包裹的随机 fileKey；没有密码解不开），
 *   紧接着一段用 fileKey 做 AES-GCM 加密的元数据（原文件名、相对路径、时长分辨率等），
 *   最后是 AES-256-CTR 视频密文（初始计数器藏在元数据里）。
 *   所以每个密文文件都能独立恢复：不依赖应用数据库，也不依赖 AndroidKeyStore。
 * - 旧格式 `QYVENC01`：magic(8 "QYVENC01") + IV(16) + AES-256-CTR 密文；
 *   密钥包裹信息只存在数据库 / sidecar 里。仍可读取与解密。
 *
 * 设计取舍：每个文件用独立随机的 fileKey（AES-CTR 加密视频文件），用户密码只通过
 * PBKDF2-HMAC-SHA256 派生 KEK 来包裹 fileKey，因此以后改密码不用重写大文件；
 * 明文与密文等长，CTR 密钥流按 16 字节块递增，播放时可以按任意字节位置随机解密
 * （见 [EncryptedVideoDataSource]）。
 */
object PlaylistCrypto {

    const val LEGACY_MAGIC_TEXT = "QYVENC01"
    const val V2_MAGIC_TEXT = "QYENC002"
    private val LEGACY_MAGIC = LEGACY_MAGIC_TEXT.toByteArray(Charsets.US_ASCII)
    private val V2_MAGIC = V2_MAGIC_TEXT.toByteArray(Charsets.US_ASCII)

    const val FILE_IV_SIZE = 16
    const val LEGACY_HEADER_SIZE = 8 + FILE_IV_SIZE
    private const val MAGIC_SIZE = 8
    private const val SALT_SIZE = 16
    private const val GCM_IV_SIZE = 12
    private const val GCM_TAG_BITS = 128
    private const val KEY_BITS = 256
    private const val MAX_WRAPPED_KEY_SIZE = 1024
    private const val MAX_META_SIZE = 64 * 1024
    private const val BUFFER_SIZE = 64 * 1024

    private val random = SecureRandom()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val videosSerializer = ListSerializer(VideoItem.serializer())

    /**
     * 解析出来的密文头部。读取后输入流正好停在密文正文的起点。
     */
    sealed interface Header {
        /** 从文件开头到密文正文起点的字节数。 */
        val headerSize: Long

        /** 旧格式：只有随机 IV，固件密钥信息不在文件里。 */
        data class Legacy(val iv: ByteArray) : Header {
            override val headerSize: Long get() = LEGACY_HEADER_SIZE.toLong()
        }

        /** 自描述格式：公开的 salt / iterations / wrappedKey + 被 fileKey 包裹的元数据。 */
        data class V2(
            val salt: ByteArray,
            val iterations: Int,
            val wrappedKey: ByteArray,
            val metaBlob: ByteArray,
            override val headerSize: Long,
        ) : Header
    }

    fun newSalt(): ByteArray = ByteArray(SALT_SIZE).also { random.nextBytes(it) }

    fun newFileKey(): SecretKeySpec =
        SecretKeySpec(ByteArray(KEY_BITS / 8).also { random.nextBytes(it) }, "AES")

    fun deriveKek(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    /** 用已经派生好的 KEK 包裹 fileKey，返回原始字节（IV + 密文 + tag）。 */
    fun wrapKeyRawWith(kek: SecretKeySpec, fileKey: SecretKeySpec): ByteArray =
        gcmEncrypt(fileKey.encoded, kek)

    /** 用已经派生好的 KEK 包裹 fileKey，返回 Base64（数据库里的 FileLock 用）。 */
    fun wrapKeyWith(kek: SecretKeySpec, fileKey: SecretKeySpec): String =
        Base64.getEncoder().encodeToString(wrapKeyRawWith(kek, fileKey))

    /** 解开被密码包裹的 fileKey；密码不对 / 数据被篡改时返回 null。 */
    fun unwrapKey(wrapped: String, password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec? {
        val raw = runCatching { Base64.getDecoder().decode(wrapped) }.getOrNull() ?: return null
        val kek = runCatching { deriveKek(password, salt, iterations) }.getOrNull() ?: return null
        return unwrapKeyRawWith(kek, raw)
    }

    /** 用已派生的 KEK 解开 Base64 包裹的 fileKey。 */
    fun unwrapKeyWith(kek: SecretKeySpec, wrapped: String): SecretKeySpec? = runCatching {
        unwrapKeyRawWith(kek, Base64.getDecoder().decode(wrapped))
    }.getOrNull()

    /** 用已派生的 KEK 解开原始字节包裹的 fileKey；KEK 不对 / 数据被篡改时返回 null。 */
    fun unwrapKeyRawWith(kek: SecretKeySpec, wrapped: ByteArray): SecretKeySpec? = runCatching {
        SecretKeySpec(gcmDecrypt(wrapped, kek), "AES")
    }.getOrNull()

    /** 读取密文头部并校验魔数；不是本应用写的密文或头部损坏时返回 null。流停在正文起点。 */
    fun readHeader(input: InputStream): Header? {
        val magic = ByteArray(MAGIC_SIZE)
        if (!readFully(input, magic)) return null
        return when {
            magic.contentEquals(LEGACY_MAGIC) -> {
                val iv = ByteArray(FILE_IV_SIZE)
                if (!readFully(input, iv)) return null
                Header.Legacy(iv)
            }
            magic.contentEquals(V2_MAGIC) -> {
                val salt = ByteArray(SALT_SIZE)
                if (!readFully(input, salt)) return null
                val iterBuf = ByteArray(4)
                if (!readFully(input, iterBuf)) return null
                val iterations = readInt(iterBuf)
                if (iterations <= 0) return null
                val lenBuf = ByteArray(2)
                if (!readFully(input, lenBuf)) return null
                val wrappedLen = readShort(lenBuf)
                if (wrappedLen <= 0 || wrappedLen > MAX_WRAPPED_KEY_SIZE) return null
                val wrapped = ByteArray(wrappedLen)
                if (!readFully(input, wrapped)) return null
                val metaLenBuf = ByteArray(4)
                if (!readFully(input, metaLenBuf)) return null
                val metaLen = readInt(metaLenBuf)
                if (metaLen <= 0 || metaLen > MAX_META_SIZE) return null
                val metaBlob = ByteArray(metaLen)
                if (!readFully(input, metaBlob)) return null
                val size = MAGIC_SIZE.toLong() + SALT_SIZE + 4 + 2 + wrappedLen + 4 + metaLen
                Header.V2(salt, iterations, wrapped, metaBlob, size)
            }
            else -> null
        }
    }

    /** 用 fileKey 解开密文元数据；密钥不对 / 数据被篡改时返回 null。 */
    fun decodeMeta(metaBlob: ByteArray, fileKey: SecretKeySpec): CipherMeta? = runCatching {
        val plain = gcmDecrypt(metaBlob, fileKey)
        json.decodeFromString(CipherMeta.serializer(), String(plain, Charsets.UTF_8))
    }.getOrNull()

    /**
     * 加密视频文件为新格式 `QYENC002`：写自描述头（salt / iterations / wrappedKey）+
     * GCM 包裹的元数据 + AES-CTR 密文。返回补好 ctrIv 的最终元数据。不关闭调用方的流。
     */
    fun encryptStreamV2(
        input: InputStream,
        output: OutputStream,
        fileKey: SecretKeySpec,
        salt: ByteArray,
        iterations: Int,
        wrappedKey: ByteArray,
        meta: CipherMeta,
    ): CipherMeta {
        val iv = ByteArray(FILE_IV_SIZE).also { random.nextBytes(it) }
        val finalMeta = meta.copy(ctrIv = Base64.getEncoder().encodeToString(iv))
        val metaPlain = json
            .encodeToString(CipherMeta.serializer(), finalMeta)
            .toByteArray(Charsets.UTF_8)
        val metaBlob = gcmEncrypt(metaPlain, fileKey)

        output.write(V2_MAGIC)
        output.write(salt)
        output.write(intToBytes(iterations))
        output.write(shortToBytes(wrappedKey.size))
        output.write(wrappedKey)
        output.write(intToBytes(metaBlob.size))
        output.write(metaBlob)
        output.flush()

        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, fileKey, IvParameterSpec(iv))
        }
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            val encrypted = cipher.update(buf, 0, n)
            if (encrypted != null && encrypted.isNotEmpty()) output.write(encrypted)
        }
        val tail = cipher.doFinal()
        if (tail.isNotEmpty()) output.write(tail)
        output.flush()
        return finalMeta
    }

    /** 旧格式加密（仅保留兼容与测试用）：写出 magic + IV + AES-CTR 密文。 */
    fun encryptStream(input: InputStream, output: OutputStream, key: SecretKeySpec) {
        val iv = ByteArray(FILE_IV_SIZE).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
        }
        output.write(LEGACY_MAGIC)
        output.write(iv)
        output.flush()
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            val encrypted = cipher.update(buf, 0, n)
            if (encrypted != null && encrypted.isNotEmpty()) output.write(encrypted)
        }
        val tail = cipher.doFinal()
        if (tail.isNotEmpty()) output.write(tail)
        output.flush()
    }

    /**
     * 用 **64KB 手动缓冲** 的 AES-CTR 解密正文（输入流已位于正文起点）。
     * 不再用 `CipherInputStream`：它内部只用很小的固定缓冲区，经 SAF 读大视频会退化成
     * 大量细碎读取，导致解除加密速度极慢。
     */
    fun decryptBody(input: InputStream, output: OutputStream, key: SecretKeySpec, iv: ByteArray) {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))
        }
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            val decrypted = cipher.update(buf, 0, n)
            if (decrypted != null && decrypted.isNotEmpty()) output.write(decrypted)
        }
        val tail = cipher.doFinal()
        if (tail.isNotEmpty()) output.write(tail)
        output.flush()
    }

    /** 解密整个文件（旧格式 / 新格式都支持）。不关闭调用方的流。 */
    fun decryptStream(input: InputStream, output: OutputStream, key: SecretKeySpec) {
        when (val header = readHeader(input) ?: error("不是轻影加密视频文件")) {
            is Header.Legacy -> decryptBody(input, output, key, header.iv)
            is Header.V2 -> {
                val meta = decodeMeta(header.metaBlob, key) ?: error("加密文件元数据损坏")
                val iv = runCatching { Base64.getDecoder().decode(meta.ctrIv) }.getOrNull()
                    ?: error("加密文件元数据损坏")
                decryptBody(input, output, key, iv)
            }
        }
    }

    fun sealVideos(videos: List<VideoItem>, key: SecretKeySpec): String {
        val plain = json.encodeToString(videosSerializer, videos).toByteArray(Charsets.UTF_8)
        return Base64.getEncoder().encodeToString(gcmEncrypt(plain, key))
    }

    fun openVideos(payload: String, key: SecretKeySpec): List<VideoItem>? = runCatching {
        val plain = gcmDecrypt(Base64.getDecoder().decode(payload), key)
        json.decodeFromString(videosSerializer, String(plain, Charsets.UTF_8))
    }.getOrNull()

    private fun gcmEncrypt(plain: ByteArray, key: SecretKeySpec): ByteArray {
        val iv = ByteArray(GCM_IV_SIZE).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        val body = cipher.doFinal(plain)
        return iv + body
    }

    private fun gcmDecrypt(data: ByteArray, key: SecretKeySpec): ByteArray {
        if (data.size < GCM_IV_SIZE + 16) error("密文不完整")
        val iv = data.copyOfRange(0, GCM_IV_SIZE)
        val body = data.copyOfRange(GCM_IV_SIZE, data.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        return cipher.doFinal(body)
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun intToBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun shortToBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun readInt(buf: ByteArray): Int =
        ((buf[0].toInt() and 0xFF) shl 24) or
            ((buf[1].toInt() and 0xFF) shl 16) or
            ((buf[2].toInt() and 0xFF) shl 8) or
            (buf[3].toInt() and 0xFF)

    private fun readShort(buf: ByteArray): Int =
        ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
}
