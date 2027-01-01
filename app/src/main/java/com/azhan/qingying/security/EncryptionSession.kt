package com.azhan.qingying.security

import java.util.concurrent.ConcurrentHashMap
import javax.crypto.spec.SecretKeySpec

/**
 * 仅在内存里保存已解锁分组（文件夹）的文件密钥，按目录树 uri 索引。
 * 进程被杀 / 用户点锁定后即失效，密钥本身不落盘（落盘的只有被密码包裹过的副本）。
 */
object EncryptionSession {

    private val keys = ConcurrentHashMap<String, SecretKeySpec>()

    fun register(folderId: String, key: SecretKeySpec) {
        keys[folderId] = key
    }

    fun key(folderId: String): SecretKeySpec? = keys[folderId]

    fun isUnlocked(folderId: String): Boolean = keys.containsKey(folderId)

    fun unregister(folderId: String) {
        keys.remove(folderId)
    }

    fun clear() {
        keys.clear()
    }
}
