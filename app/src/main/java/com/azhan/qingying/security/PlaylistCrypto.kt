package com.azhan.qingying.security

import com.azhan.qingying.data.VideoItem
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 分组加密用到的密码学原语。
 *
 * 设计（与同系列的轻响保持一致）：
 * - 每个加密分组生成一把随机 256-bit 文件密钥 fileKey（AES-CTR 加密视频文件，AES-GCM 加密视频清单）；
 * - 用户密码通过 PBKDF2-HMAC-SHA256 派生 KEK，只用来包裹 fileKey；
 *   这样以后改密码只需重新包裹，不用重写已加密的大文件；
 * - 视频文件格式：magic(8 字节 "QYVENC01") + 随机 IV(16 字节) + AES-256-CTR 密文。
 *   明文与密文等长，密钥流按 16 字节块递增，因此播放时可以按任意字节位置随机解密
 *   （见 [EncryptedVideoDataSource]），不需要把整部视频解到缓存里；
 * - 视频清单用 AES-256-GCM 认证加密（12 字节随机 IV + 密文+tag）。
 */
object PlaylistCrypto {

    private const val MAGIC_TEXT = "QYVENC01"
    private val MAGIC = MAGIC_TEXT.toByteArray(Charsets.US_ASCII)
    const val FILE_IV_SIZE = 16
    const val FILE_HEADER_SIZE = 8 + FILE_IV_SIZE
    private const val GCM_IV_SIZE = 12
    private const val GCM_TAG_BITS = 128
    private const val KEY_BITS = 256

    private val random = SecureRandom()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val videosSerializer = ListSerializer(VideoItem.serializer())

    fun newSalt(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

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

    /**
     * 用**已经派生好的** KEK 包裹 fileKey，返回 Base64(IV + 密文)。
     * 批量加密时密码只做一次 PBKDF2，每把文件密钥用它快速包裹。
     */
    fun wrapKeyWith(kek: SecretKeySpec, fileKey: SecretKeySpec): String {
        val payload = gcmEncrypt(fileKey.encoded, kek)
        return Base64.getEncoder().encodeToString(payload)
    }

    /** 解开被密码包裹的 fileKey；密码不对 / 数据被篡改时返回 null。 */
    fun unwrapKey(wrapped: String, password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec? {
        val kek = runCatching { deriveKek(password, salt, iterations) }.getOrNull() ?: return null
        return unwrapKeyWith(kek, wrapped)
    }

    /** 用已派生的 KEK 解开 fileKey；KEK 不对 / 数据被篡改时返回 null。 */
    fun unwrapKeyWith(kek: SecretKeySpec, wrapped: String): SecretKeySpec? = runCatching {
        val raw = gcmDecrypt(Base64.getDecoder().decode(wrapped), kek)
        SecretKeySpec(raw, "AES")
    }.getOrNull()

    /** 校验加密文件头并取出 16 字节 IV；不是本应用写的密文时返回 null。 */
    fun parseFileHeader(header: ByteArray): ByteArray? {
        if (header.size < FILE_HEADER_SIZE) return null
        for (i in MAGIC.indices) {
            if (header[i] != MAGIC[i]) return null
        }
        return header.copyOfRange(MAGIC.size, FILE_HEADER_SIZE)
    }

    /** 加密视频文件：写出 magic + IV + AES-CTR 密文。不关闭调用方传入的流。 */
    fun encryptStream(input: InputStream, output: OutputStream, key: SecretKeySpec) {
        val iv = ByteArray(FILE_IV_SIZE).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
        }
        output.write(MAGIC)
        output.write(iv)
        output.flush()
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            val encrypted = cipher.update(buf, 0, n)
            if (encrypted != null && encrypted.isNotEmpty()) output.write(encrypted)
        }
        val tail = cipher.doFinal()
        if (tail.isNotEmpty()) output.write(tail)
        output.flush()
    }

    /** 解密视频文件：校验 magic 后按 AES-CTR 解密。不关闭调用方传入的流。 */
    fun decryptStream(input: InputStream, output: OutputStream, key: SecretKeySpec) {
        val header = ByteArray(FILE_HEADER_SIZE)
        if (!readFully(input, header)) error("加密文件头不完整")
        val iv = parseFileHeader(header) ?: error("不是轻影加密视频文件")
        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))
        }
        CipherInputStream(input, cipher).use { cis ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val n = cis.read(buf)
                if (n < 0) break
                if (n > 0) output.write(buf, 0, n)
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

    private const val BUFFER_SIZE = 64 * 1024
}
