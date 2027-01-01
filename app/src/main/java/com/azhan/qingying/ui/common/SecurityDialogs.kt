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
import com.azhan.qingying.ui.theme.LocalNeuPalette
import kotlinx.coroutines.launch

/** 加密相关弹窗请求。 */
sealed interface CryptoRequest {
    data class Encrypt(val folder: VideoFolder) : CryptoRequest
    data class Unlock(val folder: VideoFolder, val openAfter: Boolean = false) : CryptoRequest
    data class Decrypt(val folder: VideoFolder) : CryptoRequest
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

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    if (progress == null) ui.request?.let { request ->
        PasswordDialog(
            request = request,
            busy = ui.busy,
            error = ui.error,
            onDismiss = ui::close,
            onSubmit = { password ->
                val current = ui.request ?: return@PasswordDialog
                ui.busy = true
                ui.error = null
                scope.launch {
                    val message: String? = when (current) {
                        is CryptoRequest.Encrypt -> when (val result = container.library.encryptFolder(current.folder.id, password)) {
                            is CryptoResult.Encrypted -> {
                                ui.request = null
                                val ids = current.folder.videos.map { it.id }.toSet()
                                container.player.removeVideosFromQueue(ids, notice = "列表已加密，播放已停止")
                                // 内存里还留着明文的缩略图缓存，加密后立刻清掉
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

                        is CryptoRequest.Unlock -> when (val result = container.library.unlockFolder(current.folder.id, password)) {
                            is CryptoResult.Unlocked -> {
                                ui.request = null
                                if (current.openAfter) onOpenFolder(current.folder.id)
                                "已解锁「${current.folder.name}」，共 ${result.count} 个视频"
                            }
                            is CryptoResult.Failed -> {
                                ui.error = result.message
                                null
                            }
                            else -> null
                        }

                        is CryptoRequest.Decrypt -> when (val result = container.library.decryptFolder(current.folder.id, password)) {
                            is CryptoResult.Decrypted -> {
                                ui.request = null
                                container.thumbnails.clear()
                                if (result.failed.isEmpty()) {
                                    "已解除加密「${current.folder.name}」，还原 ${result.count} 个视频"
                                } else {
                                    "已还原 ${result.count} 个视频，仍有 ${result.failed.size} 个未还原（列表保持加密）：${result.failed.first()}"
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
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    val palette = LocalNeuPalette.current
    var password by remember(request) { mutableStateOf("") }
    var confirm by remember(request) { mutableStateOf("") }
    var localError by remember(request) { mutableStateOf<String?>(null) }

    val isEncrypt = request is CryptoRequest.Encrypt
    val title = when (request) {
        is CryptoRequest.Encrypt -> "加密「${request.folder.name}」"
        is CryptoRequest.Unlock -> "解锁「${request.folder.name}」"
        is CryptoRequest.Decrypt -> "解除加密「${request.folder.name}」"
    }
    val desc = when (request) {
        is CryptoRequest.Encrypt ->
            "将用 AES-256 加密目录里的视频文件，并把它们改成隐藏的密文文件；" +
                "原文件名会被隐藏。\n\n密码不会保存、也无法找回，忘记密码将无法恢复这些视频文件。"
        is CryptoRequest.Unlock ->
            "输入密码后才会在应用内显示并播放这个加密列表的视频。"
        is CryptoRequest.Decrypt ->
            "解除加密会把视频文件还原成原来的文件名和明文并删除密文文件。\n\n" +
                "需要输入当前密码确认。"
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
                    label = { Text(if (isEncrypt) "设置密码（至少 4 位）" else "密码") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                if (isEncrypt) {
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
                            pwd != confirm -> localError = "两次输入的密码不一致"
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
                        isEncrypt -> "开始加密"
                        request is CryptoRequest.Unlock -> "解锁"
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
