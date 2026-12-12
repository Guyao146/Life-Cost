package com.lifecost.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** 登录/注册页：固定云端账本 */
@Composable
fun LoginScreen(
    onLogin: suspend (email: String, password: String, register: Boolean) -> Result<Unit>,
    onLoggedIn: () -> Unit,
    registrationOpen: Boolean,
) {
    var isRegister by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (loading) return
        if (isRegister && registrationOpen && (password.codePointCount(0, password.length) < 8 || password.toByteArray().size > 72)) {
            error = "密码至少 8 个字符，最多 72 个 UTF-8 字节"
            return
        }
        loading = true
        error = ""
        scope.launch {
            onLogin(email.trim(), password, isRegister && registrationOpen)
                .fold({ onLoggedIn() }, { error = friendly(it) })
            loading = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.Top,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EnterBlock {
            // 动画容器中的控件必须由 Column 负责纵向排列。
            Column(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("LifeCost", color = Color.White, fontWeight = FontWeight.Bold,
                    modifier = Modifier.background(BrandBrush, RoundedCornerShape(50))
                        .padding(horizontal = 18.dp, vertical = 10.dp))
                Spacer(Modifier.height(8.dp))
                Text("你的私人账本", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    if (isRegister) "创建你的私人账本" else "登录你的私人账本",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(28.dp))

                OutlinedTextField(
                    value = email, onValueChange = { email = it },
                    label = { Text("邮箱") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = password, onValueChange = { password = it },
                    label = { Text(if (isRegister) "密码（至少 8 个字符）" else "密码") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                Spacer(Modifier.height(16.dp))
                if (error.isNotEmpty()) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(12.dp))
                }
                Button(
                    onClick = { submit() },
                    enabled = !loading && email.isNotBlank() && password.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = MaterialTheme.shapes.small,
                ) {
                    if (loading) CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        color = MaterialTheme.colorScheme.onPrimary,
                    ) else Text(if (isRegister) "注册并登录" else "登录")
                }
                if (registrationOpen) TextButton(
                    onClick = { isRegister = !isRegister; error = "" },
                    enabled = !loading,
                ) {
                    Text(if (isRegister) "已有账号？去登录" else "还没有账号？立即注册")
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    "与 cost.mcylyr.cn 同步，离线也能记账",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private fun friendly(e: Throwable): String {
    val msg = e.message ?: "未知错误"
    return when {
        msg.contains("Failed to connect", true) || msg.contains("ECONNREFUSED", true) ||
            msg.contains("timeout", true) || msg.contains("Unable to resolve", true) ->
            "连不上云端，请检查网络连接"
        msg.contains("401") -> "邮箱或密码错误"
        msg.contains("403") -> "注册已关闭，请联系管理员"
        msg.contains("429") -> "尝试过于频繁，请稍后再试"
        msg.contains("400") -> "请检查邮箱格式、密码或改用已有账号登录"
        else -> msg
    }
}
