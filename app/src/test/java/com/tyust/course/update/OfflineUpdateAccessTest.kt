package com.tyust.course.update

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.tyust.course.LoginActivity
import com.tyust.course.MainOverlayVisibility
import com.tyust.course.manager.UserManager
import com.tyust.course.model.SchoolConfig
import com.tyust.course.resolveMainOverlayVisibility
import com.tyust.course.ui.screen.LoginScreen
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w411dp-h891dp")
class OfflineUpdateAccessTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setup() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("app_update_v2", 0).edit().clear().commit()
        File(app.filesDir, "app-updates").deleteRecursively()
        UserManager.getInstance().apply {
            init(app)
            clearLoginState()
        }
    }

    @Test
    fun loginScreenDisplaysCheckUpdateRowAndInvokesCallback() {
        val schools = listOf(SchoolConfig("ncpu", "南昌工学院", "jwxt.ncpu.edu.cn:8088", "https"))
        var clicks = 0
        compose.setContent {
            MaterialTheme {
                LoginScreen(
                    schools = schools,
                    selectedSchoolId = "ncpu",
                    onSchoolSelected = {},
                    onLoginClick = {},
                    onCheckUpdate = { clicks++ },
                    updateSummary = "发现新版本 v2.0.4，点击更新",
                )
            }
        }
        compose.onNodeWithText("检查应用更新").performScrollTo()
        compose.onNodeWithText("发现新版本 v2.0.4，点击更新").assertIsDisplayed()
        compose.onNodeWithText("检查应用更新").performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun loginScreenDoesNotRenderUpdateRowWhenCallbackOmitted() {
        val schools = listOf(SchoolConfig("ncpu", "南昌工学院", "jwxt.ncpu.edu.cn:8088", "https"))
        compose.setContent {
            MaterialTheme {
                LoginScreen(
                    schools = schools,
                    selectedSchoolId = "ncpu",
                    onSchoolSelected = {},
                    onLoginClick = {},
                )
            }
        }
        compose.onNodeWithText("检查应用更新").assertDoesNotExist()
    }

    @Test
    fun formatLoginUpdateSummaryReflectsCheckingAvailableAndCurrentStates() {
        val manager = UpdateManager(app, UpdateFixtures.keys)
        try {
            assertEquals(
                "正在检查更新…",
                LoginActivity.formatLoginUpdateSummary(
                    manager,
                    UpdateManager.State(check = UpdateManager.Check.CHECKING),
                    sdkInt = 32,
                ),
            )
            val newer = UpdateFixtures.manifest(
                UpdateFixtures.payload()
                    .put("versionCode", manager.getCurrentVersionCode() + 1)
                    .put("versionName", "2.0.4"),
            )
            assertEquals(
                "发现新版本 v2.0.4，点击更新",
                LoginActivity.formatLoginUpdateSummary(
                    manager,
                    UpdateManager.State(manifest = newer, check = UpdateManager.Check.AVAILABLE),
                    sdkInt = 32,
                ),
            )
            assertEquals(
                "当前版本 v${manager.getCurrentVersionName()} · 无需登录即可更新",
                LoginActivity.formatLoginUpdateSummary(
                    manager,
                    UpdateManager.State(check = UpdateManager.Check.UP_TO_DATE),
                    sdkInt = 32,
                ),
            )
        } finally {
            manager.close()
        }
    }

    @Test
    fun resolveMainOverlayVisibilityAllowsUpdatesWhenSessionExpiredWithoutStackingPrompts() {
        assertEquals(
            MainOverlayVisibility(showUpdateDialog = true, showSessionExpiryPrompt = false, showStarDialog = false),
            resolveMainOverlayVisibility(
                updateDialogRequested = true,
                sessionExpired = true,
                sessionExpiryVisible = true,
                showStarDialog = true,
            ),
        )
        assertEquals(
            MainOverlayVisibility(showUpdateDialog = false, showSessionExpiryPrompt = true, showStarDialog = false),
            resolveMainOverlayVisibility(
                updateDialogRequested = false,
                sessionExpired = true,
                sessionExpiryVisible = true,
                showStarDialog = true,
            ),
        )
        assertEquals(
            MainOverlayVisibility(showUpdateDialog = false, showSessionExpiryPrompt = false, showStarDialog = true),
            resolveMainOverlayVisibility(
                updateDialogRequested = false,
                sessionExpired = false,
                sessionExpiryVisible = false,
                showStarDialog = true,
            ),
        )
    }
}
