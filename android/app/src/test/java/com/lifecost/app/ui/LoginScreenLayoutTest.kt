package com.lifecost.app.ui

import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.QrLoginInfo
import java.time.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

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
        assertNull(qrLoginId(target.replace("login/qr", "qr-login")))
        assertNull(qrLoginId(target.dropLast(1) + "+"))
        assertNull(qrLoginId(target + "\n"))
    }

    private val scanned = QrLoginInfo(
        status = "scanned", expiresAt = "2000-01-01T00:00:00Z", verificationCode = "012345",
        origin = "https://cost.mcylyr.cn", browser = "Firefox", remainingMs = 60_000,
    )

    private fun showScan(info: QrLoginInfo = scanned): List<Boolean> {
        val decisions = mutableListOf<Boolean>()
        val requestedAt = SystemClock.elapsedRealtime()
        compose.setContent {
            LifeCostTheme {
                QrLoginDialog(info, requestedAt, onClose = {}) { decisions.add(it) }
            }
        }
        return decisions
    }

    @Test
    fun scanRequiresExplicitConfirmationAndLocksBothActions() {
        val decisions = showScan()
        compose.onNodeWithText(scanned.origin).assertIsDisplayed()
        compose.onNodeWithText("Firefox", substring = true).assertIsDisplayed()
        compose.onNodeWithText("012345", substring = true).assertIsDisplayed()
        compose.onNodeWithText("本人发起", substring = true).assertIsDisplayed()
        assertTrue(decisions.isEmpty())
        compose.onNodeWithText("确认登录").performClick().assertIsNotEnabled()
        compose.onNodeWithText("拒绝").assertIsNotEnabled()
        assertEquals(listOf(true), decisions)
    }

    @Test
    fun rejectionCannotBeFollowedByApproval() {
        val decisions = showScan()
        compose.onNodeWithText("拒绝").performClick()
        compose.onNodeWithText("确认登录").assertIsNotEnabled()
        assertEquals(listOf(false), decisions)
    }

    @Test
    fun dismissingScanRejectsLogin() {
        val decisions = showScan()
        compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()).onBackPressed() }
        assertEquals(listOf(false), decisions)
    }

    @Test
    fun openScanExpiresWithoutSendingADecision() {
        val decisions = showScan(scanned.copy(remainingMs = 5_000))
        compose.onNodeWithText("确认登录").assertIsEnabled()
        compose.mainClock.advanceTimeBy(5_100)
        compose.onNodeWithText("确认登录").assertDoesNotExist()
        compose.onNodeWithText("已过期", substring = true).assertIsDisplayed()
        assertTrue(decisions.isEmpty())
    }

    @Test
    fun invalidScanDetailsAndExpiredResponsesCannotBeApproved() {
        val start = SystemClock.elapsedRealtime()
        assertEquals(start + 60_000, scanned.qrDeadline(start))
        assertNull(scanned.qrDeadline(start - 60_000))
        assertNull(scanned.copy(status = "approved").qrDeadline(start))
        assertNull(scanned.copy(origin = "https://cost.mcylyr.cn.example.org").qrDeadline(start))
        assertNull(scanned.copy(verificationCode = "12x456").qrDeadline(start))
        val future = Instant.ofEpochMilli(System.currentTimeMillis() + 60_000).toString()
        for (ttl in listOf(-1L, 0L, 120_001L)) {
            assertNull(scanned.copy(remainingMs = ttl, expiresAt = future).qrDeadline(start))
        }
        val decisions = showScan(scanned.copy(origin = ""))
        compose.onNodeWithText("确认登录").assertDoesNotExist()
        assertTrue(decisions.isEmpty())
    }

    @Test
    fun legacyScanRequiresExplicitOriginAndValidExpiry() {
        val future = Instant.ofEpochMilli(System.currentTimeMillis() + 60_000).toString()
        val response = """{
            "status":"scanned","expiresAt":"$future","verificationCode":"012345","origin":"${scanned.origin}"
        }"""
        assertThrows(SerializationException::class.java) {
            ApiFactory.json.decodeFromString<QrLoginInfo>(response.replace("origin", "unknown"))
        }
        val legacy = ApiFactory.json.decodeFromString<QrLoginInfo>(response)
        val start = SystemClock.elapsedRealtime()
        assertNull(legacy.remainingMs)
        assertNotNull(legacy.qrDeadline(start))
        assertNull(legacy.copy(expiresAt = "invalid").qrDeadline(start))
        assertNull(legacy.copy(expiresAt = Instant.EPOCH.toString()).qrDeadline(start))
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
