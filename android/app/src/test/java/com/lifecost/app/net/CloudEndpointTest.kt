package com.lifecost.app.net

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudEndpointTest {
    @Test
    fun firstLoginAndSubsequentRequestsAlwaysUseTheCloud() = runBlocking {
        // 在传输之前记录 Retrofit 生成的真实请求，不连接生产站点。
        val urls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            urls.add(request.url.toString())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }
        val api = ApiFactory.create(client)
        val credentials = AuthRequest("test@example.test", "example")
        val auth = "Bearer test"
        val id = "a".repeat(43)
        api.login(credentials)
        api.status()
        api.register(credentials)
        api.fullSync(auth)
        api.pull(auth, PullRequest("1970-01-01T00:00:00.000Z"))
        api.push(auth, PushRequest())
        api.inspectQrLogin(auth, QrLoginRequest(id))
        api.decideQrLogin(auth, QrLoginDecision(id, true))

        val paths = listOf("auth/login", "auth/status", "auth/register", "sync", "sync/pull", "sync/push",
            "auth/qr/inspect", "auth/qr/decide")
        assertEquals(paths.map { "https://cost.mcylyr.cn/api/$it" }, urls)
    }
}
