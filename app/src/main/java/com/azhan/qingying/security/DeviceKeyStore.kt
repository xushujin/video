package com.azhan.qingying.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 设备密钥库（AndroidKeyStore）：保存一把不可导出的 AES-256 主密钥，
 * 只用来包裹「列表 KEK」得到 kekEnvelope。
 *
 * 这样密码流程可以是：
 * - 设置列表密码时：KEK = PBKDF2(password, salt)，把 KEK 用本设备主密钥包裹后存进 folderLock；
 * - 加密文件（整列表 / 单文件）：从 kekEnvelope 解出 KEK 直接包裹每把文件密钥，**不需要用户输入密码**；
 * - 解锁 / 解除加密：仍要求用户输入密码，重新派生 KEK 再解开文件密钥 —— 密码不落盘，
 *   只有解密这一条路径会用到它。
 *
 * 主密钥绑定设备且不可导出，kekEnvelope 脱离本机无效。
 */
object DeviceKeyStore {

    private const val ALIAS = "qingying_folder_kek_v1"
    private const val GCM_IV_SIZE = 12
    private const val GCM_TAG_BITS = 128

    private fun masterKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(spec)
            generateKey()
        }
        return keyStore.getKey(ALIAS, null) as SecretKey
    }

    /** 用设备主密钥包裹 KEK，返回 Base64(IV + 密文 + tag)；密钥库不可用时返回 null（不崩溃）。 */
    fun wrap(kek: ByteArray): String? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            // AndroidKeyStore 生成的密钥默认要求随机 IV：加密时不能由调用方传入 IV
            // （传 GCMParameterSpec 会抛 InvalidAlgorithmParameterException 导致闪退），
            // 必须让 Cipher 自己生成随机 IV，再取 cipher.iv 一起保存。
            init(Cipher.ENCRYPT_MODE, masterKey())
        }
        val iv = cipher.iv
        Base64.getEncoder().encodeToString(iv + cipher.doFinal(kek))
    }.getOrNull()

    /** 解开 kekEnvelope 还原 KEK；解不开（换机 / 数据损坏）返回 null。 */
    fun unwrap(envelope: String): SecretKeySpec? = runCatching {
        val data = Base64.getDecoder().decode(envelope)
        if (data.size < GCM_IV_SIZE + 16) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                Cipher.DECRYPT_MODE,
                masterKey(),
                GCMParameterSpec(GCM_TAG_BITS, data.copyOfRange(0, GCM_IV_SIZE)),
            )
        }
        SecretKeySpec(cipher.doFinal(data.copyOfRange(GCM_IV_SIZE, data.size)), "AES")
    }.getOrNull()
}
