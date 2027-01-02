package com.azhan.qingying.security

import com.azhan.qingying.data.CipherMeta
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 轻影文件加密容器（无旧格式包袱的 v3 设计，magic `QYENC003`）。
 *
 * ## 密钥层次
 * ```
 * 密码 ──PBKDF2-HMAC-SHA256(盐值, 迭代次数)──▶ KEK（密码派生密钥）
 * 每个文件：随机 fileKey(32B) ──AES-256-GCM(KEK)──▶ wrappedKey（写在文件头）
 * 子密钥（HMAC-SHA256 按标签派生，避免同一密钥跨算法复用）：
 *   metaKey = HMAC(fileKey, "qingying/meta/v3")   加密元数据（原文件名 / 路径 / CTR IV …）
 *   bodyKey = HMAC(fileKey, "qingying/body/v3")   加密视频正文（AES-256-CTR）
 * ```
 *
 * ## 文件布局（大端）
 * ```
 * 偏移   长度  字段
 * 0      8     magic "QYENC003"
 * 8      1     version = 1
 * 9      1     kdf = 1（PBKDF2-HMAC-SHA256）
 * 10     4     iterations
 * 14     16    salt
 * 30     16    fileId（随机值，参与 AAD 绑定整个头部）
 * 46     2     wrappedLen
 * 48     N     wrappedKey = AES-GCM(KEK, fileKey)，AAD = 头部固定前缀（0..45）
 * 48+N   4     metaLen
 * 52+N   M     metaBlob = AES-GCM(metaKey, metaJson)，AAD = 固定前缀 + wrappedKey
 * 52+N+M …     AES-256-CTR(bodyKey, ctrIv) 视频密文（长度与明文相同）
 * ```
 *
 * ## 性质
 * - **自描述**：salt / iterations / wrappedKey 全在密文里，任何密文只要记得密码就能解开，
 *   不依赖应用数据库，也不依赖 AndroidKeyStore（重装 / 换机后仍可恢复文件名并播放）。
 * - **头部被认证**：salt / iterations / fileId 是文件密钥包裹的 GCM AAD，wrappedKey 又是
 *   元数据的 AAD；篡改头部任何一字节都会导致校验失败，不会解出错误明文。
 * - **流式随机访问**：正文用 AES-CTR，密钥流按 16 字节块递增，播放时可以从任意字节位置
 *   重新计算计数器解密（见 [EncryptedVideoDataSource]），无需整部解密或产出明文缓存。
 * - **魔数校验严格**：只认 `QYENC003` 一种格式，任何旧容器 / 其他文件一律拒绝。
 */
object PlaylistCrypto {

    const val MAGIC_TEXT = "QYENC003"
    private val MAGIC = MAGIC_TEXT.toByteArray(Charsets.US_ASCII)

    private const val VERSION: Byte = 1
    private const val KDF_PBKDF2_SHA256: Byte = 1

    private const val SALT_SIZE = 16
    private const val FILE_ID_SIZE = 16
    private const val CTR_IV_SIZE = 16
    private const val GCM_IV_SIZE = 12
    private const val GCM_TAG_BITS = 128
    private const val KEY_BITS = 256
    private const val MAX_WRAPPED_KEY_SIZE = 1024
    private const val MAX_META_SIZE = 64 * 1024
    private const val MAX_ITERATIONS = 10_000_000
    private const val BUFFER_SIZE = 64 * 1024

    /** 固定头部前缀长度：magic(8) + version(1) + kdf(1) + iterations(4) + salt(16) + fileId(16)。 */
    private const val FIXED_HEADER_SIZE = 46

    private const val LABEL_META = "qingying/meta/v3"
    private const val LABEL_BODY = "qingying/body/v3"
    private const val LABEL_FOLDER_CHECK = "qingying/folder-check/v1"
    private val FOLDER_CHECK_PLAIN = "qingying.folder.check".toByteArray(Charsets.US_ASCII)

    private val random = SecureRandom()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * 解析出的密文文件头（[readHeader] 返回时输入流正好停在正文起点）。
     * 只包含公开参数；[metaBlob] 还需要文件密钥才能解开。
     */
    class Header internal constructor(
        val iterations: Int,
        val salt: ByteArray,
        val fileId: ByteArray,
        val wrappedKey: ByteArray,
        val metaBlob: ByteArray,
        /** 从文件开头到正文起点的字节数。 */
        val headerSize: Long,
        internal val keyAad: ByteArray,
        internal val metaAad: ByteArray,
    )

    // ------------------------------------------------------------ 随机与派生

    fun newSalt(): ByteArray = randomBytes(SALT_SIZE)

    fun newFileId(): ByteArray = randomBytes(FILE_ID_SIZE)

    fun newFileKey(): SecretKeySpec = SecretKeySpec(randomBytes(KEY_BITS / 8), "AES")

    /** PBKDF2-HMAC-SHA256 派生 KEK（直接作为 AES-256 密钥）。 */
    fun deriveKek(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        require(iterations > 0) { "迭代次数无效" }
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * 用 KEK 包裹文件密钥，得到写进文件头的 wrappedKey。
     * salt / iterations / fileId 会作为 GCM 的 AAD 绑定在密文上。
     */
    fun wrapFileKey(
        kek: SecretKeySpec,
        fileKey: SecretKeySpec,
        salt: ByteArray,
        iterations: Int,
        fileId: ByteArray,
    ): ByteArray = gcmSeal(fileKey.encoded, kek, keyAad(iterations, salt, fileId))

    /** 用 KEK 解开文件头里的文件密钥；密码不对或头部被篡改时返回 null。 */
    fun unwrapFileKey(header: Header, kek: SecretKeySpec): SecretKeySpec? = runCatching {
        SecretKeySpec(gcmOpen(header.wrappedKey, kek, header.keyAad), "AES")
    }.getOrNull()

    /** 列表密码校验值（存进 folderLock）：被 KEK 加密的固定挑战，能解开即密码正确。 */
    fun makePasswordCheck(kek: SecretKeySpec): String = Base64.getEncoder().encodeToString(
        gcmSeal(FOLDER_CHECK_PLAIN, kek, LABEL_FOLDER_CHECK.toByteArray(Charsets.UTF_8)),
    )

    /** 校验输入密码派生的 KEK 是否与保存的校验值匹配。 */
    fun verifyPasswordCheck(kek: SecretKeySpec, stored: String): Boolean = runCatching {
        val raw = Base64.getDecoder().decode(stored)
        gcmOpen(raw, kek, LABEL_FOLDER_CHECK.toByteArray(Charsets.UTF_8))
            .contentEquals(FOLDER_CHECK_PLAIN)
    }.getOrDefault(false)

    // ------------------------------------------------------------ 容器读写

    /**
     * 读取并校验文件头；不是 `QYENC003` 容器、头部不完整或字段越界时返回 null。
     * 读取后流位于正文起点。
     */
    fun readHeader(input: InputStream): Header? {
        val fixed = ByteArray(FIXED_HEADER_SIZE)
        if (!readFully(input, fixed)) return null
        for (i in MAGIC.indices) {
            if (fixed[i] != MAGIC[i]) return null
        }
        if (fixed[8] != VERSION || fixed[9] != KDF_PBKDF2_SHA256) return null
        val iterations = readInt(fixed, 10)
        if (iterations <= 0 || iterations > MAX_ITERATIONS) return null
        val salt = fixed.copyOfRange(14, 30)
        val fileId = fixed.copyOfRange(30, 46)

        val wrappedLenBuf = ByteArray(2)
        if (!readFully(input, wrappedLenBuf)) return null
        val wrappedLen = readShort(wrappedLenBuf)
        if (wrappedLen <= 0 || wrappedLen > MAX_WRAPPED_KEY_SIZE) return null
        val wrappedKey = ByteArray(wrappedLen)
        if (!readFully(input, wrappedKey)) return null

        val metaLenBuf = ByteArray(4)
        if (!readFully(input, metaLenBuf)) return null
        val metaLen = readInt(metaLenBuf, 0)
        if (metaLen <= 0 || metaLen > MAX_META_SIZE) return null
        val metaBlob = ByteArray(metaLen)
        if (!readFully(input, metaBlob)) return null

        val metaAad = ByteArray(FIXED_HEADER_SIZE + wrappedLen)
        System.arraycopy(fixed, 0, metaAad, 0, FIXED_HEADER_SIZE)
        System.arraycopy(wrappedKey, 0, metaAad, FIXED_HEADER_SIZE, wrappedLen)
        val headerSize = (FIXED_HEADER_SIZE + 2 + wrappedLen + 4 + metaLen).toLong()
        return Header(
            iterations = iterations,
            salt = salt,
            fileId = fileId,
            wrappedKey = wrappedKey,
            metaBlob = metaBlob,
            headerSize = headerSize,
            keyAad = fixed,
            metaAad = metaAad,
        )
    }

    /**
     * 把一个视频文件加密写成 `QYENC003` 容器：
     * 文件头 + 用 metaKey 加密的元数据 + 用 bodyKey 加密（AES-CTR）的正文。
     * 返回补上 `ctrIv` 后的元数据。不关闭调用方的流。
     */
    fun encryptStream(
        input: InputStream,
        output: OutputStream,
        fileKey: SecretKeySpec,
        salt: ByteArray,
        iterations: Int,
        fileId: ByteArray,
        wrappedKey: ByteArray,
        meta: CipherMeta,
    ): CipherMeta {
        val iv = randomBytes(CTR_IV_SIZE)
        val finalMeta = meta.copy(ctrIv = Base64.getEncoder().encodeToString(iv))
        val metaPlain = json
            .encodeToString(CipherMeta.serializer(), finalMeta)
            .toByteArray(Charsets.UTF_8)

        val fixed = ByteArray(FIXED_HEADER_SIZE)
        System.arraycopy(MAGIC, 0, fixed, 0, MAGIC.size)
        fixed[8] = VERSION
        fixed[9] = KDF_PBKDF2_SHA256
        writeInt(fixed, 10, iterations)
        System.arraycopy(salt, 0, fixed, 14, SALT_SIZE)
        System.arraycopy(fileId, 0, fixed, 30, FILE_ID_SIZE)
        val metaAad = ByteArray(FIXED_HEADER_SIZE + wrappedKey.size)
        System.arraycopy(fixed, 0, metaAad, 0, FIXED_HEADER_SIZE)
        System.arraycopy(wrappedKey, 0, metaAad, FIXED_HEADER_SIZE, wrappedKey.size)
        val metaBlob = gcmSeal(metaPlain, subkey(fileKey, LABEL_META), metaAad)

        output.write(fixed)
        output.write(shortToBytes(wrappedKey.size))
        output.write(wrappedKey)
        output.write(intToBytes(metaBlob.size))
        output.write(metaBlob)

        val bodyCipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, subkey(fileKey, LABEL_BODY), IvParameterSpec(iv))
        }
        pump(input, output, bodyCipher)
        output.flush()
        return finalMeta
    }

    /** 用文件密钥解开头部里被 metaKey 加密的元数据；密钥不对或数据被篡改时返回 null。 */
    fun decryptMeta(header: Header, fileKey: SecretKeySpec): CipherMeta? = runCatching {
        val plain = gcmOpen(header.metaBlob, subkey(fileKey, LABEL_META), header.metaAad)
        json.decodeFromString(CipherMeta.serializer(), String(plain, Charsets.UTF_8))
    }.getOrNull()

    /** 取出元数据里保存的 AES-CTR 初始计数器（16 字节）；缺失或长度不对返回 null。 */
    fun bodyIvOf(meta: CipherMeta): ByteArray? = runCatching {
        val iv = Base64.getDecoder().decode(meta.ctrIv)
        if (iv.size == CTR_IV_SIZE) iv else null
    }.getOrNull()

    /** 文件密钥派生的正文加密密钥（供播放数据源做随机定位）。 */
    fun bodyKeyOf(fileKey: SecretKeySpec): SecretKeySpec = subkey(fileKey, LABEL_BODY)

    /**
     * 用 **64KB 手动缓冲** 的 AES-CTR 解密正文（输入流已位于正文起点）。
     * 不用 `CipherInputStream`：它内部缓冲区很小，经 SAF 读大视频会退化成大量细碎读取。
     */
    fun decryptBody(input: InputStream, output: OutputStream, fileKey: SecretKeySpec, iv: ByteArray) {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, bodyKeyOf(fileKey), IvParameterSpec(iv))
        }
        pump(input, output, cipher)
        output.flush()
    }

    // ------------------------------------------------------------ 内部

    private fun pump(input: InputStream, output: OutputStream, cipher: Cipher) {
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            val chunk = cipher.update(buf, 0, n)
            if (chunk != null && chunk.isNotEmpty()) output.write(chunk)
        }
        val tail = cipher.doFinal()
        if (tail.isNotEmpty()) output.write(tail)
    }

    /** 由 fileKey 按标签派生 256 位子密钥（HMAC-SHA256）。 */
    private fun subkey(fileKey: SecretKeySpec, label: String): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(fileKey)
        return SecretKeySpec(mac.doFinal(label.toByteArray(Charsets.UTF_8)), "AES")
    }

    private fun keyAad(iterations: Int, salt: ByteArray, fileId: ByteArray): ByteArray {
        val aad = ByteArray(FIXED_HEADER_SIZE)
        System.arraycopy(MAGIC, 0, aad, 0, MAGIC.size)
        aad[8] = VERSION
        aad[9] = KDF_PBKDF2_SHA256
        writeInt(aad, 10, iterations)
        System.arraycopy(salt, 0, aad, 14, SALT_SIZE)
        System.arraycopy(fileId, 0, aad, 30, FILE_ID_SIZE)
        return aad
    }

    private fun gcmSeal(plain: ByteArray, key: SecretKeySpec, aad: ByteArray): ByteArray {
        val iv = randomBytes(GCM_IV_SIZE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            updateAAD(aad)
        }
        return iv + cipher.doFinal(plain)
    }

    private fun gcmOpen(data: ByteArray, key: SecretKeySpec, aad: ByteArray): ByteArray {
        if (data.size < GCM_IV_SIZE + 16) error("密文不完整")
        val iv = data.copyOfRange(0, GCM_IV_SIZE)
        val body = data.copyOfRange(GCM_IV_SIZE, data.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            updateAAD(aad)
        }
        return cipher.doFinal(body)
    }

    private fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun intToBytes(value: Int): ByteArray = ByteArray(4).also { writeInt(it, 0, value) }

    private fun writeInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }

    private fun shortToBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun readInt(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun readShort(buf: ByteArray): Int =
        ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
}
