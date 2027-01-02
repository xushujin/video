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

/**
 * 加密相关弹窗请求。
 *
 * 密码流程（与需求一致）：
 * - 首次加密前先 [SetPassword] 设置列表密码；
 * - 之后加密整列表 / 单个文件都**不需要弹窗**，直接用列表密码（见 HomeScreen 的直接调用）；
 * - 只有 [UnlockVideo] / [UnlockLegacy] / [DecryptVideo] / [DecryptFolder] 需要输入密码。
 */
sealed interface CryptoRequest {
    /** 首次给列表设置密码（双栏确认）。 */
    data class SetPassword(val folder: VideoFolder) : CryptoRequest

    /** 解锁被锁定的列表（列表级锁定，与文件加密无关）。 */
    data class UnlockList(val folder: VideoFolder) : CryptoRequest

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
        val requestFolder = when (request) {
            is CryptoRequest.SetPassword -> request.folder
            is CryptoRequest.UnlockList -> request.folder
            is CryptoRequest.UnlockLegacy -> request.folder
            is CryptoRequest.DecryptFolder -> request.folder
            is CryptoRequest.UnlockVideo -> folders.firstOrNull { it.id == request.video.folderId }
            is CryptoRequest.DecryptVideo -> folders.firstOrNull { it.id == request.video.folderId }
        }
        PasswordDialog(
            request = request,
            busy = ui.busy,
            error = ui.error,
            folderName = requestFolder?.name,
            onDismiss = ui::close,
            onSubmit = { password ->
                val current = ui.request ?: return@PasswordDialog
                ui.busy = true
                ui.error = null
                scope.launch {
                    // 任何底层异常（密钥库 / 文件读写等）都转成弹窗错误，避免协程异常把 App 带崩
                    val message: String? = try {
                        when (current) {
                        is CryptoRequest.SetPassword -> when (val result = container.library.setFolderPassword(current.folder.id, password)) {
                            is CryptoResult.PasswordSet -> {
                                ui.request = null
                                "已设置「${current.folder.name}」的密码，现在可以加密文件或锁定列表了"
                            }
                            is CryptoResult.Failed -> {
                                ui.error = result.message
                                null
                            }
                            else -> null
                        }

                        is CryptoRequest.UnlockList -> when (val result = container.library.unlockList(current.folder.id, password)) {
                            is CryptoResult.ListUnlocked -> {
                                ui.request = null
                                onOpenFolder(current.folder.id)
                                if (result.unlockedFiles > 0) {
                                    "已解锁列表「${current.folder.name}」，并解锁了 ${result.unlockedFiles} 个加密文件"
                                } else {
                                    "已解锁列表「${current.folder.name}」"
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
                    } catch (t: Throwable) {
                        ui.error = "操作失败：${t.message ?: "未知错误"}"
                        null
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
    folderName: String?,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    val palette = LocalNeuPalette.current
    var password by remember(request) { mutableStateOf("") }
    var confirm by remember(request) { mutableStateOf("") }
    var localError by remember(request) { mutableStateOf<String?>(null) }

    val isSetup = request is CryptoRequest.SetPassword
    val listLabel = folderName ?: "所属列表"
    val title = when (request) {
        is CryptoRequest.SetPassword -> "设置「${request.folder.name}」的密码"
        is CryptoRequest.UnlockList -> "解锁列表「${request.folder.name}」"
        is CryptoRequest.UnlockVideo -> "解锁「${request.video.title}」"
        is CryptoRequest.UnlockLegacy -> "解锁「${request.folder.name}」"
        is CryptoRequest.DecryptVideo -> "解除加密「${request.video.title}」"
        is CryptoRequest.DecryptFolder -> "解除加密「${request.folder.name}」"
    }
    val desc = when (request) {
        is CryptoRequest.SetPassword ->
            "设置后，这个密码既用于锁定/解锁列表，也用于加密/解锁列表里的文件：\n" +
                "• 加密文件（单个或整个列表）时免密直接使用它；\n" +
                "• 锁定列表、解锁列表、解锁文件、解除加密时都要输入它。\n\n" +
                "密码不会保存、也无法找回，忘记密码将无法恢复加密的文件。"
        is CryptoRequest.UnlockList ->
            "输入这个列表的密码，解锁列表并查看其中的文件；列表里已加密的文件也会一并用这个密码解锁。"
        is CryptoRequest.UnlockVideo ->
            "输入「$listLabel」的密码解锁这个文件；列表里的其他文件不受影响。"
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
                    label = { Text(if (isSetup) "设置密码（至少 4 位）" else "列表密码") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                if (isSetup) {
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
                    when {
                        isSetup && pwd.length < 4 -> localError = "密码至少需要 4 位"
                        isSetup && pwd != confirm -> localError = "两次输入的密码不一致"
                        !isSetup && pwd.isEmpty() -> localError = "请输入密码"
                        else -> onSubmit(pwd)
                    }
                },
            ) {
                Text(
                    text = when {
                        busy -> "处理中…"
                        isSetup -> "设置密码"
                        request is CryptoRequest.UnlockVideo ||
                            request is CryptoRequest.UnlockLegacy ||
                            request is CryptoRequest.UnlockList -> "解锁"
                        else -> "解除加密"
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
