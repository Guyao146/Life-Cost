package com.lifecost.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.QrLoginInfo
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import retrofit2.HttpException

private const val INVALID_QR = "二维码无效或已过期，请在网页刷新后重试"
private const val CAMERA_DENIED = "未获得相机权限，无法扫码。可在系统设置中为 LifeCost 开启相机权限。"
private data class PendingLogin(val id: String, val info: QrLoginInfo, val requestedAt: Long)

internal fun qrLoginId(content: String): String? {
    val prefix = ApiFactory.BASE_URL + "login/qr#"
    if (!content.startsWith(prefix)) return null
    return content.removePrefix(prefix).takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) }
}

internal fun QrLoginInfo.qrDeadline(requestedAt: Long): Long? {
    if (status != "scanned" || origin != ApiFactory.BASE_URL.trimEnd('/') ||
        !verificationCode.matches(Regex("[0-9]{6}")) || browser.isBlank()) return null

    val now = SystemClock.elapsedRealtime()
    val ttl = remainingMs ?: runCatching {
        Instant.parse(expiresAt).toEpochMilli() - System.currentTimeMillis()
    }.getOrNull() ?: return null
    if (ttl !in 1L..120_000L) return null
    // 从请求发出时计时，避免网络延迟延长有效期。旧版响应只读取一次系统时间。
    val start = if (remainingMs == null) now else requestedAt
    return (start + ttl).takeIf { it > now }
}

private fun qrError(error: Throwable): String = when ((error as? HttpException)?.code()) {
    401 -> "登录已过期，请退出后重新登录"
    403, 404, 409, 410 -> "二维码已失效或已被使用，请在网页刷新"
    else -> if (error is SerializationException) INVALID_QR else "无法确认授权状态，请检查网络和网页上的登录结果"
}

@Composable
fun QrLoginButton(vm: MainViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var prompt by remember(vm) { mutableStateOf<PendingLogin?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var explainPermission by remember { mutableStateOf(false) }
    fun hasCameraPermission() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val content = result.contents
        val id = content?.let(::qrLoginId)
        if (id == null) {
            busy = false
            if (content != null) message = "请扫描 cost.mcylyr.cn 登录页上的 LifeCost 二维码"
            else if (!hasCameraPermission()) message = CAMERA_DENIED
            return@rememberLauncherForActivityResult
        }
        busy = true
        scope.launch {
            val requestedAt = SystemClock.elapsedRealtime()
            vm.inspectQrLogin(id).fold(
                { prompt = PendingLogin(id, it, requestedAt) },
                { message = qrError(it) },
            )
            busy = false
        }
    }

    fun scan() {
        busy = true
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("扫描 LifeCost 网页登录二维码").setBeepEnabled(false).setOrientationLocked(false))
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scan() else {
            busy = false
            message = CAMERA_DENIED
        }
    }
    IconButton(enabled = !busy && prompt == null, onClick = {
        when {
            !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> message = "此设备没有可用相机"
            hasCameraPermission() -> scan()
            else -> explainPermission = true
        }
    }) { Icon(Icons.Default.QrCodeScanner, contentDescription = "扫一扫登录网页") }

    if (explainPermission) AlertDialog(
        onDismissRequest = { explainPermission = false },
        title = { Text("允许使用相机？") },
        text = { Text("LifeCost 需要相机权限来扫描网页登录二维码。取消后仍可正常记账。") },
        confirmButton = {
            TextButton(onClick = {
                explainPermission = false
                busy = true
                permission.launch(Manifest.permission.CAMERA)
            }) { Text("继续") }
        },
        dismissButton = { TextButton(onClick = { explainPermission = false }) { Text("取消") } },
    )
    prompt?.let { request ->
        QrLoginDialog(request.info, request.requestedAt, onClose = { prompt = null }) { approve ->
            scope.launch {
                message = vm.decideQrLogin(request.id, approve).fold({
                    when {
                        approve && it.status == "approved" -> "已授权，请返回网页查看"
                        !approve && it.status == "rejected" -> "已取消网页登录"
                        else -> "无法确认授权状态，请查看网页登录结果"
                    }
                }, ::qrError)
                prompt = null
            }
        }
    }
    message?.let { QrMessage(it) { message = null } }
}

@Composable
internal fun QrLoginDialog(info: QrLoginInfo, requestedAt: Long, onClose: () -> Unit, onDecide: (Boolean) -> Unit) {
    val deadline = remember(info, requestedAt) { info.qrDeadline(requestedAt) }
    var expired by remember(deadline) { mutableStateOf(false) }
    var submitted by remember(deadline) { mutableStateOf(false) }
    if (deadline == null || expired) {
        QrMessage(INVALID_QR, onClose)
        return
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, deadline) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(deadline - SystemClock.elapsedRealtime())
            if (!submitted) expired = true
        }
    }
    fun submit(approve: Boolean) {
        if (submitted || expired) return
        if (SystemClock.elapsedRealtime() >= deadline) {
            expired = true
            return
        }
        submitted = true
        onDecide(approve)
    }
    AlertDialog(
        onDismissRequest = { submit(false) },
        title = { Text("允许网页登录？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(info.origin)
                Text("浏览器  ${info.browser}")
                Text("核对码  ${info.verificationCode}", style = MaterialTheme.typography.titleLarge)
                Text("仅确认本人发起的登录。请核对电脑网页上的域名和核对码。确认后，该浏览器可查看和修改你的账本与库存。")
            }
        },
        confirmButton = { TextButton(enabled = !submitted, onClick = { submit(true) }) { Text("确认登录") } },
        dismissButton = { TextButton(enabled = !submitted, onClick = { submit(false) }) { Text("拒绝") } },
    )
}

@Composable
private fun QrMessage(message: String, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("网页登录") },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onClose) { Text("知道了") } },
    )
}
