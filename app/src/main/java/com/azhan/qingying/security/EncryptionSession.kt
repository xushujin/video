package com.azhan.qingying.security

import java.util.concurrent.ConcurrentHashMap
import javax.crypto.spec.SecretKeySpec

/**
 * 仅在内存里保存已解锁视频文件的密钥，按视频 id（= 原明文 document uri）索引。
 *
 * 加密粒度是文件级：每个加密文件有自己独立的 fileKey，解锁一个文件不影响其他文件。
 * 进程被杀 / 用户锁定后即失效，密钥本身不落盘（落盘的只有被密码包裹过的副本）。
 */
object EncryptionSession {

    private val keys = ConcurrentHashMap<String, SecretKeySpec>()

    fun register(videoId: String, key: SecretKeySpec) {
        keys[videoId] = key
    }

    fun key(videoId: String): SecretKeySpec? = keys[videoId]

    fun isUnlocked(videoId: String): Boolean = keys.containsKey(videoId)

    fun unregister(videoId: String) {
        keys.remove(videoId)
    }

    fun unregisterAll(videoIds: Collection<String>) {
        videoIds.forEach { keys.remove(it) }
    }

    fun clear() {
        keys.clear()
    }
}
