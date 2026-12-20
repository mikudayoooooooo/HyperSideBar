package com.lsp.hypersidebar.ui.settings

import com.lsp.hypersidebar.prefs.savePref
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import com.lsp.hypersidebar.R
import com.lsp.hypersidebar.prefs.HostPackages
import com.lsp.hypersidebar.prefs.PrefKeys
import com.lsp.hypersidebar.ui.fan.AppIconImage
import com.lsp.hypersidebar.ui.fan.FanAppInfo
import com.lsp.hypersidebar.ui.fan.rememberAppIcon
import com.lsp.hypersidebar.util.AppCatalog
import com.lsp.hypersidebar.util.AppEntry
import com.lsp.hypersidebar.util.AppKey
import com.lsp.hypersidebar.util.RelayToken
import com.lsp.hypersidebar.util.RemotePrefsBridge
import com.lsp.hypersidebar.util.XSpaceIconResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import java.util.Locale
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.SearchBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Sort
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private data class AppSnapshot(
    val apps: List<AppEntry>,
    val unavailable: List<AppEntry>
)

private sealed interface AppLoadState {
    data object Loading : AppLoadState
    data class Loaded(val snapshot: AppSnapshot) : AppLoadState
    data object Failed : AppLoadState
}

private data class SuggestionResponse(
    val code: Int,
    val keys: List<String>
)

@Volatile
private var cachedApps: AppSnapshot? = null

@Composable
internal fun AppSelectionPage(
    prefs: SharedPreferences,
    prefsKey: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    // D1 残留（同 SettingsPage:52）：nav3 entry 可能固化绑定前的本地空壳 prefs，
    // 读写统一切到 bridge 真源（remote 绑定后 Compose state 强制重组切读取源）
    val effectivePrefs = RemotePrefsBridge.prefs ?: prefs
    var searchQuery by remember { mutableStateOf("") }
    var searchExpanded by remember { mutableStateOf(false) }
    // 数据源在 App 之外（:ui 准入列表 + PM）⇒ 支持顶栏刷新与下拉刷新
    var refreshToken by remember { mutableStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    var selectedApps by remember(effectivePrefs, prefsKey) {
        mutableStateOf(
            effectivePrefs.getStringSet(prefsKey, emptySet()).orEmpty()
                .map { AppKey.normalize(it) }
                .toSet()
        )
    }
    // 已选顺序（拖动排序，§2.4）：CUSTOM_APPS_ORDER JSON 数组为权威；
    // 顺序键缺失/不完整时（旧数据迁移——升级前勾选的应用不在键里）把缺失项
    // 追加尾部，保证已选组完整可见，否则已选应用会在列表中整体消失
    var selectedOrder by remember(effectivePrefs, prefsKey) {
        val selected = effectivePrefs.getStringSet(prefsKey, emptySet()).orEmpty()
            .map { AppKey.normalize(it) }
            .toSet()
        val stored = loadSelectedOrder(effectivePrefs)
        mutableStateOf(stored.filter { it in selected }.distinct())
    }

    fun persistSelection() {
        effectivePrefs.savePref(prefsKey, selectedApps)
        effectivePrefs.savePref(
            PrefKeys.CUSTOM_APPS_ORDER,
            org.json.JSONArray(selectedOrder.filter { it in selectedApps }).toString()
        )
    }

    fun toggle(wire: String) {
        selectedApps = selectedApps.toMutableSet().apply {
            if (!remove(wire)) add(wire)
        }.toSet()
        selectedOrder = if (wire in selectedOrder) {
            selectedOrder - wire
        } else {
            selectedOrder + wire
        }
        persistSelection()
    }

    val loadState by produceState<AppLoadState>(
        initialValue = cachedApps?.let { AppLoadState.Loaded(it) } ?: AppLoadState.Loading,
        key1 = context.applicationContext,
        key2 = refreshToken
    ) {
        try {
            // 仅在「没有刷新请求」时才允许命中会话缓存；否则刷新永远拿不到新数据
            if (cachedApps != null && refreshToken == 0) return@produceState
            val appContext = context.applicationContext

            // ① 读"之前的"：模块本地统一清单缓存（:ui 上次回带后落库），秒开且不依赖 :ui 存活。
            // 每个字符串都是 AppKey.wire；合法空缓存也是权威空态，不能当缓存缺失。
            val cached = readCachedSuggestions(effectivePrefs)
            if (cached != null) {
                val items = withContext(Dispatchers.IO) {
                    loadSnapshot(appContext, effectivePrefs, prefsKey, cached)
                }
                cachedApps = items
                value = AppLoadState.Loaded(items)
            } else {
                // 刷新失败时保留本次会话已经展示过的权威快照。
                cachedApps?.let {
                    value = AppLoadState.Loaded(it)
                }
            }

            // ② 有序广播向 :ui 刷新（探针同款信道，统一清单权威源）：只有 code 1/2
            // 才覆盖缓存；code 2 是合法空清单，code 0 才按失败处理。
            val response: SuggestionResponse? = suspendCoroutine { cont ->
                requestSuggestionsFromUi(appContext) { cont.resume(it) }
            }
            if (response != null) {
                val fresh = response.keys
                if (cached == null || fresh != cached) {
                    val items = withContext(Dispatchers.IO) {
                        loadSnapshot(appContext, effectivePrefs, prefsKey, fresh)
                    }
                    persistCachedSuggestions(effectivePrefs, fresh)
                    cachedApps = items
                    value = AppLoadState.Loaded(items)
                }
                return@produceState
            }
            if (cached != null || cachedApps != null) {
                return@produceState
            }

            // ③ 无缓存且 :ui 无应答：保留失败态。这里绝不回退 PM 全列表，否则隐私/
            // 黑名单/不可 resize 应用会绕过 ROM 准入口径重新进入设置页。
            value = AppLoadState.Failed
        } finally {
            // 扫描结束即收指示器：原实现看 loadState 是否变 Loaded，但新数据同尺寸时
            // produceState 不写新值 ⇒ 指示器挂在旧 Loaded 上立刻熄灭（"刷新没反应"）
            refreshing = false
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        SearchBar(
            inputField = {
                InputField(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    onSearch = { searchExpanded = false },
                    expanded = searchExpanded,
                    onExpandedChange = { searchExpanded = it },
                    label = stringResource(R.string.search_apps_hint)
                )
            },
            expanded = searchExpanded,
            onExpandedChange = { searchExpanded = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SettingsDimens.ScreenInset, vertical = 8.dp)
        ) { }

        val availableSelectedCount = (loadState as? AppLoadState.Loaded)?.let { state ->
            state.snapshot.apps.count { it.key.wire in selectedApps }
        } ?: 0
        Text(
            text = stringResource(R.string.selected_apps_count, availableSelectedCount),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = SettingsDimens.TitleInset, vertical = 4.dp)
        )

        when (val state = loadState) {
            AppLoadState.Loading -> LoadingApps()
            AppLoadState.Failed -> MessageState(stringResource(R.string.apps_load_failed))
            is AppLoadState.Loaded -> {
                // 已选可用项按自定义顺序置顶；已选但不在 C 的条目单独成组，不计入可用数量。
                // 搜索与分组都基于基础 label 和 AppKey，不使用图标降级后追加的可见后缀。
                val sections = remember(
                    searchQuery,
                    state.snapshot,
                    selectedApps,
                    selectedOrder
                ) {
                    buildAppSelectionSections(
                        apps = state.snapshot.apps,
                        unavailable = state.snapshot.unavailable,
                        selected = selectedApps,
                        selectedOrder = selectedOrder,
                        query = searchQuery
                    )
                }
                AppList(
                    sections = sections,
                    showGroups = searchQuery.isBlank(),
                    selectedApps = selectedApps,
                    canReorder = searchQuery.isBlank(),
                    refreshing = refreshing,
                    onRefresh = { refreshing = true; refreshToken++ },
                    onToggle = { toggle(it) },
                    onReorder = { fromWire, toWire ->
                        // 旧数据缺失的顺序项由分组函数按 label 追加；拖动时以当前可见顺序
                        // 补全 selectedOrder，避免这些项因 indexOf=-1 无法参与重排。
                        val displayOrder = sections
                            .filter {
                                it.kind == AppSectionKind.Selected ||
                                    it.kind == AppSectionKind.Unavailable
                            }
                            .flatMap { it.items }
                            .map { it.key.wire }
                            .distinct()
                        val from = displayOrder.indexOf(fromWire)
                        val to = displayOrder.indexOf(toWire)
                        if (from >= 0 && to >= 0) {
                            selectedOrder = displayOrder.toMutableList().apply { add(to, removeAt(from)) }
                        }
                    },
                    onReorderFinished = { persistSelection() }
                )
            }
        }
    }
}

private fun loadSelectedOrder(prefs: SharedPreferences): List<String> {
    val json = runCatching { prefs.getString(PrefKeys.CUSTOM_APPS_ORDER, null) }.getOrNull()
        ?: return emptyList()
    return runCatching {
        val arr = org.json.JSONArray(json)
        (0 until arr.length()).map { arr.optString(it) }
            .filter { it.isNotBlank() }
            .map { AppKey.normalize(it) }
            .distinct()
    }.getOrDefault(emptyList())
}

@Composable
private fun LoadingApps() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text(
                text = stringResource(R.string.loading_apps),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}

@Composable
private fun MessageState(message: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = message,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(24.dp)
        )
    }
}

/** 列表单元格：分组标题与数据行平级成项——标题原先嵌在数据项内部，会被被拖行带着一起走。 */
private sealed interface AppCell {
    val key: String
}

private data class HeaderCell(val text: String, override val key: String) : AppCell

private data class RowCell(val app: AppEntry) : AppCell {
    override val key get() = app.key.wire
}

internal enum class AppSectionKind { Selected, Unavailable, User, System }

internal data class AppSelectionSection(
    val kind: AppSectionKind,
    val items: List<AppEntry>
)

@Composable
private fun AppList(
    sections: List<AppSelectionSection>,
    showGroups: Boolean,
    selectedApps: Set<String>,
    canReorder: Boolean,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onToggle: (String) -> Unit,
    onReorder: (fromWire: String, toWire: String) -> Unit,
    onReorderFinished: () -> Unit
) {
    if (sections.all { it.items.isEmpty() }) {
        MessageState(stringResource(R.string.no_apps_found))
        return
    }
    // 已选可用项 → 当前不可用 → 未选用户应用 → 系统应用；只有已选行可拖动。
    val selectedCount = sections
        .firstOrNull { it.kind == AppSectionKind.Selected }
        ?.items?.size ?: 0
    val cells = buildAppCells(
        sections = sections,
        showGroups = showGroups,
        selectedGroupTitle = stringResource(R.string.selected_apps_group, selectedCount),
        unavailableGroupTitle = stringResource(R.string.selected_apps_unavailable),
        userAppsTitle = stringResource(R.string.user_apps),
        systemAppsTitle = stringResource(R.string.system_apps)
    )
    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(
        lazyListState = listState,
        scrollThresholdPadding = WindowInsets.systemBars.asPaddingValues(),
        // 库默认触发带太窄（贴屏边才滚），放宽到 120dp——手柄拖拽时手指够不到屏幕边缘
        scrollThreshold = 120.dp
    ) { from, to ->
        val fromWire = from.key as? String
        val toWire = to.key as? String
        // 换位只在已选行之间发生：标题格与未选行（顺序由分组规则决定）不作目标
        if (canReorder && fromWire != null && toWire != null && toWire in selectedApps) {
            onReorder(fromWire, toWire)
        }
    }
    val haptics = LocalHapticFeedback.current
    PullToRefresh(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        topAppBarScrollBehavior = LocalTopAppBarScrollBehavior.current,
        modifier = Modifier.fillMaxSize()
    ) {
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .overScrollVertical()
            .scrollEndHaptic(),
        contentPadding = PaddingValues(
            start = SettingsDimens.ScreenInset,
            end = SettingsDimens.ScreenInset
        )
    ) {
        items(cells, key = { it.key }) { cell ->
            when (cell) {
                is HeaderCell -> SectionTitle(text = cell.text)
                is RowCell -> {
                    val wire = cell.app.key.wire
                    val checked = wire in selectedApps
                    if (!checked) {
                        AppSelectionRow(
                            app = cell.app,
                            isChecked = false,
                            canReorder = canReorder,
                            onToggle = { onToggle(wire) }
                        )
                    } else {
                        ReorderableItem(
                            state = reorderState,
                            key = cell.key,
                            animateItemModifier = Modifier.animateItem()
                        ) { isDragging ->
                            // 拖动中的抬升感：行无卡底，阴影不可见，用微放大表达"浮起"
                            val scale by animateFloatAsState(
                                if (isDragging) 1.03f else 1f, label = "appDragScale"
                            )
                            AppSelectionRow(
                                app = cell.app,
                                isChecked = true,
                                canReorder = canReorder,
                                onToggle = { onToggle(wire) },
                                handleModifier = if (canReorder) {
                                    Modifier.longPressDraggableHandle(
                                        onDragStarted = {
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        },
                                        onDragStopped = onReorderFinished
                                    )
                                } else {
                                    Modifier
                                },
                                modifier = Modifier.graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                }
                            )
                        }
                    }
                }
            }
        }
    }
    }
}

private fun buildAppCells(
    sections: List<AppSelectionSection>,
    showGroups: Boolean,
    selectedGroupTitle: String,
    unavailableGroupTitle: String,
    userAppsTitle: String,
    systemAppsTitle: String
): List<AppCell> {
    val cells = ArrayList<AppCell>()
    sections.forEach { section ->
        if (section.items.isEmpty()) return@forEach
        if (showGroups) {
            val title = when (section.kind) {
                AppSectionKind.Selected -> selectedGroupTitle
                AppSectionKind.Unavailable -> unavailableGroupTitle
                AppSectionKind.User -> userAppsTitle
                AppSectionKind.System -> systemAppsTitle
            }
            cells += HeaderCell(title, "header:${section.kind.name.lowercase(Locale.ROOT)}")
        }
        section.items.forEach { cells += RowCell(it) }
    }
    return cells
}

@Composable
private fun AppSelectionRow(
    app: AppEntry,
    isChecked: Boolean,
    canReorder: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    handleModifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appInfo = remember(app.key, app.label) {
        FanAppInfo(
            packageName = app.key.packageName,
            appName = app.label,
            userId = app.key.userId
        )
    }
    val (bitmap, fallbackColor) = rememberAppIcon(context, appInfo)
    val colors = currentFanThemeColors()
    val visibleLabel = if (
        app.key.userId != AppKey.MAIN_USER_ID &&
        XSpaceIconResolver.degraded(app.key.packageName, app.key.userId)
    ) {
        app.label + stringResource(R.string.app_xspace_suffix)
    } else {
        app.label
    }
    val accessibilityLabel = if (app.key.userId != AppKey.MAIN_USER_ID) {
        stringResource(R.string.app_xspace_a11y, app.label)
    } else {
        app.label
    }

    BasicComponent(
        title = visibleLabel,
        summary = app.key.packageName,
        startAction = {
            AppIconImage(
                bitmap = bitmap,
                fallbackColor = fallbackColor,
                appName = accessibilityLabel,
                size = 36f,
                colors = colors
            )
        },
        endActions = {
            Checkbox(
                state = if (isChecked) ToggleableState.On else ToggleableState.Off,
                onClick = onToggle
            )
            // 拖动排序手柄：48dp 触摸热区（Android 最小触摸目标的建议值；图标视觉仍 24dp）。
            // 尾槽**恒存在**、只在已选态挂手柄——否则勾选瞬间尾槽变宽，Checkbox 会左跳
            Box(
                modifier = Modifier
                    .padding(start = 8.dp)
                    .size(48.dp)
                    .then(if (isChecked) handleModifier else Modifier),
                contentAlignment = Alignment.Center
            ) {
                if (isChecked && canReorder) {
                    Icon(
                        imageVector = MiuixIcons.Sort,
                        contentDescription = stringResource(R.string.shortcut_drag_handle),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        },
        onClick = onToggle,
        modifier = modifier
    )
}

/**
 * 设置页纯分组规则：已选可用 → 当前不可用 → 用户应用 → 系统应用。
 * 所有身份比较都用 wire key；搜索“双开”直接看 userId，不依赖图标降级后缀。
 */
internal fun buildAppSelectionSections(
    apps: List<AppEntry>,
    unavailable: List<AppEntry>,
    selected: Set<String>,
    selectedOrder: List<String>,
    query: String
): List<AppSelectionSection> {
    val selectedKeys = selected.map { AppKey.normalize(it) }.toSet()
    val order = selectedOrder.map { AppKey.normalize(it) }.distinct()
    val trimmedQuery = query.trim()

    fun matches(app: AppEntry): Boolean {
        if (trimmedQuery.isEmpty()) return true
        if (trimmedQuery == "双开" && app.key.userId != 0) return true
        return app.label.contains(trimmedQuery, ignoreCase = true) ||
            app.key.packageName.contains(trimmedQuery, ignoreCase = true) ||
            app.key.wire.contains(trimmedQuery, ignoreCase = true)
    }

    fun orderedSelected(items: List<AppEntry>): List<AppEntry> {
        val selectedItems = items.filter { it.key.wire in selectedKeys }
        val byWire = selectedItems.associateBy { it.key.wire }
        val ordered = order.mapNotNull { byWire[it] }.distinctBy { it.key.wire }
        val orderedKeys = ordered.mapTo(HashSet()) { it.key.wire }
        return ordered + AppCatalog.sortEntries(selectedItems.filter { it.key.wire !in orderedKeys })
    }

    val filteredApps = apps.filter(::matches)
    val filteredUnavailable = unavailable.filter { it.key.wire in selectedKeys && matches(it) }
    val selectedAvailable = orderedSelected(filteredApps)
    val selectedUnavailable = orderedSelected(filteredUnavailable)
    val unselected = filteredApps.filter { it.key.wire !in selectedKeys }
    val userApps = AppCatalog.sortEntries(unselected.filter { !it.isSystem })
    val systemApps = AppCatalog.sortEntries(unselected.filter { it.isSystem })

    return listOfNotNull(
        AppSelectionSection(AppSectionKind.Selected, selectedAvailable)
            .takeIf { it.items.isNotEmpty() },
        AppSelectionSection(AppSectionKind.Unavailable, selectedUnavailable)
            .takeIf { it.items.isNotEmpty() },
        AppSelectionSection(AppSectionKind.User, userApps)
            .takeIf { it.items.isNotEmpty() },
        AppSelectionSection(AppSectionKind.System, systemApps)
            .takeIf { it.items.isNotEmpty() }
    )
}

private fun loadSnapshot(
    context: Context,
    prefs: SharedPreferences,
    prefsKey: String,
    wireKeys: List<String>
): AppSnapshot {
    val keys = AppCatalog.parseKeys(wireKeys)
    val apps = AppCatalog.sortEntries(loadEntries(context, keys))
    val available = apps.mapTo(HashSet()) { it.key.wire }
    val selected = prefs.getStringSet(prefsKey, emptySet()).orEmpty()
        .map { AppKey.normalize(it) }
        .toSet()
    val missingKeys = AppCatalog.parseKeys(selected - available)
    val unavailable = AppCatalog.sortEntries(loadEntries(context, missingKeys))
    return AppSnapshot(apps = apps, unavailable = unavailable)
}

/** wire key → AppEntry；label/isSystem 按真包名共享，PM 失败也不把 C 成员从清单里删掉。 */
private fun loadEntries(context: Context, keys: List<AppKey>): List<AppEntry> {
    val packageManager = context.packageManager
    return keys.groupBy { it.packageName }.values.flatMap { samePackage ->
        val packageName = samePackage.first().packageName
        val info = runCatching {
            packageManager.getApplicationInfo(packageName, 0)
        }.getOrNull()
        val label = info?.let {
            runCatching { packageManager.getApplicationLabel(it).toString() }.getOrNull()
        } ?: packageName
        val isSystem = info != null && info.flags and ApplicationInfo.FLAG_SYSTEM != 0
        samePackage.map { key -> AppEntry(key = key, label = label, isSystem = isSystem) }
    }
}

/** 读模块本地统一清单缓存；null = 缺失/损坏，空列表 = 合法空清单。 */
private fun readCachedSuggestions(prefs: SharedPreferences): List<String>? =
    runCatching {
        prefs.getString(PrefKeys.CACHED_SUGGESTIONS, null)?.let { json ->
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
        }
    }.getOrNull()

/** 统一清单落库；code 2 的合法空列表也必须覆盖旧缓存。 */
private fun persistCachedSuggestions(prefs: SharedPreferences, keys: List<String>) {
    runCatching { prefs.savePref(PrefKeys.CACHED_SUGGESTIONS, org.json.JSONArray(keys).toString()) }
}

/** 有序广播向 :ui 请求统一清单；code 1/2 为权威应答，code 0/无应答为失败。 */
private fun requestSuggestionsFromUi(context: Context, onResult: (SuggestionResponse?) -> Unit) {
    val intent = Intent(PrefKeys.ACTION_REQUEST_SUGGESTIONS).apply {
        setPackage(HostPackages.UI_HOST)
        // 跨进程防伪令牌（:ui 侧 FreeformRelayHook 校验）
        RelayToken.attach(this, RelayToken.current())
    }
    runCatching {
        context.sendOrderedBroadcast(
            intent,
            null,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val code = resultCode
                    if (code != PrefKeys.SUGGESTION_CODE_OK && code != PrefKeys.SUGGESTION_CODE_EMPTY) {
                        onResult(null)
                        return
                    }
                    val list = if (code == PrefKeys.SUGGESTION_CODE_EMPTY) {
                        emptyList()
                    } else {
                        val supplied = runCatching {
                            getResultExtras(true).getStringArrayList(PrefKeys.EXTRA_SUGGESTION_LIST)
                        }.getOrNull()
                        if (supplied == null) {
                            onResult(null)
                            return
                        }
                        supplied
                    }
                    onResult(SuggestionResponse(code, list))
                }
            },
            Handler(Looper.getMainLooper()),
            0, null, null
        )
    }.onFailure { onResult(null) }
}
