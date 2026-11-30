package com.tyust.course.academic

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.ParcelFileDescriptor
import com.tyust.course.academic.plugin.AcademicProviderRegistry
import com.tyust.course.academic.plugin.GenericAcademicProtocols
import com.tyust.course.academic.plugin.PluginAcademicAdapter
import com.tyust.course.academic.plugin.PluginErrorCode
import com.tyust.course.academic.plugin.PluginJson
import com.tyust.course.academic.plugin.runtime.IPluginHost
import com.tyust.course.academic.plugin.runtime.IPluginResult
import com.tyust.course.academic.plugin.runtime.IPluginSandbox
import com.tyust.course.academic.plugin.runtime.PluginSandboxService
import com.tyust.course.login.PasswordLoginCallback
import com.tyust.course.model.SchoolCatalog
import com.tyust.course.model.SchoolConfig
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24], application = Application::class)
class AcademicHttpUpgradeTest {
    @Before
    fun initialize() {
        AcademicProviderRegistry.initialize(RuntimeEnvironment.getApplication())
    }

    @Test
    fun `nanchang institute of technology catalog entry uses https`() {
        val entry = SchoolCatalog.byId(RuntimeEnvironment.getApplication(), "cat_u_005e8367")!!
        assertEquals("南昌工学院", entry.name)
        assertTrue("Expected https catalog URL, got ${entry.url}", entry.url.startsWith("https://jwxt.ncpu.edu.cn:8088/"))
        assertEquals("https", entry.toSchoolConfig()!!.protocol)
    }

    @Test
    fun `upgradeHttpToHttpsIfRedirected upgrades same-host https redirects and rejects cross-host redirects`() = runBlocking {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val httpServer = MockWebServer()
        val httpsServer = MockWebServer()
        val otherHttps = MockWebServer()
        httpServer.start(InetAddress.getByName("127.0.0.1"), 0)
        httpsServer.useHttps(serverCerts.sslSocketFactory(), false)
        httpsServer.start(InetAddress.getByName("127.0.0.1"), 0)
        otherHttps.useHttps(serverCerts.sslSocketFactory(), false)
        otherHttps.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val school = SchoolConfig("ncpu", "南昌工学院", "localhost:${httpServer.port}", "http").apply {
                academicSystem = "zf"
                basePath = "/jwglxt"
            }
            // Cross-port/host redirect must be rejected.
            httpServer.enqueue(
                MockResponse().setResponseCode(302)
                    .addHeader("Location", "https://localhost:${otherHttps.port}/jwglxt/xtgl/login_slogin.html")
            )
            assertFalse(AcademicGatewayFactory.upgradeHttpToHttpsIfRedirected(school) { probe, session ->
                AcademicHttpTransport(
                    probe,
                    session,
                    OkHttpClient.Builder()
                        .cookieJar(session.cookies)
                        .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build(),
                )
            })
            assertEquals("http", school.protocol)

            // Same host+port 302 HTTP -> HTTPS redirect succeeds and upgrades protocol.
            val sameAuthoritySchool = SchoolConfig("ncpu-same", "南昌工学院", "localhost:${httpsServer.port}", "http").apply {
                academicSystem = "zf"
                basePath = "/jwglxt"
            }
            httpsServer.enqueue(MockResponse().setBody("<form action='/jwglxt/xtgl/login_slogin.html'></form>"))
            assertTrue(AcademicGatewayFactory.upgradeHttpToHttpsIfRedirected(sameAuthoritySchool) { probe, session ->
                val redirectClient = OkHttpClient.Builder()
                    .cookieJar(session.cookies)
                    .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (!req.url.isHttps) {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header("Location", req.url.newBuilder().scheme("https").build().toString())
                                .body("".toResponseBody())
                                .build()
                        } else {
                            chain.proceed(req)
                        }
                    }
                    .build()
                AcademicHttpTransport(probe, session, redirectClient)
            })
            assertEquals("https", sameAuthoritySchool.protocol)
        } finally {
            httpServer.shutdown()
            httpsServer.shutdown()
            otherHttps.shutdown()
        }
    }

    @Test
    fun `password login gateway upgrades http generic zf config on UNTRUSTED_URL and retries login`() {
        val app = RuntimeEnvironment.getApplication()
        val userManager = com.tyust.course.manager.UserManager.getInstance().apply {
            init(app)
            clearLoginState()
            removeCustomSchool("ncpu")
        }
        val school = SchoolConfig("ncpu", "南昌工学院", "jwxt.example.edu.cn:8088", "http").apply {
            academicSystem = "zf"
            basePath = "/jwglxt"
        }
        userManager.addCustomSchool(school)
        val basePkg = AcademicProviderRegistry.knownPackage("org.zf.protocol.zf")!!
        val seenBaseUrls = mutableListOf<String>()
        val sandboxContext = FakeSandboxContext(RuntimeEnvironment.getApplication()) { req ->
            val baseUrl = req.getJSONObject("context").getString("baseUrl")
            seenBaseUrls += baseUrl
            if (baseUrl.startsWith("http://")) {
                PluginJson.error(PluginErrorCode.UNTRUSTED_URL, "请求超出适配声明的网络范围")
            } else {
                PluginJson.success(
                    JSONObject()
                        .put("status", "authenticated")
                        .put("studentName", "学生甲")
                        .put("studentId", "25011040229")
                )
            }
        }
        val sessions = AcademicSessionStore()
        val gateway = AcademicPasswordLoginGateway(
            school,
            createAdapter = { cfg, key ->
                val bound = GenericAcademicProtocols.bind(basePkg, cfg)
                val session = sessions.session(cfg.id, key, cfg.fullBasePath)
                PluginAcademicAdapter(sandboxContext, bound, session)
            },
            upgradeHttpSchool = { cfg ->
                cfg.protocol = "https"
                true
            },
        )
        val events = LinkedBlockingQueue<String>()
        try {
            gateway.login(school, "25011040229", "secret", object : PasswordLoginCallback {
                override fun onSuccess(cookie: String) { events.offer("success") }
                override fun onCaptchaRequired(imageBytes: ByteArray) { events.offer("captcha") }
                override fun onCaptchaInvalid() { events.offer("invalid-captcha") }
                override fun onInvalidCredentials() { events.offer("invalid-credentials") }
                override fun onError(message: String) { events.offer("error:$message") }
                override fun onWebLoginRequired(message: String) { events.offer("web") }
            })
            assertEquals("success", events.poll(5, TimeUnit.SECONDS))
            assertEquals(
                listOf("http://jwxt.example.edu.cn:8088/jwglxt", "https://jwxt.example.edu.cn:8088/jwglxt"),
                seenBaseUrls,
            )
            assertEquals("https", school.protocol)
            assertEquals("学生甲", gateway.studentName)
            userManager.init(app)
            assertEquals("https", userManager.getSchoolById("ncpu")!!.protocol)
        } finally {
            gateway.clearSensitiveState()
            userManager.clearLoginState()
            userManager.removeCustomSchool("ncpu")
        }
    }

    private class FakeSandboxContext(
        base: Context,
        private val reply: (JSONObject) -> JSONObject,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            conn.onServiceConnected(
                ComponentName(this, PluginSandboxService::class.java),
                object : IPluginSandbox.Stub() {
                    override fun execute(input: ParcelFileDescriptor, host: IPluginHost, callback: IPluginResult) {
                        val request = ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
                            val bytes = ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            val deadline = System.nanoTime() + 2_000_000_000L
                            var parsed: JSONObject? = null
                            while (parsed == null && System.nanoTime() < deadline) {
                                val count = stream.read(buffer)
                                if (count > 0) {
                                    bytes.write(buffer, 0, count)
                                    parsed = runCatching { JSONObject(bytes.toString("UTF-8")) }.getOrNull()
                                } else {
                                    Thread.sleep(1)
                                }
                            }
                            checkNotNull(parsed)
                        }
                        val file = File.createTempFile("sandbox-upgrade-", ".json", cacheDir)
                        try {
                            file.writeText(reply(request).toString())
                            callback.complete(
                                request.getJSONObject("context").getString("operationId"),
                                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
                            )
                        } finally {
                            file.delete()
                        }
                    }
                    override fun cancel(operationId: String) {}
                },
            )
            return true
        }
        override fun unbindService(conn: ServiceConnection) {}
    }
}
