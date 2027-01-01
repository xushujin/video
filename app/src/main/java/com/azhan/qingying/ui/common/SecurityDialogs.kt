package com.azhan.qingying.ui.common

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.azhan.qingying.AppContainer
import com.azhan.qingying.data.CryptoAction
import com.azhan.qingying.data.CryptoProgress
import com.azhan.qingying.data.CryptoResult
import com.azhan.qingying.data.VideoFolder
import com.azhan.qingying.data.VideoItem
import com.azhan.qingying.ui.theme.LocalNeuPalette
import kotlinx.coroutines.launch

/** 加密相关弹窗请求。粒度：单个文件 / 整个列表。 */
sealed interface CryptoRequest {
    /** 加密单个文件。 */
    data class EncryptVideo(val video: VideoItem) : CryptoRequest

    /** 批量加密整个列表里所有还没加密的文件。 */
    data class EncryptFolder(val folder: VideoFolder) : CryptoRequest

    /**
     * 解锁单个加密文件。[playAfter] 为 true 时，解锁成功后立即用它所在的列表
     * 作为播放队列从头（或续播位置）开始播放。
     */
    data class UnlockVideo(val video: VideoItem, val playAfter: Boolean = false) : CryptoRequest

    /** 解锁旧版（列表级）加密分组，并迁移成文件级结构。 */
    data class UnlockLegacy(val folder: VideoFolder) : CryptoRequest

    /** 解除单个文件的加密（还原成明文）。 */
    data class DecryptVideo(val video: VideoItem) : CryptoRequest

    /** 批量解除整个列表的加密。 */
    data class DecryptFolder(val folder: VideoFolder) : CryptoRequest
}

/** 首页共用的加密弹窗状态。 */
class CryptoUiState {
    var request by mutableStateOf<CryptoRequest?>(null)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)

    fun open(req: CryptoRequest) {
        error = null
        request = req
    }

    fun close() {
        if (busy) return
        request = null
        error = null
    }
}

@Composable
fun rememberCryptoUiState(): CryptoUiState = remember { CryptoUiState() }

/**
 * 渲染加密相关的两个弹窗（密码输入 + 加解密进度），并负责调用仓库执行操作。
 * 放在首页的根布局外层即可。
 */
@Composable
fun CryptoCoordinator(
    container: AppContainer,
    ui: CryptoUiState,
    onOpenFolder: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress by container.library.cryptoProgress.collectAsState()
    val folders by container.library.folders.collectAsState()
    val progressMap by container.library.progress.collectAsState()
    val prefs by container.library.prefs.collectAsState()

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    /** 解锁成功后立即播放：队列 = 该文件所在的整个列表，播完自动连播下一集。 */
    fun playUnlocked(video: VideoItem) {
        val folder = folders.firstOrNull { it.id == video.folderId } ?: return
        val index = folder.videos.indexOfFirst { it.id == video.id }.coerceAtLeast(0)
        val startAt = if (prefs.autoResume) {
            progressMap[video.id]?.takeIf { it.isResumable }?.positionMs ?: 0L
        } else {
            0L
        }
        container.player.play(folder.videos, index, startAt)
    }

    ui.request?.let { request ->
        // 加密请求需要知道列表是否已设置锁定密码：没有 → 弹「设置密码」，有 → 弹「输入密码」
        val requestFolder = when (request) {
            is CryptoRequest.EncryptVideo -> folders.firstOrNull { it.id == request.video.folderId }
            is CryptoRequest.EncryptFolder -> request.folder
            else -> null
        }
        val needsSetup = requestFolder?.folderLock == null
        PasswordDialog(
            request = request,
            busy = ui.busy,
            error = ui.error,
            needsSetup = needsSetup,
            folderName = requestFolder?.name,
            onDismiss = ui::close,
            onSubmit = { password ->
                val current = ui.request ?: return@PasswordDialog
                ui.busy = true
                ui.error = null
                scope.launch {
                    val message: String? = when (current) {
                        is CryptoRequest.EncryptVideo -> when (val result = container.library.encryptVideo(current.video.id, password)) {
                            is CryptoResult.Encrypted -> {
                                ui.request = null
                                // 原明文文件已被密文替换，把它从播放队列里摘掉
                                container.player.forgetVideo(current.video.id)
                                container.thumbnails.clear()
                                "已加密「${current.video.title}」（原文件已替换为密文）"
                            }
                            is CryptoResult.Failed -> {
                                ui.error = result.message
                                null
                            }
                            else -> null
                        }

                        is CryptoRequest.EncryptFolder -> when (val result = container.library.encryptFolder(current.folder.id, password)) {
                            is CryptoResult.Encrypted -> {
                                ui.request = null
                                val ids = current.folder.videos.map { it.id }.toSet()
                                container.player.removeVideosFromQueue(ids, notice = "列表已加密，播放已停止")
                                container.thumbnails.clear()
                                if (result.failed.isEmpty()) {
                                    "已加密「${current.folder.name}」，共 ${result.count} 个视频（原文件已替换为密文）"
                                } else {
                                    "已加密 ${result.count} 个视频，${result.failed.size} 个失败：${result.failed.first()}"
                                }
                            }
                            is CryptoResult.Failed -> {
                                ui.error = result.message
                                null
                            }
                            else -> null
                        }

                        is CryptoRequest.UnlockVideo -> when (val result = container.library.unlockVideo(current.video.id, password)) {
                            is CryptoResult.Unlocked -> {
                                ui.request = null
                                if (current.playAfter) {
                                    playUnlocked(current.video)
                                    null
                                } else {
                                    "已解锁「${current.video.title}」"
                                }
                            }
                            is CryptoResult.Failed -> {
                                ui.error = result.message
                                null
                            }
                            else -> null
                        }

                        is CryptoRequest.UnlockLegacy -> when (val result = container.library.unlockFolder(current.folder.id, password)) {
                            is CryptoResult.Unlocked -> {
                                ui.request = null
                                onOpenFolder(current.folder.id)
                                "已解锁「${current.folder.name}」，${result.count} 个加密视频（已迁移为按文件加密）"
                            }
                            is CryptoResult.Failed -> {
                                ui.error = result.message
                                null
                            }
                            else -> null
                        }

                        is CryptoRequest.DecryptVideo -> when (val result = container.library.decryptVideo(current.video.id, password)) {
                            is CryptoResult.Decrypted -> {
                                ui.request = null
                                container.thumbnails.clear()
                                "已解除加密「${current.video.title}」，文件已还原为明文"
                            }
                            is CryptoResult.Failed -> {
                                ui.error = result.message
                                null
                            }
                            else -> null
                        }

                        is CryptoRequest.DecryptFolder -> when (val result = container.library.decryptFolder(current.folder.id, password)) {
                            is CryptoResult.Decrypted -> {
                                ui.request = null
                                container.thumbnails.clear()
                                if (result.failed.isEmpty()) {
                                    "已解除加密「${current.folder.name}」，还原 ${result.count} 个视频"
                                } else {
                                    "已还原 ${result.count} 个视频，${result.failed.size} 个密码不匹配保持加密（如：${result.failed.first()}）"
                                }
                            }
                            is CryptoResult.Failed -> {
                                ui.error = result.message
                                null
                            }
                            else -> null
                        }
                    }
                    ui.busy = false
                    if (message != null) toast(message)
                }
            },
        )
    }

    progress?.let { CryptoProgressDialog(it) }
}

@Composable
private fun PasswordDialog(
    request: CryptoRequest,
    busy: Boolean,
    error: String?,
    needsSetup: Boolean,
    folderName: String?,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    val palette = LocalNeuPalette.current
    var password by remember(request) { mutableStateOf("") }
    var confirm by remember(request) { mutableStateOf("") }
    var localError by remember(request) { mutableStateOf<String?>(null) }

    val isEncrypt = request is CryptoRequest.EncryptVideo || request is CryptoRequest.EncryptFolder
    val listLabel = folderName ?: "所属列表"
    val title = when (request) {
        is CryptoRequest.EncryptVideo ->
            if (needsSetup) "设置「$listLabel」的锁定密码" else "加密「${request.video.title}」"
        is CryptoRequest.EncryptFolder ->
            if (needsSetup) "设置「${request.folder.name}」的锁定密码" else "加密「${request.folder.name}」"
        is CryptoRequest.UnlockVideo -> "解锁「${request.video.title}」"
        is CryptoRequest.UnlockLegacy -> "解锁「${request.folder.name}」"
        is CryptoRequest.DecryptVideo -> "解除加密「${request.video.title}」"
        is CryptoRequest.DecryptFolder -> "解除加密「${request.folder.name}」"
    }
    val desc = when (request) {
        is CryptoRequest.EncryptVideo ->
            if (needsSetup) {
                "这个列表还没有锁定密码。设置后，列表里所有加密文件都使用它 —— " +
                    "之后加密、解锁、解除加密任何文件输入的都是这个密码；" +
                    "本次将用它加密「${request.video.title}」。\n\n" +
                    "每个文件仍有独立密钥，单个文件的锁定、删除互不影响。\n\n" +
                    "密码不会保存、也无法找回，忘记密码将无法恢复加密的文件。"
            } else {
                "将用「$listLabel」的锁定密码把这个视频加密成隐藏的密文文件" +
                    "并删除原明文。\n\n需要输入列表的锁定密码确认。"
            }
        is CryptoRequest.EncryptFolder ->
            if (needsSetup) {
                "这个列表还没有锁定密码。设置后，列表里所有加密文件都使用它 —— " +
                    "之后加密、解锁、解除加密任何文件输入的都是这个密码；" +
                    "本次将用它加密列表里所有还没加密的视频。\n\n" +
                    "每个文件仍有独立密钥，单个文件的锁定、删除互不影响。\n\n" +
                    "密码不会保存、也无法找回，忘记密码将无法恢复加密的文件。"
            } else {
                "将用「${request.folder.name}」的锁定密码把列表里每个还没加密的视频分别加密" +
                    "成隐藏的密文文件并删除原明文。\n\n需要输入列表的锁定密码确认。"
            }
        is CryptoRequest.UnlockVideo ->
            "输入「$listLabel」的锁定密码解锁这个文件；列表里的其他文件不受影响。"
        is CryptoRequest.UnlockLegacy ->
            "这是旧版（整列表加密）的锁定状态。输入密码解锁后会把列表迁移为按文件加密，" +
                "旧密码会沿用为列表锁定密码，迁移不改动磁盘上的密文文件。"
        is CryptoRequest.DecryptVideo ->
            "解除加密会把这个视频还原成原来的文件名和明文，并删除密文文件。\n\n" +
                "需要输入所属列表的锁定密码确认。"
        is CryptoRequest.DecryptFolder ->
            "批量解除加密会把列表里每个加密视频还原成明文（它们都用列表的锁定密码加密）。\n\n" +
                "需要输入列表的锁定密码确认。"
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(22.dp),
        containerColor = palette.surface,
        titleContentColor = palette.textPrimary,
        textContentColor = palette.textSecondary,
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(desc, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; localError = null },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    singleLine = true,
                    label = { Text(if (isEncrypt && needsSetup) "设置列表锁定密码（至少 4 位）" else if (isEncrypt) "列表锁定密码" else "密码") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                if (isEncrypt && needsSetup) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = confirm,
                        onValueChange = { confirm = it; localError = null },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { Text("再输入一次密码") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
                val shownError = localError ?: error
                if (!shownError.isNullOrBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = shownError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    val pwd = password
                    if (isEncrypt) {
                        when {
                            pwd.length < 4 -> localError = "密码至少需要 4 位"
                            isEncrypt && needsSetup && pwd != confirm -> localError = "两次输入的密码不一致"
                            else -> onSubmit(pwd)
                        }
                    } else if (pwd.isEmpty()) {
                        localError = "请输入密码"
                    } else {
                        onSubmit(pwd)
                    }
                },
            ) {
                Text(
                    text = when {
                        busy -> "处理中…"
                        isEncrypt -> if (needsSetup) "设置并加密" else "开始加密"
                        else -> when (request) {
                            is CryptoRequest.UnlockVideo, is CryptoRequest.UnlockLegacy -> "解锁"
                            else -> "解除加密"
                        }
                    },
                    color = if (busy) palette.textSecondary else palette.accent,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text("取消", color = palette.textSecondary)
            }
        },
    )
}

@Composable
private fun CryptoProgressDialog(progress: CryptoProgress) {
    val palette = LocalNeuPalette.current
    val actionText = if (progress.action == CryptoAction.ENCRYPT) "正在加密" else "正在解除加密"
    AlertDialog(
        onDismissRequest = {},
        shape = RoundedCornerShape(22.dp),
        containerColor = palette.surface,
        titleContentColor = palette.textPrimary,
        textContentColor = palette.textSecondary,
        title = { Text(actionText, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    text = "${progress.completed} / ${progress.total}" +
                        if (progress.currentName.isNotBlank()) " · ${progress.currentName}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = 2,
                )
                Spacer(Modifier.height(12.dp))
                if (progress.total > 0) {
                    LinearProgressIndicator(
                        progress = { progress.completed.toFloat() / progress.total },
                        modifier = Modifier.fillMaxWidth(),
                        color = palette.accent,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = palette.accent,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "视频文件较大，加密 / 还原需要一些时间；请保持应用在前台，处理完成前不要退出。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
            }
        },
        confirmButton = {},
    )
}
