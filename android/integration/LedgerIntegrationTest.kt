package com.lifecost.app

import android.graphics.BitmapFactory
import androidx.room.Room
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.lifecost.app.billimport.BillFileReader
import com.lifecost.app.billimport.BillParser
import com.lifecost.app.billimport.ImportPeriod
import com.lifecost.app.billimport.ImportTarget
import com.lifecost.app.billimport.prepare
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.LedgerSession
import com.lifecost.app.data.Repository
import com.lifecost.app.net.ApiEnvelope
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.ApiService
import com.lifecost.app.net.AuthData
import com.lifecost.app.net.AuthRequest
import com.lifecost.app.net.BudgetUpdate
import com.lifecost.app.sync.SyncEngine
import com.lifecost.app.ui.qrLoginId
import java.io.IOException
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LedgerIntegrationTest {
    private class Device(login: AuthData) : LedgerSession {
        override var userId = login.userId
        override var token = login.token
        override var lastSyncTime = "1970-01-01T00:00:00.000Z"
        private val cache = mutableMapOf<String, Double?>()
        override fun cachedBudget(owner: Long, month: String) = cache[month]
        override fun saveBudget(owner: Long, month: String, amount: Double?) { cache[month] = amount }
        override fun clear() { token = ""; userId = 0L }
    }

    private fun ledger() = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries().build()

    private suspend fun Repository.sync() {
        val result = incrementalSync()
        assertTrue(result.toString(), result is SyncEngine.SyncResult.Success)
        assertEquals(0, pendingCount())
    }

    private val request = AuthRequest("integration@example.test", "local-integration")

    private fun withBackend(test: suspend (Retrofit, ApiService) -> Unit) = runBlocking {
        val fixture = ProcessBuilder("node", requireNotNull(System.getProperty("lifecost.fixture")))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val origin = fixture.inputStream.bufferedReader().readLine()
            require(origin?.matches(Regex("""http://127\.0\.0\.1:\d+""")) == true) { "请先在 backend 运行 npm ci" }
            val retrofit = Retrofit.Builder().baseUrl("$origin/")
                .addConverterFactory(ApiFactory.json.asConverterFactory("application/json".toMediaType()))
                .build()
            test(retrofit, retrofit.create(ApiService::class.java))
        } finally {
            fixture.outputStream.close()
            if (!fixture.waitFor(10, TimeUnit.SECONDS)) fixture.destroyForcibly()
        }
    }

    @Serializable
    private data class BrowserQr(val id: String, val claimKey: String, val image: String, val verificationCode: String)

    @Serializable
    private data class PollResult(val status: String, val token: String? = null, val userId: Long? = null)

    private interface BrowserApi {
        @POST("api/auth/qr/create")
        suspend fun create(@Body body: Map<String, String>): ApiEnvelope<BrowserQr>

        @POST("api/auth/qr/poll")
        suspend fun poll(@Body claim: Map<String, String>): Response<ApiEnvelope<PollResult>>
    }

    private fun scanLoginId(image: String): String {
        val prefix = "data:image/png;base64,"
        assertTrue(image.startsWith(prefix))
        val png = Base64.getDecoder().decode(image.removePrefix(prefix))
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val content = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        return requireNotNull(qrLoginId(content)) { "手机端无法识别网页登录二维码" }
    }

    @Test(timeout = 90000)
    fun qrLoginRequiresPhoneApprovalAndCanOnlyBeClaimedOnce() = withBackend { retrofit, api ->
        val browser = retrofit.create(BrowserApi::class.java)
        val session = Device(api.register(request).data!!)
        val db = ledger()
        try {
            val phone = Repository(api, db, session, session.userId)
            for (approve in listOf(false, true)) {
                val created = browser.create(emptyMap())
                assertEquals(0, created.code)
                val qr = requireNotNull(created.data)
                val id = scanLoginId(qr.image)
                assertTrue("解码结果与浏览器会话不一致", id == qr.id)
                val claim = mapOf("id" to qr.id, "claimKey" to qr.claimKey)
                suspend fun poll(expected: String): PollResult {
                    val response = browser.poll(claim)
                    assertEquals(200, response.code())
                    val envelope = requireNotNull(response.body())
                    assertEquals(0, envelope.code)
                    val result = requireNotNull(envelope.data)
                    assertEquals(expected, result.status)
                    if (expected != "approved") assertTrue(result.token == null && result.userId == null)
                    return result
                }

                poll("waiting")
                val info = phone.inspectQrLogin(id).getOrThrow()
                assertEquals("scanned", info.status)
                assertEquals(ApiFactory.BASE_URL.trimEnd('/'), info.origin)
                assertTrue(info.verificationCode.matches(Regex("[0-9]{6}")))
                assertTrue("手机与网页核对码不一致", qr.verificationCode == info.verificationCode)
                poll("scanned")

                val expected = if (approve) "approved" else "rejected"
                assertEquals(expected, phone.decideQrLogin(id, approve).getOrThrow().status)
                val result = poll(expected)
                if (!approve) continue
                val token = requireNotNull(result.token)
                assertTrue(token.isNotBlank() && token != session.token)
                assertEquals(session.userId, requireNotNull(result.userId))
                val accounts = api.accounts("Bearer ${session.token}").data!!
                assertTrue(accounts.isNotEmpty())
                assertEquals(accounts, api.accounts("Bearer $token").data)
                assertEquals(410, browser.poll(claim).code())
            }
        } finally {
            db.close()
        }
    }

    @Test(timeout = 90000)
    fun offlineBillImportSyncsOriginalDateAndReplayCannotReviveDeletedBills() = withBackend { retrofit, api ->
        val firstDb = ledger()
        val secondDb = ledger()
        try {
            val firstSession = Device(api.register(request).data!!)
            val secondSession = Device(api.login(request).data!!)
            val first = Repository(api, firstDb, firstSession, firstSession.userId)
            val second = Repository(api, secondDb, secondSession, secondSession.userId)
            first.sync()
            second.sync()

            val client = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
            val offlineApi = retrofit.newBuilder().client(client).build().create(ApiService::class.java)
            val offline = Repository(offlineApi, firstDb, firstSession, firstSession.userId)
            val csv = """
                交易时间,交易类型,交易对方,商品,收/支,金额(元),当前状态,交易单号
                2024-03-01 12:30:00,商户消费,食堂,午餐,支出,18.00,支付成功,20240301001
                2024-02-29 00:05:00,商户消费,便利店,牛奶,支出,6.35,支付成功,20240229001
            """.trimIndent()
            fun document() = BillParser.parse(BillFileReader.read(csv.byteInputStream())).prepare(firstSession.userId)
            val day = LocalDate.of(2024, 2, 29)
            val period = ImportPeriod(day, day)
            val preview = offline.billImports.preview(document(), period)
            assertEquals(1, preview.outside)
            val selected = preview.safeIds("expense")
            val target = ImportTarget(
                account = offline.observeAccounts().first().single { it.type == "wechat" }.syncId,
                expense = offline.observeCategories().first().first { it.type == "expense" }.syncId,
                income = null,
            )
            assertEquals(1, offline.billImports.commit(preview, selected, target).inserted)
            val failure = offline.incrementalSync()
            assertTrue(failure is SyncEngine.SyncResult.Failure && failure.retryable)
            assertEquals(day.toString(), firstDb.transactionDao().getPending().single().date)

            first.sync()
            second.sync()
            val bill = second.observeTransactions(null, null, 0, 0, null).first().single()
            assertEquals(day.toString(), bill.date)
            assertEquals("2024-02-28T16:05:00.000Z", bill.createdAt)
            assertEquals(6.35, bill.amount, 0.0)
            assertEquals(selected.single(), bill.syncId)

            suspend fun assertReplaySkipped(device: Repository) {
                assertEquals(1, device.billImports.preview(document(), period).duplicates)
                // 即便提交同步前打开的旧预览，也不能覆盖已有交易或撤销删除。
                assertEquals(0, device.billImports.commit(preview, selected, target).inserted)
                assertEquals(0, device.pendingCount())
            }
            assertReplaySkipped(second)
            second.deleteTransaction(bill.localId)
            second.sync()
            first.sync()
            assertReplaySkipped(first)
            assertTrue(first.observeTransactions(null, null, 0, 0, null).first().isEmpty())
            assertEquals(bill.syncId, first.observeDeleted().first().single().syncId)
        } finally {
            firstDb.close()
            secondDb.close()
        }
    }

    @Test(timeout = 90000)
    fun twoDevicesCanExchangeOfflineRecordsAndRestoreThem() = withBackend { _, api ->
        val firstDb = ledger()
        val secondDb = ledger()
        try {
            val firstSession = Device(api.register(request).data!!)
            val secondSession = Device(api.login(request).data!!)
            val first = Repository(api, firstDb, firstSession, firstSession.userId)
            val second = Repository(api, secondDb, secondSession, secondSession.userId)
            first.sync()
            second.sync()
            first.addAccount("差旅卡", "card", 300.0)
            assertTrue(first.addCategory("出差", "expense", "#336699"))
            assertTrue(first.addItemCategory("试用品", "📦", "#ff8844"))
            val account = first.observeAccounts().first().single { it.name == "差旅卡" }
            val category = first.observeCategories().first().single { it.name == "出差" }
            val group = first.observeItemCategories().first().single { it.name == "试用品" }
            first.addTransaction(account.id, category.id, "expense", 29.55, "#项目 火车票", "2026-12-01")
            first.addItem(group.id, "牛奶", 3.0, "瓶", "冰箱", null, 1.0, "")
            first.checkItem(first.observeItems().first().single().localId, 2.0, "2026-12-01")
            assertEquals(6, first.pendingCount())
            first.sync()
            second.sync()
            val bill = second.observeTransactions(null, null, 0, 0, null).first().single()
            assertEquals("差旅卡", bill.accountName)
            assertEquals("出差", bill.categoryName)
            assertEquals(270.45, second.observeAccounts().first().single { it.id == bill.accountId }.balance, 0.0)
            val item = second.observeItems().first().single()
            assertEquals("试用品", item.categoryName)
            assertEquals(2.0, second.itemCheckHistory(item.id).single().quantity, 0.0)
            second.deleteTransaction(bill.localId)
            second.deleteItem(item.localId)
            second.sync()
            first.sync()
            val trash = first.observeDeleted().first()
            assertEquals(2, trash.size)
            trash.forEach { assertTrue(first.restore(it)) }
            first.sync()
            second.sync()
            assertTrue(second.observeDeleted().first().isEmpty())
            assertEquals(1, second.itemCheckHistory(item.id).size)
            first.addItem(item.categoryId, "苹果", 5.0, "个", "", null, 1.0, "")
            val offline = first.observeItems().first().single { it.name == "苹果" }
            first.checkItem(offline.localId, 4.0, "2026-12-02")
            first.deleteItem(offline.localId)
            first.sync()
            second.sync()
            assertTrue(second.restore(second.observeDeleted().first().single()))
            second.sync()
            first.sync()
            for (device in listOf(first, second)) {
                val restored = device.observeItems().first().single { it.name == "苹果" }
                assertEquals(4.0, restored.quantity, 0.0)
                assertEquals(4.0, device.itemCheckHistory(restored.id).single().quantity, 0.0)
            }
            assertEquals(120.25, first.budget("2026-12", BudgetUpdate(120.25)))
            assertEquals(120.25, second.budget("2026-12"))
            assertNull(second.budget("2026-12", BudgetUpdate(null)))
            assertNull(first.budget("2026-12"))
            first.changePassword(request.password, "new-integration")
            assertEquals("", firstSession.token)
            assertTrue(second.incrementalSync() is SyncEngine.SyncResult.Failure)
            val changed = api.login(request.copy(password = "new-integration")).data!!
            val logout = api.logout("Bearer ${changed.token}")
            assertEquals(200, logout.code())
        } finally {
            firstDb.close()
            secondDb.close()
        }
    }
}
