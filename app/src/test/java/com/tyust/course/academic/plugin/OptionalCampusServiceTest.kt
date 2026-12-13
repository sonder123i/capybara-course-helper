package com.tyust.course.academic.plugin

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

class OptionalCampusServiceTest {
    private val assets = File("src/main/assets")
    private val bytes = File(assets, OptionalCampusService.ASSET).readBytes()
    private val schema = PluginSchema(JSONObject(File(assets, "academic-plugin/manifest.schema.json").readText()))

    @Test fun pinnedPackageHasCompatiblePagesOnlyWhenEnabled() {
        OptionalCampusService.verify(bytes)
        val pkg = PluginPackageVerifier.read(bytes, schema, emptyMap(), true)
        assertFalse(pkg.official)
        val id = OptionalCampusService.ID
        assertEquals(id, pkg.manifest.id)
        assertEquals("0.1.4", pkg.manifest.version)
        val capabilities = PluginJson.objects(JSONArray(File(assets, "academic-plugin/host-capabilities.json").readText()))
            .associate { it.getString("name") to it.getInt("version") }
        PluginPlatformContract.requireCompatible(pkg.manifest, com.tyust.course.BuildConfig.VERSION_CODE, capabilities)
        val registry = PluginPageRegistry()
        val before = registry.pinned()
        registry.synchronize(listOf(pkg.manifest), emptySet(), capabilities)
        assertNull(registry.page("$id/account"))
        registry.synchronize(listOf(pkg.manifest), setOf(id), capabilities)
        assertEquals("account", registry.page("$id/account")?.templateId)
        assertEquals(before, registry.pinned())
        registry.synchronize(listOf(pkg.manifest), emptySet(), capabilities)
        assertTrue(registry.pages().none { it.pluginId == id })
    }

    @Test fun externalImportStillRequiresSignatureAndModifiedAssetIsRejected() {
        assertThrows(PluginException::class.java) { PluginPackageVerifier.read(bytes, schema, emptyMap(), false) }
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        assertThrows(IllegalStateException::class.java) { OptionalCampusService.verify(bytes) }
    }

    @Test fun cannotReplaceInstalledOrPendingVersion() {
        OptionalCampusService.requireVacant(JSONObject())
        for (key in listOf("active", "staged")) {
            val index = JSONObject().put(OptionalCampusService.ID, JSONObject().put(key, "other"))
            assertThrows(IllegalStateException::class.java) { OptionalCampusService.requireVacant(index) }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class, qualifiers = "w360dp-h640dp")
class OptionalCampusDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun cancelLeavesServiceOptional() {
        var installed = false
        compose.setContent { MaterialTheme { OptionalCampusRow(emptyList()) { installed = true } } }
        compose.onNodeWithText("启用").performClick()
        compose.onNodeWithText("确认启用").assertIsDisplayed()
        compose.onNodeWithText("此版本不支持地图选点", substring = true).assertExists()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("确认启用").assertDoesNotExist()
        compose.onNodeWithText("启用").assertIsDisplayed()
        assertFalse(installed)
    }
}
