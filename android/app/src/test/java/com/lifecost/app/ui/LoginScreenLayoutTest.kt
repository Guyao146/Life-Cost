package com.lifecost.app.ui

import androidx.compose.ui.test.fetchSemanticsNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-xxhdpi")
class LoginScreenLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun loginAndRegistrationControlsDoNotOverlap() {
        compose.setContent {
            LifeCostTheme {
                LoginScreen(
                    initialServer = "https://cost.mcylyr.cn",
                    onLogin = { _, _, _, _ -> Result.success(Unit) },
                    onLoggedIn = {},
                )
            }
        }
        assertVerticalForm("密码", "登录")
        compose.onNodeWithText("还没有账号？立即注册").performClick()
        assertVerticalForm("密码（至少 6 位）", "注册并登录")
    }

    private fun assertVerticalForm(passwordLabel: String, submitLabel: String) {
        val labels = listOf("LifeCost", "你的私人账本", "服务器地址", "邮箱", passwordLabel, submitLabel)
        val bounds = labels.map { label ->
            compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
        }
        bounds.zipWithNext().forEachIndexed { index, (previous, next) ->
            assertTrue(
                "${labels[index]} overlaps ${labels[index + 1]}: $previous then $next",
                previous.bottom <= next.top,
            )
        }
    }
}
