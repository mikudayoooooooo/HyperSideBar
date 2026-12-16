package com.lsp.hypersidebar.ui.settings

import com.lsp.hypersidebar.util.HLog
import com.lsp.hypersidebar.util.PackageInference
import android.widget.Toast
import android.content.SharedPreferences
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lsp.hypersidebar.R
import com.lsp.hypersidebar.util.DefaultLaunchStrategy
import com.lsp.hypersidebar.util.LaunchResult
import com.lsp.hypersidebar.util.RemotePrefsBridge
import com.lsp.hypersidebar.util.ShortcutAction
import com.lsp.hypersidebar.util.ShortcutDedup
import com.lsp.hypersidebar.util.ShortcutKind
import com.lsp.hypersidebar.util.ShortcutLauncher
import com.lsp.hypersidebar.util.ShortcutServiceSpec
import com.lsp.hypersidebar.util.ShortcutStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

private const val TAG = "ShortcutSettings"

/**
 * 编辑页顶栏桥（同 GroupEditBar 模式）：右上角 ✓ = 保存。
 * 页面写、MainScreen 顶栏读——页面内不再放保存按钮。
 */
internal class ShortcutEditBar {
    var onSave: (() -> Unit)? = null
    /** 离开草稿页时把**当前编辑内容**快照出去（2026-12-06）。 */
    var onBackSnapshot: (() -> ShortcutAction)? = null
    /** false = 当前编辑内容与已有快捷方式同目标（2026-12-15 去重闸）：顶栏保存按钮禁用 */
    var canSave by mutableStateOf(true)
}

@Composable
internal fun ShortcutEditPage(
    shortcut: ShortcutAction,
    isNew: Boolean,
    prefs: SharedPreferences,
    bar: ShortcutEditBar? = null,
    initialTargetSpec: SplitResult = SplitResult("", ""),
    onSave: (ShortcutAction) -> Unit,
    onDelete: (() -> Unit)?,
    onPickActivity: () -> Unit,
    onPickQsTile: () -> Unit,
    onBack: () -> Unit,
    /** 嵌进添加 sheet 时目标已在第一步选好，不再重复「选择应用/磁贴」入口 */
    showPickButtons: Boolean = true
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var label by remember(shortcut.id) { mutableStateOf(shortcut.label) }
    var targetSpec by remember(shortcut.id) { mutableStateOf(initialTargetSpec.spec) }
    var serviceName by remember(shortcut.id) { mutableStateOf(shortcut.serviceName ?: "") }
    var intentUri by remember(shortcut.id) { mutableStateOf(shortcut.intentUri ?: "") }
    // SERVICE 的 action + extras（2026-11-01）：extras 用"每行 k=v"编辑，保存时归一化成 Map
    var serviceAction by remember(shortcut.id) { mutableStateOf(shortcut.action ?: "") }
    var serviceExtras by remember(shortcut.id) {
        mutableStateOf(ShortcutServiceSpec.format(shortcut.extras))
    }
    var packageName by remember(shortcut.id) { mutableStateOf(shortcut.packageName ?: "") }
    var enabled by remember(shortcut.id) { mutableStateOf(shortcut.enabled) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

    // 已安装包名列表：IO 线程一次性预取（原实现把 getInstalledPackages 放在组合期派生状态里）
    val installedPkgs by produceState<List<String>>(emptyList(), shortcut.id) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getInstalledPackages(0)
                    .mapNotNull { it.packageName }
            }.getOrDefault(emptyList())
        }
    }

    // 从 targetSpec 推导 pkg/act（纯函数，随输入与包列表变化重算）
    val resolved = remember(targetSpec, installedPkgs) {
        splitTargetSpec(targetSpec, installedPkgs)
    }

    // 包名自动推导（2026-12-07，用户要求不占按钮位）：Intent URI 变化后 debounce 一下，
    // 只用「唯一确定」的结果回填空着的包名字段——已填的值一律不动（尊重用户输入），
    // 多候选/无解静默跳过（写日志），绝不替用户猜。
    LaunchedEffect(intentUri) {
        val raw = intentUri.trim()
        if (raw.isEmpty()) return@LaunchedEffect
        delay(500)
        if (packageName.isNotBlank()) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            runCatching { inferTargetPackage(context, raw) }.getOrNull()
        }
        if (result is PackageInference.Result.Unique && packageName.isBlank()) {
            packageName = result.packageName
            HLog.i(TAG, "auto package: ${result.packageName} (${result.source}) from intent uri")
        } else if (result != null) {
            HLog.i(TAG, "auto package skipped: $result")
        }
    }

    LaunchedEffect(testResult) {
        if (testResult != null) {
            delay(3000)
            testResult = null
        }
    }

    /**
     * 把页面局部状态收成一条 ShortcutAction（2026-12-06）。
     * 保存与"返回时快照"共用——否则从草稿页退回选择器再进来，用户改过的名称/参数会丢
     * （局部 state 随页面销毁，草稿对象里还是旧值）。
     *
     * 注意：Kotlin 局部函数按声明顺序可见，本函数必须排在 [saveAction] 之前。
     */
    fun snapshot(): ShortcutAction {
        val updated = shortcut.copy(
            label = label.ifEmpty { context.getString(R.string.shortcut_unnamed) },
            packageName = when (shortcut.kind) {
                ShortcutKind.COMPONENT, ShortcutKind.ACTIVITY -> resolved.pkg.ifEmpty { null }
                else -> packageName.ifEmpty { null }
            },
            activityName = when (shortcut.kind) {
                ShortcutKind.COMPONENT, ShortcutKind.ACTIVITY -> resolved.act.ifEmpty { null }
                else -> null
            },
            serviceName = when (shortcut.kind) {
                // QS_TILE 类名同样存 serviceName（选择器回填/保存共用此字段）
                ShortcutKind.SERVICE, ShortcutKind.QS_TILE -> serviceName.ifEmpty { null }
                else -> null
            },
            intentUri = intentUri.ifEmpty { null },
            action = if (supportActionExtras(shortcut.kind)) serviceAction.trim().ifEmpty { null } else null,
            extras = if (supportActionExtras(shortcut.kind)) {
                ShortcutServiceSpec.parse(serviceExtras)
            } else {
                emptyMap()
            },
            enabled = enabled,
            iconPackageName = when (shortcut.kind) {
                ShortcutKind.COMPONENT, ShortcutKind.ACTIVITY -> resolved.pkg.ifEmpty { shortcut.iconPackageName }
                ShortcutKind.SERVICE, ShortcutKind.QS_TILE -> packageName.ifEmpty { shortcut.iconPackageName }
                else -> shortcut.iconPackageName
            }
        )
        return updated
    }

    val effectivePrefs = RemotePrefsBridge.prefs ?: prefs
    val existingShortcuts = remember(effectivePrefs, shortcut.id) {
        ShortcutStore.loadUserShortcuts(effectivePrefs)
    }
    val saveCandidate = snapshot()
    // 去重闸（2026-12-15）：当前表单与已有条目（含组成员）同目标 ⇒ 顶栏 ✓ 禁用 +
    // 保存函数早退；存储层（ShortcutStore.add/update/decideAdd）另设兜底。
    val duplicate = ShortcutDedup.findDuplicate(saveCandidate, existingShortcuts)

    // 去重提示用 toast（2026-12-15）：不占页面空间；顶栏 ✓ 禁用 + 存储层兜底
    LaunchedEffect(duplicate?.id) {
        if (duplicate != null) {
            Toast.makeText(
                context,
                context.getString(R.string.shortcut_duplicate_toast),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // 顶栏 ✓ = 保存（内容与原底部保存按钮逐行一致）
    fun saveAction() {
        if (duplicate != null) {
            Toast.makeText(
                context,
                context.getString(R.string.shortcut_duplicate_toast),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        onSave(snapshot())
    }

    /** 试启动：草稿页与 sheet 内嵌表单共用。 */
    fun testLaunch() {
        testing = true
        testResult = null
        val testShortcut = shortcut.copy(
            label = label,
            packageName = when (shortcut.kind) {
                ShortcutKind.COMPONENT, ShortcutKind.ACTIVITY -> resolved.pkg.ifEmpty { null }
                ShortcutKind.SERVICE -> packageName.ifEmpty { null }
                else -> packageName.ifEmpty { null }
            },
            activityName = when (shortcut.kind) {
                ShortcutKind.COMPONENT, ShortcutKind.ACTIVITY -> resolved.act.ifEmpty { null }
                else -> null
            },
            serviceName = when (shortcut.kind) {
                ShortcutKind.SERVICE, ShortcutKind.QS_TILE -> serviceName.ifEmpty { null }
                else -> null
            },
            intentUri = intentUri.ifEmpty { null },
            action = if (supportActionExtras(shortcut.kind)) serviceAction.trim().ifEmpty { null } else null,
            extras = if (supportActionExtras(shortcut.kind)) {
                ShortcutServiceSpec.parse(serviceExtras)
            } else {
                emptyMap()
            }
        )
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    ShortcutLauncher.launch(context, testShortcut, DefaultLaunchStrategy())
                }
                testResult = when (result) {
                    is LaunchResult.Success ->
                        context.getString(R.string.shortcut_test_success, result.componentName?.flattenToShortString() ?: "OK")
                    is LaunchResult.Failure ->
                        context.getString(R.string.shortcut_test_failure, result.reason, result.detail)
                }
            } catch (e: Exception) {
                testResult = context.getString(R.string.shortcut_test_error, e.message ?: "Unknown error")
                Log.e(TAG, "Test launch failed", e)
            } finally {
                testing = false
            }
        }
    }

    if (bar != null) {
        SideEffect {
            bar.onSave = { saveAction() }
            bar.onBackSnapshot = { snapshot() }
            bar.canSave = duplicate == null
        }
        DisposableEffect(Unit) {
            onDispose {
                bar.onSave = null
                bar.onBackSnapshot = null
                bar.canSave = true
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .settingsScroll(),
        contentPadding = PaddingValues(
            start = SettingsDimens.ScreenInset,
            end = SettingsDimens.ScreenInset,
            top = SettingsDimens.ListTop,
            bottom = SettingsDimens.ListBottom
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = stringResource(R.string.shortcut_enabled),
                    checked = enabled,
                    onCheckedChange = { enabled = it }
                )
            }
        }

        item { SectionTitle(text = stringResource(R.string.shortcut_basic_info)) }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(text = stringResource(R.string.shortcut_label), style = MiuixTheme.textStyles.body1)
                    Spacer(Modifier.height(8.dp))
                    TextField(
                        value = label,
                        onValueChange = { label = it },
                        label = stringResource(R.string.shortcut_label_hint)
                    )
                }
            }
        }

        item { SectionTitle(text = stringResource(R.string.shortcut_target_config)) }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    when (shortcut.kind) {
                        ShortcutKind.COMPONENT -> {
                            Text(text = stringResource(R.string.shortcut_target_component), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(8.dp))
                            TextField(
                                value = targetSpec,
                                onValueChange = { targetSpec = it },
                                label = stringResource(R.string.shortcut_component_hint)
                            )
                            Spacer(Modifier.height(12.dp))
                            if (showPickButtons) {
                                Button(
                                    onClick = onPickActivity,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.shortcut_pick_activity))
                                }
                            }
                            // 组件的 action/extras：小爱那类目标在 "应用组件" 流程里先落成
                            // COMPONENT，启动时才被识别成 SERVICE —— 字段必须在这一步就能填
                            ActionExtrasFields(
                                action = serviceAction,
                                onActionChange = { serviceAction = it },
                                extras = serviceExtras,
                                onExtrasChange = { serviceExtras = it },
                            )
                        }
                        ShortcutKind.ACTIVITY -> {
                            Text(text = stringResource(R.string.shortcut_package_activity), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(8.dp))
                            TextField(
                                value = targetSpec,
                                onValueChange = { targetSpec = it },
                                label = stringResource(R.string.shortcut_component_hint)
                            )
                            Spacer(Modifier.height(12.dp))
                            if (showPickButtons) {
                                Button(
                                    onClick = onPickActivity,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.shortcut_pick_activity))
                                }
                            }
                        }
                        ShortcutKind.INTENT_URI -> {
                            Text(text = stringResource(R.string.shortcuts_add_intent_uri), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(8.dp))
                            TextField(
                                value = intentUri,
                                onValueChange = { intentUri = it },
                                label = stringResource(R.string.shortcut_intent_uri_hint)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(text = stringResource(R.string.shortcut_package_optional), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(8.dp))
                            TextField(
                                value = packageName,
                                onValueChange = { packageName = it },
                                label = stringResource(R.string.shortcut_package_optional_hint)
                            )
                        }
                        ShortcutKind.SHORTCUT_ID -> {
                            // 动态/固定快捷方式：目标 intent 非桌面不可见，只读展示**键值对**。
                            // 原实现只有一行：标签写"包名（可选）"、值却是 shortcutId ⇒ 用户
                            // 无法核对"这个 ID 属于哪个包"（issue #20 的作者就一度误以为是包名填错）。
                            Text(text = stringResource(R.string.shortcut_package_label), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = shortcut.packageName
                                    ?: shortcut.iconPackageName
                                    ?: "?",
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.footnote1
                            )
                            Spacer(Modifier.height(12.dp))
                            Text(text = stringResource(R.string.shortcut_id_label), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = shortcut.shortcutId ?: "?",
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.footnote1
                            )
                        }
                        ShortcutKind.TOOLBOX -> {
                            Text(text = stringResource(R.string.shortcut_toolbox_desc))
                        }
                        // 组不经本页编辑（§B0/B2）：组编辑走 GroupEditPage（C8）；
                        // 此分支仅防旧入口把 GROUP 条目误送进来（加载归一化后理论不可达）
                        ShortcutKind.GROUP -> {
                            Text(text = stringResource(R.string.shortcut_toolbox_desc))
                        }
                        ShortcutKind.SERVICE -> {
                            Text(text = stringResource(R.string.shortcut_package_optional), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(8.dp))
                            TextField(
                                value = packageName,
                                onValueChange = { packageName = it },
                                label = "com.example.app"
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(text = stringResource(R.string.shortcut_service_name), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(8.dp))
                            TextField(
                                value = serviceName,
                                onValueChange = { serviceName = it },
                                label = stringResource(R.string.shortcut_service_name_hint)
                            )
                            ActionExtrasFields(
                                action = serviceAction,
                                onActionChange = { serviceAction = it },
                                extras = serviceExtras,
                                onExtrasChange = { serviceExtras = it },
                            )
                        }
                        ShortcutKind.QS_TILE -> {
                            // 磁贴组件只读展示（由选择器扫描回填，SystemUI hook 直点触发）；
                            // 下拉菜单栏内建磁贴无包名（2026-12-15）：显示来源 + 裸 spec
                            Text(text = stringResource(R.string.shortcut_qs_tile_target), style = MiuixTheme.textStyles.body1)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = if (packageName.isEmpty()) {
                                    stringResource(
                                        R.string.shortcut_qs_tile_panel_target,
                                        serviceName.ifEmpty { "?" }
                                    )
                                } else {
                                    "$packageName/${serviceName.ifEmpty { "?" }}"
                                },
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.footnote1
                            )
                            Spacer(Modifier.height(12.dp))
                            if (showPickButtons) {
                                Button(
                                    onClick = onPickQsTile,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.qs_tile_pick))
                                }
                            }
                        }
                    }
                }
            }
        }

        // 底部动作一排：测试（次要）+ 删除（危险，红字）；保存归顶栏 ✓
        item {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(SettingsDimens.SectionGap)) {
                    TextButton(
                        text = stringResource(
                            if (testing) R.string.shortcut_testing else R.string.shortcut_test
                        ),
                        onClick = { testLaunch() },
                        enabled = !testing,
                        modifier = Modifier.weight(1f)
                    )
                    if (onDelete != null) {
                        TextButton(
                            text = stringResource(R.string.shortcut_delete),
                            onClick = { onDelete!!() },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.textButtonColors(
                                textColor = MiuixTheme.colorScheme.error
                            )
                        )
                    }
                }
                testResult?.let { result ->
                    Text(
                        text = result,
                        color = if (result.startsWith(context.getString(R.string.shortcut_test_success, "").substringBefore(":"))) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.error
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
    }
}

/**
 * 拆分结果：从用户输入的完整类名推导出 packageName + activityName。
 * 优先匹配已安装包中最长的包名前缀；匹配失败时 act 取原值，pkg 为空。
 */
data class SplitResult(
    val pkg: String,
    val act: String,
    val spec: String = if (pkg.isNotEmpty()) "$pkg/$act" else act
)

/**
 * 将用户输入（完整类名或 pkg/act 混合格式）拆分为 pkg + act。
 * 通过已安装包列表匹配最长前缀，确保即使输入不精确也能正确拆分。
 *
 * @param installedPkgs 已预取的包名列表（IO 线程加载），本函数保持纯函数
 */
private fun splitTargetSpec(input: String, installedPkgs: List<String>): SplitResult {
    if (input.isBlank()) return SplitResult("", "")
    val cleaned = input.replace(Regex("[\n\r\t\u0000-\u001f\u007f-\u009f]"), "")
    val trimmed = cleaned.trim()
    // 已包含 / 分隔符：直接按 / 拆（取第一段作为包名候选）
    if (trimmed.contains('/')) {
        val parts = trimmed.split('/', limit = 2)
        return SplitResult(pkg = parts[0].trim(), act = parts[1].trim())
    }
    // 单段完整类名：匹配已安装包列表中最长的包名前缀
    var bestPkg = ""
    for (pkgName in installedPkgs) {
        if (trimmed.startsWith("$pkgName.") && pkgName.length > bestPkg.length) {
            bestPkg = pkgName
        }
    }
    val act = if (bestPkg.isNotEmpty()) trimmed.substring(bestPkg.length) else trimmed
    return SplitResult(pkg = bestPkg, act = act)
}

/** action/extras 是否适用于该类型（组件/服务；Activity 也放行以便过渡期数据） */
private fun supportActionExtras(kind: ShortcutKind): Boolean = when (kind) {
    ShortcutKind.COMPONENT, ShortcutKind.ACTIVITY, ShortcutKind.SERVICE -> true
    else -> false
}

/**
 * 目标组件的"动作与参数"编辑块（2026-11-01）。
 *
 * 存在理由：小米的许多能力不是 Activity 而是 Service + String extras（小爱识屏/语音、
 * 部分系统开关），原来只有"选组件"一个入口 ⇒ 这类目标选得中、点不动。
 * 具体参数见 `docs/adaptation/xiaoai-gestureline-launch.md` §6 的参数表（不放预设按钮：
 * 只有少数几个组合值得记，进文档比进 UI 更耐改）。
 */
@Composable
private fun ActionExtrasFields(
    action: String,
    onActionChange: (String) -> Unit,
    extras: String,
    onExtrasChange: (String) -> Unit,
) {
    Spacer(Modifier.height(12.dp))
    Text(
        text = stringResource(R.string.shortcut_service_extras_title),
        style = MiuixTheme.textStyles.body1
    )
    Spacer(Modifier.height(8.dp))
    TextField(
        value = action,
        onValueChange = onActionChange,
        label = "android.intent.action.ASSIST"
    )
    Spacer(Modifier.height(8.dp))
    TextField(
        value = extras,
        onValueChange = onExtrasChange,
        label = stringResource(R.string.shortcut_service_extras_hint)
    )
}


/**
 * 从 Intent URI 推导目标包名（2026-12-07）。
 *
 * 解析复用 [IntentUriSpec] 的形态规范化，与启动路径同源；候选来自
 * `queryIntentActivities`，最终判定交给纯逻辑 [PackageInference]。
 */
private fun inferTargetPackage(context: android.content.Context, raw: String): PackageInference.Result {
    val normalized = com.lsp.hypersidebar.util.IntentUriSpec.toIntentUriScheme(raw)
    val intent = if (normalized != null) {
        android.content.Intent.parseUri(normalized, android.content.Intent.URI_INTENT_SCHEME)
            .also { it.removeCategory(android.content.Intent.CATEGORY_BROWSABLE) }
    } else {
        android.content.Intent(
            android.content.Intent.ACTION_VIEW, android.net.Uri.parse(raw)
        )
    }
    val resolved = runCatching {
        context.packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { it.activityInfo?.packageName }
    }.getOrDefault(emptyList())
    return PackageInference.decide(
        componentPkg = intent.component?.packageName,
        intentPkg = intent.`package`,
        resolved = resolved
    )
}
