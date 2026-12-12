package com.lifecost.app.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun closedRegistrationOnlyShowsCloudLogin() {
        compose.setContent {
            LifeCostTheme {
                LoginScreen(onLogin = { _, _, _ -> Result.success(Unit) }, onLoggedIn = {}, registrationOpen = false)
            }
        }
        compose.onNodeWithText("服务器地址").assertDoesNotExist()
        compose.onNodeWithText("还没有账号？立即注册").assertDoesNotExist()
        assertVerticalForm("密码", "登录")
    }

    @Test
    fun scannerOnlyAcceptsLifeCostChallenges() {
        val id = "a".repeat(43)
        val target = "https://cost.mcylyr.cn/login/qr#$id"
        assertEquals(id, qrLoginId(target))
        assertNull(qrLoginId(target.dropLast(1)))
        assertNull(qrLoginId("$target?other"))
        assertNull(qrLoginId(target.replace(".cn/", ".cn.example.org/")))
        assertNull(qrLoginId(target.replace("https:", "http:")))
    }

    @Test
    fun loginAndRegistrationControlsDoNotOverlap() {
        compose.setContent {
            LifeCostTheme {
                LoginScreen(
                    registrationOpen = true,
                    onLogin = { _, _, _ -> Result.success(Unit) },
                    onLoggedIn = {},
                )
            }
        }
        assertVerticalForm("密码", "登录")
        compose.onNodeWithText("还没有账号？立即注册").performClick()
        assertVerticalForm("密码（至少 8 个字符）", "注册并登录")
    }

    private fun assertVerticalForm(passwordLabel: String, submitLabel: String) {
        val labels = listOf("LifeCost", "你的私人账本", "邮箱", passwordLabel, submitLabel)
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
