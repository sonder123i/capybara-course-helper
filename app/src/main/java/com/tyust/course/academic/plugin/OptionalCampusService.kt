package com.tyust.course.academic.plugin

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.tyust.course.ui.system.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal object OptionalCampusService {
    const val ID = "dev.znjhahaha.cpdaily"
    const val ASSET = "optional-services/cpdaily.eduplugin"
    private const val SHA256 = "e083c8ad8e092dcb7fe333e02b3057ef39a266e4b1bae5af67b49cbb10fd0ae2"

    fun verify(bytes: ByteArray) {
        check(PluginJson.sha256(bytes) == SHA256) { "今日校园安装包校验失败，未启用" }
    }

    fun requireVacant(index: JSONObject) {
        check(!index.has(ID)) { "已有今日校园版本，请在插件中心的「已安装」中管理" }
    }
}

@Composable
internal fun OptionalCampusRow(packages: List<PluginPackage>, onInstalled: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    if (packages.any { it.manifest.id == OptionalCampusService.ID }) return
    InsetGroupedSection(header = "可选校园服务", footer = error ?: "随应用提供，确认启用后才安装。可在插件中心停用或卸载。") {
        InsetGroupedRow(title = "今日校园", subtitle = "查寝、课堂、请假与销假 · 需单独登录",
            onClick = { if (!busy) confirm = true }, showDivider = false,
            trailing = { Text(if (busy) "正在启用…" else "启用") })
    }
    if (confirm) SystemDialog(onDismissRequest = { confirm = false }, scrollContent = true,
        title = { Text("启用今日校园？") },
        dismissButton = { SystemDialogButton(onClick = { confirm = false }) { Text("取消") } },
        confirmButton = { SystemDialogButton(primary = true, onClick = {
            confirm = false
            busy = true
            error = null
            scope.launch {
                try {
                    val pkg = AcademicProviderRegistry.packages().enableCampusService()
                    AcademicProviderRegistry.reload()
                    AcademicProviderRegistry.setEnabled(pkg.manifest.id, true)
                    onInstalled()
                    val account = PluginPages.registry.pages().firstOrNull {
                        it.pluginId == pkg.manifest.id && it.templateId == "account"
                    }
                    if (account != null) PluginPages.open(context, account.id)
                    else GlassToaster.show("已安装，请在服务中心查看页面或检查本校启用状态")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message ?: "启用失败，请稍后重试"
                    GlassToaster.show(error.orEmpty())
                } finally { busy = false }
            }
        }) { Text("确认启用") } }) {
        Text("将安装随应用提供的本地构建版 0.1.4，未获上游签名。账号与教务系统独立。")
        Text("插件可访问 mobile.campushoy.com 和 static.campushoy.com，按学校申请额外网络授权，并在本机保存登录会话和偏好。")
        Text("办理任务可能使用设备信息、定位、相机、扫码、文件上传、通知及前台任务。启用不会自动授予系统权限或提交任务。此版本不支持地图选点。")
        Text("CPDaily native plugin contributors · GPL-3.0-only。源码和许可随 APK 放在 assets/optional-services/。")
    }
}
