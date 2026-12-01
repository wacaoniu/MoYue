package com.moyue.reader.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.moyue.reader.data.UpdateChecker
import com.moyue.reader.data.UpdateChecker.ReleaseInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Latest(val version: String) : UpdateState
    data class Available(val info: ReleaseInfo) : UpdateState
    data class Downloading(val read: Long, val total: Long, val viaMirror: Boolean) : UpdateState
    data class Ready(val file: File, val info: ReleaseInfo) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/** 检查更新对话框：当前版本 → 检查（GitHub Releases）→ 下载（带进度）→ 调起系统安装 */
@Composable
fun UpdateDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<UpdateState>(UpdateState.Idle) }

    val currentVersion = remember {
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
    }

    // 下到内部 cache 目录（与系统安装器配合最稳，无需存储权限）
    fun apkFile(info: ReleaseInfo): File = File(context.cacheDir, "updates/MoYue-${info.version}.apk")

    fun canInstallApk(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** 安装前预检：返回不能安装的原因，null 表示可以装 */
    @Suppress("DEPRECATION")
    fun installBlocker(file: File): String? {
        val pm = context.packageManager
        val archive: Array<Signature> = runCatching {
            if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)?.signingInfo?.apkContentsSigners
            } else {
                pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES)?.signatures
            }
        }.getOrNull() ?: return "安装包无法解析（文件可能已损坏），请重新下载"
        val installed: Array<Signature> = runCatching {
            if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
            } else {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
            }
        }.getOrNull() ?: return null // 读不到已装签名就不拦，交给系统安装器
        val same = archive.map { it.toCharsString() }.toSet() == installed.map { it.toCharsString() }.toSet()
        return if (same) null
        else "无法覆盖安装：手机上的墨阅与本安装包签名不一致（可能是早期调试版），需要卸载后重新安装（书架与阅读进度会清空）"
    }

    fun launchInstall(file: File) {
        installBlocker(file)?.let { state = UpdateState.Failed(it); return }
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }.onFailure { state = UpdateState.Failed("无法启动安装：${it.message ?: "未知错误"}") }
    }

    // 从「安装未知应用」设置页返回：已授权就直接接着装，不用再点一次
    var pendingInstall by remember { mutableStateOf<File?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val file = pendingInstall
        pendingInstall = null
        if (file != null && canInstallApk()) launchInstall(file)
    }

    fun openInstallPermission(file: File) {
        pendingInstall = file
        runCatching {
            permissionLauncher.launch(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            )
        }.onFailure {
            pendingInstall = null
            state = UpdateState.Failed("无法打开安装权限设置：${it.message ?: "未知错误"}")
        }
    }

    fun onDownloaded(file: File, info: ReleaseInfo) {
        state = UpdateState.Ready(file, info)
        // 已有安装权限则直接调起安装；否则等用户点「安装」时引导开启
        if (canInstallApk()) launchInstall(file)
    }

    fun check() {
        state = UpdateState.Checking
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { UpdateChecker.check() } }
            result.fold(
                onSuccess = { info ->
                    state = when {
                        info == null -> UpdateState.Failed("发布信息里没有找到安卓安装包")
                        UpdateChecker.isNewer(info.version, currentVersion) -> UpdateState.Available(info)
                        else -> UpdateState.Latest(currentVersion)
                    }
                },
                onFailure = { state = UpdateState.Failed(it.message ?: "网络请求失败，请稍后重试") },
            )
        }
    }

    fun download(info: ReleaseInfo) {
        val dest = apkFile(info)
        // 上次下完且校验通过的包直接装，不重复下载
        if (UpdateChecker.isIntact(dest, info)) {
            onDownloaded(dest, info)
            return
        }
        state = UpdateState.Downloading(0, info.apkSize, viaMirror = false)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val ctx = coroutineContext
                runCatching {
                    UpdateChecker.download(info, dest, isCancelled = { !ctx.isActive }) { read, total, mirror ->
                        state = UpdateState.Downloading(read, total, mirror)
                    }
                    dest
                }
            }
            result.fold(
                onSuccess = { onDownloaded(it, info) },
                onFailure = { state = UpdateState.Failed(it.message ?: "下载失败，请稍后重试") },
            )
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("检查更新") },
        text = {
            Column {
                Text(
                    "当前版本 v$currentVersion",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                when (val s = state) {
                    is UpdateState.Idle -> Text(
                        "更新发布在 GitHub（wacaoniu/MoYue），\n只在点击「检查更新」时联网。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    is UpdateState.Checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("正在检查…")
                    }

                    is UpdateState.Latest -> Text("已是最新版本 v${s.version} ✓")

                    is UpdateState.Available -> {
                        Text(
                            "发现新版本 ${s.info.tag}",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (s.info.notes.isNotBlank()) {
                            Text(
                                s.info.notes,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier
                                    .padding(top = 6.dp)
                                    .heightIn(max = 180.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                        }
                        if (s.info.apkSize > 0) {
                            Text(
                                "安装包大小 ${"%.1f".format(Locale.CHINA, s.info.apkSize / 1024.0 / 1024.0)} MB",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }

                    is UpdateState.Downloading -> {
                        val pct = if (s.total > 0) (s.read * 100 / s.total).toInt() else -1
                        LinearProgressIndicator(
                            progress = { if (pct >= 0) pct / 100f else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            if (s.total > 0) "${mb(s.read)} / ${mb(s.total)} MB（$pct%）"
                            else "已下载 ${mb(s.read)} MB…",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                        // 直连 GitHub 过慢时自动换国内加速镜像，下完按 GitHub 给的 sha256 校验
                        Text(
                            if (s.viaMirror) "GitHub 直连过慢，已切换加速镜像（下载后校验 sha256）"
                            else "正在从 GitHub 下载…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }

                    is UpdateState.Ready -> Text(
                        if (canInstallApk()) "下载完成，如系统安装器未弹出，请点「安装」。"
                        else "下载完成。系统尚未允许墨阅安装应用，请点「安装」并按提示开启权限。"
                    )

                    is UpdateState.Failed -> Column {
                        Text(s.message, color = MaterialTheme.colorScheme.error)
                        Text(
                            "也可以用浏览器打开 github.com/wacaoniu/MoYue/releases 手动查看",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (val s = state) {
                is UpdateState.Idle, is UpdateState.Failed -> TextButton(onClick = ::check) { Text("检查更新") }
                is UpdateState.Available -> TextButton(onClick = { download(s.info) }) { Text("下载并安装") }
                is UpdateState.Downloading -> TextButton(onClick = {}, enabled = false) { Text("下载中…") }
                is UpdateState.Ready -> TextButton(onClick = {
                    if (canInstallApk()) launchInstall(s.file) else openInstallPermission(s.file)
                }) { Text("安装") }
                is UpdateState.Checking, is UpdateState.Latest -> {}
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

private fun mb(bytes: Long): String = "%.1f".format(Locale.CHINA, bytes / 1024.0 / 1024.0)
