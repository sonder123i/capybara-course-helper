package com.tyust.course.academic

import com.tyust.course.model.SchoolConfig
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.tyust.course.academic.plugin.AcademicProviderRegistry

object AcademicGatewayFactory {
    private val sessions = AcademicSessionStore()

    /** Borrow only an existing login; plugins cannot create or select its account. */
    internal fun sharedSession(school: SchoolConfig, accountStorageKey: String): AcademicSession? =
        sessions.existing(school.id, accountStorageKey, school.fullBasePath)

    /** True when the school opts into the adapter flow, including auto-detection. */
    fun supports(school: SchoolConfig): Boolean {
        return true // legacy_zf is a compatibility name for the preinstalled TypeScript provider.
    }

    /** Auto-detection opts into this flow but cannot create an adapter yet. */
    fun hasSelectedAdapter(school: SchoolConfig): Boolean = AcademicProviderRegistry.hasBinding(school) || when (AcademicSystem.fromId(school.academicSystem)) {
        AcademicSystem.ZF, AcademicSystem.LEGACY_ZF, AcademicSystem.ZF_OLD, AcademicSystem.QZ, AcademicSystem.QZ_OLD,
        AcademicSystem.EAMS, AcademicSystem.CHAOXING_ACADEMIC, AcademicSystem.KINGO -> true
        else -> false
    }

    suspend fun detect(school: SchoolConfig, accountStorageKey: String): AcademicSystem? {
        val result = AcademicDetection.detect(school.fullBasePath, school)
        if (result.status == AcademicDetectionStatus.NETWORK_ERROR)
            throw AcademicException(AcademicStatus.NETWORK_RETRYABLE, result.message)
        val system = result.system ?: return null
        result.address?.let { school.protocol = it.protocol; school.domain = it.domain; school.basePath = it.basePath }
        school.academicSystem = system.id
        school.detectionSource = "automatic"
        if (!school.allowedAcademicHosts.contains(school.domain)) school.allowedAcademicHosts.add(school.domain)
        return system
    }

    /** Upgrades a saved HTTP school to HTTPS when its login page redirects to TLS on the same host/port. */
    suspend fun upgradeHttpToHttpsIfRedirected(
        school: SchoolConfig,
        probeTransport: ((SchoolConfig, AcademicSession) -> AcademicHttpTransport)? = null
    ): Boolean {
        val target = loginUrl(school).toHttpUrlOrNull() ?: return false
        if (target.isHttps) return false
        val probe = SchoolConfig.fromJson(school.toJson()) ?: return false
        val session = AcademicSession(AcademicSessionKey(probe.id, "https-upgrade-probe"), probe.fullBasePath)
        return try {
            val transport = probeTransport?.invoke(probe, session)
                ?: AcademicHttpTransport.fallbackTransport(probe, session, handshakeTimeoutMillis = 2_500L)
            val response = kotlinx.coroutines.withTimeoutOrNull(8_000L) { transport.get(target.toString()) } ?: return false
            val landed = response.url.toHttpUrlOrNull() ?: return false
            val samePort = landed.port == target.port || (target.port == 80 && landed.port == 443)
            if (!landed.isHttps || !landed.host.equals(target.host, ignoreCase = true) || !samePort) return false
            school.protocol = "https"
            if (target.port == 80 && landed.port == 443 && school.domain.endsWith(":80")) {
                school.domain = school.domain.removeSuffix(":80")
            }
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } finally {
            session.retire()
        }
    }

    fun create(school: SchoolConfig, accountStorageKey: String): AcademicProtocolAdapter {
        AcademicProviderRegistry.prepareBuiltinSchool(school)
        val session = sessions.session(school.id, accountStorageKey, school.getFullBasePath())
        AcademicProviderRegistry.adapter(school, session)?.let { return it }
        throw AcademicException(AcademicStatus.UNSUPPORTED, "请安装、启用或选择本校的教务协议插件")
    }

    internal fun createBuiltin(school: SchoolConfig, session: AcademicSession): AcademicProtocolAdapter {
        AcademicProviderRegistry.builtinAdapter(school, session)?.let { return it }
        throw AcademicException(AcademicStatus.UNSUPPORTED, "本校暂无可用的预装教务协议插件")
    }

    fun createStudy(school: SchoolConfig, accountStorageKey: String): AcademicStudyAdapter {
        AcademicProviderRegistry.prepareBuiltinSchool(school)
        val session = sessions.session(school.id, accountStorageKey, school.fullBasePath)
        AcademicProviderRegistry.adapter(school, session)?.let { return it }
        throw AcademicException(AcademicStatus.UNSUPPORTED, "本校暂无可用的学业数据插件")
    }

    fun invalidate(school: SchoolConfig, accountStorageKey: String) {
        sessions.invalidate(school.id, accountStorageKey)
    }

    /** Import the configured school's Cookie header from the login browser. */
    fun importCookie(school: SchoolConfig, accountStorageKey: String, header: String, replace: Boolean = true, username: String = "") {
        val session = if (replace && !com.tyust.course.login.PasswordLoginGatewayFactory.usesPluginAuthentication(school)) sessions.replace(school.id, accountStorageKey, school.fullBasePath)
            else sessions.session(school.id, accountStorageKey, school.fullBasePath)
        if (username.isNotBlank()) session.username = username
        if (!replace && session.cookieHeader().isNotBlank()) return
        importBrowserCookie(school, session, header)
    }

    /** Merge completed browser login cookies without replacing the adapter's pending continuation. */
    internal fun importBrowserCookie(school: SchoolConfig, session: AcademicSession, header: String) {
        val url = school.getFullBasePath().trimEnd('/').toHttpUrlOrNull() ?: return
        val parsed = header.split(';').mapNotNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            runCatching { Cookie.Builder().name(part.substring(0, separator).trim())
                .value(part.substring(separator + 1).trim()).hostOnlyDomain(url.host).path(url.encodedPath.trimEnd('/').ifBlank { "/" })
                .apply { if (url.isHttps) secure() }.build() }.getOrNull()
        }
        session.cookies.saveFromResponse(url, parsed)
    }

    fun accountKey(school: SchoolConfig, username: String): String =
        (school.id + "::" + username.trim()).replace(Regex("[^A-Za-z0-9_.-]"), "_")

    fun loginUrl(school: SchoolConfig): String {
        com.tyust.course.academic.plugin.BundledAcademicProviders.matching(school)?.let { return it.loginUrl }
        if (school.academicType() in setOf(AcademicSystem.EAMS, AcademicSystem.CHAOXING_ACADEMIC, AcademicSystem.KINGO)) {
            val supplied = runCatching { AcademicProviderRegistry.resolve(school)?.manifest?.json?.optJSONObject("builtinConfig") }.getOrNull()
            val options = com.tyust.course.academic.plugin.GenericAcademicProtocols.configuration(school, supplied).getJSONObject("protocolOptions")
            options.optString("loginUrl").takeIf { it.isNotBlank() }?.let { return it }
            return school.fullBasePath.trimEnd('/') + if (school.academicType() == AcademicSystem.EAMS)
                options.optString("loginPath", "/login.action") else if (school.academicType() == AcademicSystem.KINGO) "/cas/login.action" else "?sfjrxk=1"
        }
        if (school.academicType() == AcademicSystem.QZ) com.tyust.course.academic.plugin.GenericAcademicProtocols.configuration(school).optString("casServiceUrl").takeIf { it.isNotBlank() }?.let { return it }
        val path = when (AcademicSystem.fromId(school.academicSystem)) {
            AcademicSystem.ZF -> "xtgl/login_slogin.html"
            AcademicSystem.ZF_OLD -> "default2.aspx"
            // Protected framework pages can return an AJAX "not logged in" JSON
            // response to WebView's X-Requested-With header. The root is public.
            AcademicSystem.QZ, AcademicSystem.QZ_OLD -> ""
            else -> ""
        }
        return school.fullBasePath.trimEnd('/') + "/" + path
    }

    fun detectAndApply(school: SchoolConfig, html: String): AcademicSystem? {
        val detected = com.tyust.course.academic.plugin.BundledAcademicProviders.matching(school)?.system
            ?: AcademicSchoolProfiles.detect(school.fullBasePath)?.system
            ?: SystemDetector.classify(html) ?: return null
        school.academicSystem = detected.id
        school.detectionSource = "automatic"
        if (!school.allowedAcademicHosts.contains(school.domain)) school.allowedAcademicHosts.add(school.domain)
        return detected
    }
}
