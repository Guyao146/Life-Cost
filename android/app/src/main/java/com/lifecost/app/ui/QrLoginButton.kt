package com.lifecost.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.QrLoginInfo
import kotlinx.coroutines.launch
import retrofit2.HttpException

internal fun qrLoginId(content: String): String? {
    val prefix = ApiFactory.BASE_URL + "login/qr#"
    if (!content.startsWith(prefix)) return null
    return content.removePrefix(prefix).takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) }
}

private fun qrError(error: Throwable): String = when ((error as? HttpException)?.code()) {
    401 -> "登录已过期，请退出后重新登录"
    403, 404, 409, 410 -> "二维码已失效或已被使用，请在网页刷新"
    else -> "无法确认授权状态，请检查网络和网页上的登录结果"
}

@Composable
fun QrLoginButton(vm: MainViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var prompt by remember { mutableStateOf<Pair<String, QrLoginInfo>?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun decide(approve: Boolean) {
        val id = prompt?.first ?: return
        if (busy) return
        busy = true
        scope.launch {
            message = vm.decideQrLogin(id, approve).fold(
                { if (it.status == "approved") "已授权，请返回网页查看" else "已取消网页登录" },
                ::qrError,
            )
            prompt = null
            busy = false
        }
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val content = result.contents ?: return@rememberLauncherForActivityResult
        val id = qrLoginId(content)
        if (id == null) {
            message = "请扫描 cost.mcylyr.cn 登录页上的 LifeCost 二维码"
        } else {
            busy = true
            scope.launch {
                vm.inspectQrLogin(id).fold({ info ->
                    if (info.status == "scanned" && info.origin == ApiFactory.BASE_URL.trimEnd('/')) {
                        prompt = id to info
                    } else message = "二维码已失效，请刷新后重试"
                }, { message = qrError(it) })
                busy = false
            }
        }
    }

    fun scan() {
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("扫描 LifeCost 网页登录二维码").setBeepEnabled(false).setOrientationLocked(false))
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scan() else message = "扫码需要相机权限，可在系统设置中为 LifeCost 开启"
    }
    IconButton(enabled = !busy, onClick = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            scan()
        } else permission.launch(Manifest.permission.CAMERA)
    }) { Icon(Icons.Default.QrCodeScanner, contentDescription = "扫一扫登录网页") }

    prompt?.second?.let { info ->
        AlertDialog(
            onDismissRequest = { decide(false) },
            title = { Text("允许网页登录？") },
            text = { Text("${info.origin}\n${info.browser}\n\n核对码  ${info.verificationCode}\n\n请核对自己电脑上显示的数字。确认后，该浏览器可查看和修改你的账本与库存。") },
            confirmButton = { TextButton(enabled = !busy, onClick = { decide(true) }) { Text("确认登录") } },
            dismissButton = { TextButton(enabled = !busy, onClick = { decide(false) }) { Text("拒绝") } },
        )
    }
    if (message.isNotEmpty()) AlertDialog(
        onDismissRequest = { message = "" },
        title = { Text("网页登录") },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = { message = "" }) { Text("知道了") } },
    )
}
