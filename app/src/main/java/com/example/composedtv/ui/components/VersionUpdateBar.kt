package com.example.composedtv.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.composedtv.BuildConfig
import com.example.composedtv.update.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 登录页底部的版本信息行：当前版本号 + 检查更新入口。
 *
 * 交互全部兼容遥控器 D-pad（Surface + focusable + clickable，聚焦时放大并换底色）。
 */
@Composable
fun VersionUpdateBar(
    compact: Boolean = false,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val currentVersion = remember { AppUpdater.normalizeVersion(BuildConfig.VERSION_NAME) }

    var checking by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var pendingUpdate by remember { mutableStateOf<AppUpdater.UpdateInfo?>(null) }

    fun checkUpdate() {
        if (checking || downloading) return
        checking = true
        message = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { AppUpdater.check(currentVersion) }
            checking = false
            when (result) {
                is AppUpdater.CheckResult.Available -> pendingUpdate = result.info
                is AppUpdater.CheckResult.UpToDate -> message = "已是最新版本"
                is AppUpdater.CheckResult.Failed -> message = result.message
            }
        }
    }

    fun startDownload(info: AppUpdater.UpdateInfo) {
        pendingUpdate = null
        downloading = true
        message = "正在下载 V${info.versionName}…"

        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    AppUpdater.downloadApk(context, info) { percent ->
                        // 只在主线程更新文案，避免高频重组
                        scope.launch { message = "正在下载 V${info.versionName}… $percent%" }
                    }
                }
            }
            downloading = false
            result.onSuccess {
                message = null
                // 拉起系统安装器；缺"安装未知应用"权限时 AppUpdater 会跳到系统设置页
                if (!AppUpdater.installApk(context, info.versionName)) {
                    message = "已下载完成，请允许安装未知应用后重试"
                }
            }.onFailure {
                message = "下载失败：${it.message}"
            }
        }
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "V$currentVersion",
                fontSize = if (compact) 11.sp else 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "·",
                fontSize = if (compact) 11.sp else 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
            )
            SmallActionText(
                text = if (checking) "检查中…" else "检查更新",
                enabled = !checking && !downloading,
                compact = compact,
                onClick = { checkUpdate() }
            )
            if (checking || downloading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(if (compact) 12.dp else 14.dp),
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 2.dp
                )
            }
        }

        message?.let {
            Text(
                text = it,
                fontSize = if (compact) 11.sp else 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
            )
        }
    }

    pendingUpdate?.let { info ->
        UpdateAvailableDialog(
            info = info,
            currentVersion = currentVersion,
            onUpdate = { startDownload(info) },
            onDismiss = { pendingUpdate = null }
        )
    }
}

@Composable
private fun SmallActionText(
    text: String,
    enabled: Boolean,
    compact: Boolean,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Surface(
        modifier = Modifier
            .scale(if (isFocused) 1.06f else 1.0f)
            .focusable(enabled = enabled, interactionSource = interactionSource)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            ),
        shape = RoundedCornerShape(6.dp),
        color = if (isFocused) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        contentColor = if (enabled) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            fontSize = if (compact) 11.sp else 13.sp
        )
    }
}

/**
 * 发现新版本弹窗。首个按钮自动获取焦点，遥控器可直接按确定键更新。
 */
@Composable
private fun UpdateAvailableDialog(
    info: AppUpdater.UpdateInfo,
    currentVersion: String,
    onUpdate: () -> Unit,
    onDismiss: () -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(80)
        runCatching { focusRequester.requestFocus() }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 460.dp)
                    .padding(horizontal = 28.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "发现新版本 V${info.versionName}",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "当前版本 V$currentVersion" +
                        (AppUpdater.formatSize(info.sizeBytes).takeIf { it.isNotEmpty() }
                            ?.let { " · $it" } ?: ""),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (info.notes.isNotBlank()) {
                    Text(
                        text = info.notes,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f)
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    DialogButton(
                        text = "立即更新",
                        primary = true,
                        modifier = Modifier.focusRequester(focusRequester),
                        onClick = onUpdate
                    )
                    DialogButton(text = "稍后", primary = false, onClick = onDismiss)
                }
            }
        }
    }
}

@Composable
private fun DialogButton(
    text: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Surface(
        modifier = modifier
            .scale(if (isFocused) 1.05f else 1.0f)
            .focusable(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            ),
        shape = RoundedCornerShape(8.dp),
        color = when {
            primary && isFocused -> MaterialTheme.colorScheme.primary
            primary -> MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
            isFocused -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        contentColor = if (primary) MaterialTheme.colorScheme.onPrimary
        else MaterialTheme.colorScheme.onSurface
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
