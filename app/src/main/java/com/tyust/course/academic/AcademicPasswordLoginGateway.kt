package com.tyust.course.academic

import com.tyust.course.login.PasswordLoginCallback
import com.tyust.course.login.PasswordLoginGateway
import com.tyust.course.model.SchoolConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Bridges the new suspend adapter to the existing login screen contract. */
class AcademicPasswordLoginGateway internal constructor(
    private val school: SchoolConfig,
    private val createAdapter: (SchoolConfig, String) -> AcademicProtocolAdapter,
    private val upgradeHttpSchool: suspend (SchoolConfig) -> Boolean = { AcademicGatewayFactory.upgradeHttpToHttpsIfRedirected(it) }
) : PasswordLoginGateway {
    internal constructor(school: SchoolConfig, createAdapter: (SchoolConfig, String) -> AcademicProtocolAdapter) :
        this(school, createAdapter, { AcademicGatewayFactory.upgradeHttpToHttpsIfRedirected(it) })
    constructor(school: SchoolConfig) : this(school, AcademicGatewayFactory::create)
    @Volatile private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var adapter: AcademicProtocolAdapter? = null
    var studentName: String = ""
        private set
    var studentId: String = ""
        private set
    var completedPlugin: com.tyust.course.academic.plugin.PluginAcademicAdapter? = null
        private set

    override fun login(school: SchoolConfig, username: String, password: String, callback: PasswordLoginCallback) {
        clearSensitiveState()
        studentName = ""; studentId = ""
        completedPlugin = null
        // Keep this key identical to UserManager.currentAccountStorageKey's
        // sanitized school::username representation.
        val key = AcademicGatewayFactory.accountKey(school, username)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val requestScope = scope
        requestScope.launch {
            val result = loginResult {
                if (school.academicSystem == AcademicSystem.AUTO.id && !com.tyust.course.academic.plugin.AcademicProviderRegistry.hasBinding(school) && AcademicGatewayFactory.detect(school, key) == null)
                    throw AcademicException(AcademicStatus.PAGE_CHANGED, "无法识别教务系统，请在学校配置中手动选择")
                var created = createAdapter(school, key)
                currentCoroutineContext().ensureActive()
                adapter = created
                try {
                    created.login(Credentials(username, password))
                } catch (e: AcademicException) {
                    val pluginId = (created as? com.tyust.course.academic.plugin.PluginAcademicAdapter)?.pinned?.manifest?.id
                    if (e.status == AcademicStatus.UNTRUSTED_URL &&
                        school.protocol.equals("http", ignoreCase = true) &&
                        pluginId in com.tyust.course.academic.plugin.GenericAcademicProtocols.providers.values &&
                        upgradeHttpSchool(school)
                    ) {
                        // Persist silently recovered HTTPS upgrades (e.g. from SessionRenewer) too.
                        runCatching { com.tyust.course.manager.UserManager.getInstance().updateSchoolConfig(school) }
                        runCatching { (created as? AcademicCaptchaLogin)?.clearLoginState() }
                        created = createAdapter(school, key)
                        currentCoroutineContext().ensureActive()
                        adapter = created
                        created.login(Credentials(username, password))
                    } else {
                        throw e
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (scope !== requestScope) return@launch
            val current = adapter
            if (current != null) deliver(current, result, callback)
            else callback.onError(result.message.ifBlank { "登录初始化失败，请重新选择教务系统" })
        }
    }

    override fun submitCaptcha(captchaCode: String, callback: PasswordLoginCallback) {
        val current = adapter ?: return callback.onError("登录会话已失效，请重新登录")
        val captchaLogin = current as? AcademicCaptchaLogin
            ?: return callback.onError("登录会话已失效，请重新登录")
        val requestScope = scope
        requestScope.launch {
            val result = loginResult { captchaLogin.submitCaptcha(captchaCode.trim()) }
            currentCoroutineContext().ensureActive()
            if (scope === requestScope && adapter === current) deliver(current, result, callback, submittingCaptcha = true)
        }
    }

    override fun refreshCaptcha(callback: (ByteArray?) -> Unit) {
        val current = adapter as? AcademicCaptchaLogin ?: return callback(null)
        val requestScope = scope
        requestScope.launch {
            val image = try { current.refreshCaptcha()?.image }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { null }
            currentCoroutineContext().ensureActive()
            if (scope === requestScope && adapter === current) callback(image)
        }
    }

    private suspend fun loginResult(block: suspend () -> LoginResult): LoginResult = try { block() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: AcademicException) { LoginResult(e.status, message = e.message.orEmpty()) }
        catch (_: Exception) { LoginResult(AcademicStatus.PAGE_CHANGED, message = "登录失败，请重新登录或使用教务网页登录") }

    private fun deliver(current: AcademicProtocolAdapter, result: LoginResult, callback: PasswordLoginCallback, submittingCaptcha: Boolean = false) {
        if (result.status !in setOf(AcademicStatus.CAPTCHA_REQUIRED, AcademicStatus.HUMAN_VERIFICATION_REQUIRED)) (current as? AcademicCaptchaLogin)?.clearLoginState()
        when (result.status) {
            AcademicStatus.SUCCESS -> {
                completedPlugin = current as? com.tyust.course.academic.plugin.PluginAcademicAdapter
                studentName = result.studentName; studentId = result.studentId
                callback.onSuccess((current as? SessionBackedAdapter)?.cookieHeader().orEmpty())
            }
            AcademicStatus.INVALID_CREDENTIALS -> callback.onInvalidCredentials()
            AcademicStatus.CAPTCHA_REQUIRED -> {
                val image = result.captcha?.image
                if (image != null && image.isNotEmpty()) callback.onCaptchaRequired(image)
                else if (submittingCaptcha) callback.onCaptchaInvalid()
                else callback.onError("未能获取验证码图片，请重新登录")
            }
            AcademicStatus.HUMAN_VERIFICATION_REQUIRED -> callback.onWebLoginRequired(result.message.ifBlank { "请在教务网页完成验证或统一认证" })
            else -> callback.onError(result.message.ifBlank { result.status.name })
        }
    }

    override fun clearSensitiveState() {
        scope.cancel()
        (adapter as? AcademicCaptchaLogin)?.clearLoginState()
        adapter = null
    }

    val webLogin: org.json.JSONObject? get() = (adapter as? com.tyust.course.academic.plugin.PluginAcademicAdapter)?.webLogin
    suspend fun resumeWebLogin(cookie: String, pageUrl: String): LoginResult {
        val current = adapter as? com.tyust.course.academic.plugin.PluginAcademicAdapter
            ?: throw AcademicException(AcademicStatus.SESSION_EXPIRED, "网页登录会话已失效")
        val expected = current.webLogin?.getString("completionUrl") ?: throw AcademicException(AcademicStatus.SESSION_EXPIRED, "没有待完成的网页登录")
        if (!matchesCompletion(expected, pageUrl, school.academicType() == AcademicSystem.EAMS))
            throw AcademicException(AcademicStatus.UNTRUSTED_URL, "请在指定的完成页面结束登录")
        AcademicGatewayFactory.importBrowserCookie(school, current.session, cookie)
        return current.resumeWebLogin().also { result ->
            if (result.status == AcademicStatus.SUCCESS) {
                completedPlugin = current
                studentName = result.studentName
                studentId = result.studentId
                current.clearLoginState()
            }
        }
    }

    companion object {
        internal fun matchesCompletion(expected: String, pageUrl: String, servletSession: Boolean = false): Boolean {
            val actual = pageUrl.toHttpUrlOrNull() ?: return false
            val completion = expected.toHttpUrlOrNull() ?: return false
            val path = if (servletSession) actual.encodedPath.replace(Regex(";jsessionid=[A-Za-z0-9._-]{1,128}$"), "") else actual.encodedPath
            return actual.username.isEmpty() && actual.password.isEmpty() && actual.scheme == completion.scheme &&
                actual.host == completion.host && actual.port == completion.port && path == completion.encodedPath
        }
    }
}

/** Optional capability used by the bridge; adapters keep cookie ownership private. */
internal interface SessionBackedAdapter {
    fun cookieHeader(): String
}
