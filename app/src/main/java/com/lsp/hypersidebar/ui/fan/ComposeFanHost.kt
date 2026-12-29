package com.lsp.hypersidebar.ui.fan

import android.content.Context
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.IntSize
import androidx.core.view.OneShotPreDrawListener
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.lsp.hypersidebar.prefs.LayoutDefaults
import com.lsp.hypersidebar.prefs.PrefKeys
import com.lsp.hypersidebar.theme.HyperSidebarTheme
import com.lsp.hypersidebar.theme.ThemeModes
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt
import com.lsp.hypersidebar.util.CancelZone
import com.lsp.hypersidebar.util.HLog
import com.lsp.hypersidebar.util.StatsRecorder

private const val TAG = "ComposeFanHost"

/** 分数迟滞余量：仅当最优项显著优于当前项才切换，杜绝预选抖动翻转。 */
private const val HYSTERESIS_MARGIN = 0.15f

data class FanTouchState(
    val x: Float,
    val y: Float,
    val touchAction: Int,
    val selectedIndex: Int,
    val selectedQuickIndex: Int = -1
)

/** 组弹层显示态（宿主 → Compose）。[selectedIndex] = 当前命中子项（-1=无）。 */
internal data class GroupPopupUi(
    val popup: GroupPopup,
    val children: List<FanAppInfo>,
    val selectedIndex: Int = -1
)

class ComposeFanHost(
    private val context: Context,
    private val prefs: SharedPreferences
) {
    private var wrapperView: View? = null
    private var composeView: ComposeView? = null
    private var windowManager: WindowManager? = null
    private var lifecycleOwner: FanLifecycleOwner? = null
    /** 上一次 MOVE/DOWN 解析出的高亮项 = 本次手势的提交目标（2026-10-31：高亮即提交）。 */
    private var lastSelectedFanIndex = -1
    private var lastSelectedQuickIndex = -1

    /**
     * 非点选态拖选的启动判定（2026-12-28）：DOWN 清零，
     * MOVE 逐次喂入高亮项，UP 时才决定是否允许启动。点选态（[released]）完全绕过。
     */
    private val selectGuard = FanSelectionGuard(LayoutDefaults.SELECT_COMMIT_DWELL_MS.toLong())

    /** 选中项身份：换项/进取消区即重新起算 [selectGuard] 的停留。 */
    private fun selectionKey(fanSel: Int, quickSel: Int): String? = when {
        fanSel != -1 -> "fan:$fanSel"
        quickSel != -1 -> "quick:$quickSel"
        else -> null
    }

    // ===== 池化复用（1C P2，方案对比后选"池=1 实例重配"）=====
    // composition/lifecycle/视图树跨呼出存活（只摘窗口），把暖呼出从 ~250-300ms
    // 压到 <100ms（重建 composition 的成本消失）。拒绝"常驻隐藏窗口"方案：
    // 本项目根基就是消灭常驻覆盖窗口（小白条之祸），不能自己再造一个。
    private var built = false
    private val geometryState: MutableState<FanGeometry?> = mutableStateOf(null)
    private val touchState: MutableState<FanTouchState> =
        mutableStateOf(FanTouchState(0f, 0f, 3, -1))

    /**
     * 触摸状态发布（2026-11-11，M16）：`FanMenuCompose` 只读 `touchAction`/两个 index，
     * x/y 全仓无消费者。每个 MOVE 无条件写 state 会让整棵树重组；这里只在
     * action/选中项变化时写。x/y 依旧存进 state（保留调试/未来用），但不驱动重组。
     */
    private fun publishTouch(x: Float, y: Float, action: Int, fanSel: Int, quickSel: Int = -1) {
        val cur = touchState.value
        if (cur.touchAction == action && cur.selectedIndex == fanSel &&
            cur.selectedQuickIndex == quickSel
        ) {
            return
        }
        touchState.value = FanTouchState(x, y, action, fanSel, quickSel)
    }
    private var config: FanConfig = FanConfig()
    private var density = 1f
    private var pendingInput: GeometryInput? = null

    /** 2026-11-11（M25）：在场窗口尺寸变化（转屏/inset 切换）→ 回调 controller 收窗。 */
    var onWindowResized: (() -> Unit)? = null
    private var shownSize: androidx.compose.ui.unit.IntSize? = null
    /** 零尺寸几何的单次重试计数（防止首帧 0×0 留下空窗）。 */
    private var geometryRetry = 0

    // ===== 收拢动画协议（2026-09-13，用户拍板"加收拢动画"）=====
    // dismiss 不再同步摘窗：递增 exitTick → 组合内三通道回 0（缩向锚点+淡出+scrim 淡出）
    // → onExitFinished 回调摘窗。三道防线保证"不影响正常使用"：
    // ① 收拢启动即 FLAG_NOT_TOUCHABLE（updateViewLayout）——150ms 内触摸全穿透，零拦截；
    // ② attachGen 世代守卫——收拢中 re-show bump 世代，旧摘窗回调/兜底全部失效；
    // ③ 兜底定时器——组合死亡/协程丢失时 400ms 强制摘窗（守卫幂等）
    private val exitTickState: MutableState<Int> = mutableStateOf(0)
    private var attachGen = 0
    private var pendingExitGen = -1
    private var currentParams: WindowManager.LayoutParams? = null
    /** 摘窗失败的重试预算（仅在复核仍挂载时消耗；见 [detachWindow]）。 */
    private var detachRetries = 0

    /** 本次呼出的背景模糊来源（show() 求值；preDraw/命中测试/渲染按此分派） */
    private var blurSource: FanBackdropSource = FanBackdropSource.NONE

    /** 本次呼出的壁纸位图（仅「采样壁纸」来源非空：竖屏 launcher 且缓存就绪） */
    private var wallpaperBitmap: android.graphics.Bitmap? = null

    /**
     * 壁纸对位（0921）：窗口原点在**屏幕坐标**中的位置。采样壁纸是屏幕的等比居中等比裁剪，
     * 只有按屏幕还原再平移这个原点，磨砂里的"背后"才与桌面真实壁纸像素对得上。
     * 逐呼出在 [computeAndPublishGeometry] 里从 getLocationOnScreen 实测（窗口比屏幕矮时非 0）。
     */
    private var wallpaperOffset: androidx.compose.ui.unit.IntOffset =
        androidx.compose.ui.unit.IntOffset.Zero

    /** 屏幕像素尺寸（壁纸应铺满的范围）；show() 里从 displayMetrics 读，供壁纸对位换算。 */
    private var wallpaperDisplay: androidx.compose.ui.unit.IntSize =
        androidx.compose.ui.unit.IntSize.Zero

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private companion object {
        /** 收拢兜底摘窗（正常收拢 ~150ms；覆盖组合卡顿余量） */
        const val EXIT_FALLBACK_MS = 400L

        /** 预热装配窗口保持时长：覆盖首帧绘制+JIT 稳定，之后摘窗（池内 composition 保留） */
        const val WARMUP_HOLD_MS = 600L

        /** 摘窗失败后的重试间隔与次数（只在 isAttachedToWindow 复核仍为真时使用） */
        const val DETACH_RETRY_MS = 100L
        const val DETACH_RETRY_MAX = 5

        /** 收拢动画结束点之后仍未摘窗（回调丢失）⇒ 先置全透明再等兜底摘窗 */
        const val EXIT_FORCE_TRANSPARENT_MS = 250L
    }

    /**
     * 空闲预热装配（2026-09-13 横屏游戏首呼出动画卡顿）：1×1 离屏窗口（屏外 1 像素、
     * NOT_TOUCHABLE，不可见不可摸）完成 Compose 运行时初始化+主题+内容树组合+首帧绘制
     * （含 blur RenderEffect 着色器首编译）后摘窗。池内 composition/lifecycle 保留，
     * 真呼出走 built=true 快路径——首呼出不再吃一次性装配成本。世代守卫：保持期内
     * 真 show() 到来则照常 detach+世代自增，本预热摘窗自动失效。
     */
    fun warmup(context: Context, apps: List<FanAppInfo>, quickApps: List<FanAppInfo>) {
        if (built) return
        density = context.resources.displayMetrics.density
        config = buildFanConfig()
        val dm = context.resources.displayMetrics
        // 锚点取屏心（纯占位——预热只求组合/绘制管线跑通，几何正确性无关紧要）
        pendingInput = GeometryInput(
            dm.widthPixels * 0.5f, dm.heightPixels * 0.5f, apps, quickApps, false
        )
        resetInteractionState()
        buildComposition()
        built = true
        val wrapper = wrapperView ?: return
        resetWindowVisibility()
        if (wrapper.isAttachedToWindow) detachWindow()
        attachGen++
        val params = buildWindowParams().apply {
            width = 1
            height = 1
            x = -4
            y = -4
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        currentParams = params
        val gen = attachGen
        try {
            windowManager?.addView(wrapper, params)
        } catch (e: Throwable) {
            HLog.w(TAG, "warmup attach failed: ${e.message}")
            detachWindow()
            return
        }
        OneShotPreDrawListener.add(wrapper) { computeAndPublishGeometry(); true }
        wrapper.post {
            mainHandler.postDelayed({
                if (gen == attachGen) {
                    HLog.i(TAG, "warmup: detach after assembly (gen=$gen)")
                    detachWindow()
                }
            }, WARMUP_HOLD_MS)
        }
        HLog.i(TAG, "warmup: 1x1 offscreen assembly attached (gen=$gen), ${apps.size} apps, ${quickApps.size} quick")
    }

    // 窗口在屏上的原点（每手势 DOWN 刷新）：命中测试必须与渲染同处窗口本地坐标系。
    // 若 overlay 窗口被系统 inset（让出状态栏等），raw 屏幕坐标与本地坐标会差出
    // 一个状态栏高度（实测≈110px），"指到的图标"与"命中的扇区"系统性错一位
    private var originValid = false
    private val viewOrigin = IntArray(2)

    /** 选中回调第二参 = 本项是否已被悬停翻转（停留在同项达阈值，见 [altModeArmedState]）。 */
    var onAppSelected: ((FanAppInfo, Boolean) -> Unit)? = null
    var onQuickAppSelected: ((FanAppInfo, Boolean) -> Unit)? = null
    var onDismiss: (() -> Unit)? = null

    /** 常驻点选态（fanPersistentOnRelease，13.1 同批新增）：由 [FanMenuController] 在
     *  "手势结束未提交选中"或"装配中已松手"时置位。released 态下：UP 直接点按即开、
     *  跳过 [selectGuard] 拖选判定，DOWN 未命中任何图标=点空白 → onOutsideTap 收起。 */
    @Volatile private var released = false
    var onOutsideTap: (() -> Unit)? = null

    // ===== 组竖向弹层（2026-10-31；替代 QuickExpandMachine 的悬停展开 + 换几何）=====
    /** 当前打开的组弹层（null=未打开）。弹层打开期间触摸只走 [handlePopupTouch]。 */
    private val popupState: MutableState<GroupPopupUi?> = mutableStateOf(null)
    /** 打开弹层对应的快捷栏索引（-1=未打开），用于"再点组图标=收起" */
    private var popupGroupIndex = -1

    /** 窗口自身收到的触摸（不经 controller 转发的路径）；controller 用它续看门狗。 */
    var onWindowTouch: (() -> Unit)? = null

    /** 悬停展开组：当前悬停的组图标索引与起点（-1=不在组上；换项即重置）。 */
    private var hoverGroupIndex = -1
    private var hoverGroupSince = 0L

    // ===== 悬停切换打开方式（2026-12-23，issue #19）=====
    // 选中支持翻转的项（hoverFlipEligible）起计时，停留达阈值（HOVER_MODE_SWITCH_MS）
    // 仍停在同项 ⇒ altModeArmedState 置位（组合层据此把选中框/标题变色）；换项/取消/
    // 松手即清。手指静止不产生 MOVE ⇒ 必须用 Handler 定时器，不能学组悬停那样等事件到达。
    // 归属：altHoverRunnable 由本对象排到 mainHandler；resetInteractionState（show/warmup/
    // detach 调用）与 releaseForReload（整表清除）负责撤销，池化跨呼出靠 reset 清零。
    private val altModeArmedState: MutableState<Boolean> = mutableStateOf(false)
    private var altHoverKey: String? = null
    private val altHoverRunnable = Runnable {
        val key = altHoverKey ?: return@Runnable
        altModeArmedState.value = true
        HLog.i(TAG, "hover flip armed: $key (release now opens in alternate mode)")
    }

    /** 强制清掉悬停翻转计时与置位（换手势/收窗/进弹层等终点调用）。 */
    private fun cancelAltHover() {
        mainHandler.removeCallbacks(altHoverRunnable)
        altHoverKey = null
        if (altModeArmedState.value) altModeArmedState.value = false
    }

    /**
     * 选中身份变化时更新悬停计时：同 key 续计（项内微移不重置），key 变化重计时，
     * key=null（无选中/项不支持翻转）直接清。总开关关时只记 key 不排定时器。
     */
    private fun updateAltHover(key: String?) {
        if (altHoverKey == key) return
        mainHandler.removeCallbacks(altHoverRunnable)
        altHoverKey = key
        altModeArmedState.value = false
        if (key == null) return
        if (!readBoolean(
                PrefKeys.HOVER_MODE_SWITCH_ENABLED, LayoutDefaults.HOVER_MODE_SWITCH_ENABLED
            )
        ) return
        val flipMs = readInt(PrefKeys.HOVER_MODE_SWITCH_MS, LayoutDefaults.HOVER_MODE_SWITCH_MS)
            .coerceIn(LayoutDefaults.HOVER_MODE_SWITCH_MIN_MS, LayoutDefaults.HOVER_MODE_SWITCH_MAX_MS)
        mainHandler.postDelayed(altHoverRunnable, flipMs.toLong())
    }

    private fun altHoverKeyFor(fanSel: Int, quickSel: Int, geometry: FanGeometry): String? {
        val fanApp = geometry.items.getOrNull(fanSel)?.app
        if (fanApp != null) {
            return if (fanApp.hoverFlipEligible) "fan:$fanSel:${fanApp.key.wire}" else null
        }
        val quickApp = geometry.quickApps.getOrNull(quickSel)?.takeIf { it.group == null }
        if (quickApp != null) {
            return if (quickApp.hoverFlipEligible) "quick:$quickSel:${quickApp.packageName}" else null
        }
        return null
    }

    /** 提交点判据：本次提交项与计时项同一且定时器已置位，才算翻转成立。 */
    private fun flippedFor(key: String?): Boolean =
        key != null && altHoverKey == key && altModeArmedState.value
    /** 点组图标收起弹层后，同一条手势的 UP 必须被吞掉——否则主路径会把它当"点了组图标"再展开。 */
    private var swallowUpAfterPopupClose = false

    /** 组弹层是否开着（宿主 → 控制器的"松手后别收窗"判据）。 */
    fun isGroupPopupOpen(): Boolean = popupState.value != null

    /**
     * 孤儿 UP 防护（OS4 借道路径实测，2026-10-04）：
     *
     * p7 借道路径下扇窗是在**用户手指仍在屏上**时打开的（该手势的 DOWN 已被系统/launcher
     * 消费，扇窗永远拿不到配对 DOWN）。手指抬起时这条流的 UP 会落到扇窗上，`released`
     * 点选态 + 距锚点很远 ⇒ 被判成"点空白"⇒ `TAP_OUTSIDE` 立即收起。
     * 实测三连：show 后 0.64~0.80s 必收，UP `dist=810/1145/782`、`dwell=0` ⇒ 观感是
     * "扇形一闪就没、也拖不动"。
     *
     * 判据：本窗口会话内**没见过 DOWN**、且 `event.downTime` 早于本窗展示时刻 ⇒
     * 该事件属于呼出前那条手势的尾巴，直接吞掉，不参与选中/点空白判定。
     * 真实点空白或窗口内滑动必然先有自己的 DOWN（downTime ≥ 展示时刻）⇒ 不受影响。
     */
    private var sawDownInSession = false
    private var sessionDownTime = 0L
    private var shownUptime = 0L

    fun setReleased(v: Boolean) {
        released = v
    }

    private class GeometryInput(
        val anchorX: Float,
        val anchorY: Float,
        val apps: List<FanAppInfo>,
        val quickApps: List<FanAppInfo>,
        val isLandscape: Boolean,
        val cornerAnchor: Boolean = false
    )

    fun show(
        anchorX: Float,
        anchorY: Float,
        apps: List<FanAppInfo>,
        quickApps: List<FanAppInfo>,
        isLandscape: Boolean,
        cornerAnchor: Boolean = false
    ) {
        val wm = windowManager
            ?: (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .also { windowManager = it }
        density = context.resources.displayMetrics.density
        wallpaperDisplay = androidx.compose.ui.unit.IntSize(
            context.resources.displayMetrics.widthPixels,
            context.resources.displayMetrics.heightPixels
        )
        config = buildFanConfig()
        // 诊断（迭代二 P5）：呼出时回显实际读到的配置值——对照滑条改动可判定
        // hook 侧 prefs 是否实时同步（stale=快照不更新）
        HLog.i(
            TAG,
            "config: icon=${config.iconSizeDp} inner=${config.innerRadiusDp}d outer=${config.outerRadiusDp}d " +
                "dead=${config.deadZoneDp}d outerN=${config.maxAppsOuter} innerN=${config.maxAppsInner} landscape=$isLandscape " +
                "fog=${readFloat(PrefKeys.FAN_FOG_INTENSITY, LayoutDefaults.FAN_FOG_INTENSITY)} " +
                "dim=${readBoolean(PrefKeys.FAN_DIM_ENABLED, LayoutDefaults.FAN_DIM_ENABLED)}"
        )
        pendingInput = GeometryInput(anchorX, anchorY, apps, quickApps, isLandscape, cornerAnchor)
        resetInteractionState()
        // 壁纸磨砂（0914 用户拍板"优先 miuix 内部采样"）：launcher 与 :ui 双宿主同接、
        // 共用同一张壁纸图（0915 用户拍板）——竖屏桌面采样内容=真实背景；横屏 :ui 垫的
        // 也是壁纸（内容非游戏画面，用户接受）。位图由 WallpaperSampler 在 init 空闲期
        // 预载，peek 零 binder；冷缓存退亚克力
        if (context.packageName == "com.miui.home" ||
            context.packageName == "com.miui.securitycenter"
        ) {
            com.lsp.hypersidebar.util.WallpaperSampler.refreshIfStale(context)
            wallpaperBitmap = com.lsp.hypersidebar.util.WallpaperSampler.peek()
        }

        // 耗时锚点（呼出卡顿归因）：firstBuild=首次装配（Compose 运行时类加载+首次组合，
        // 项目实测 ~250-300ms）；addView=窗口创建 binder+首帧前成本，每次呼出都发生
        val firstBuild = !built
        if (!built) {
            buildComposition()
            built = true
        }
        val wrapper = wrapperView ?: return
        try {
            // 防御：池化后理论上 dismiss 必摘窗口，但 compose 内部 onDismiss 等路径
            // 若留下挂载态，重复 addView/setContentView 会直接抛——先收敛到摘除态
            resetWindowVisibility()   // hideForLaunch 留下的 INVISIBLE 必须在这里还原
            if (wrapper.isAttachedToWindow) detachWindow()
            detachRetries = 0
            val tAddMs = SystemClock.elapsedRealtime()
            // 世代自增：在场的收拢回调/兜底定时器全部失效（收拢中再呼出=打断收拢直接重开）
            attachGen++
            // 背景来源解析（Route D 0915 定稿：单项下拉，取代旧三开关互斥）。三档：
            //  · 亚克力（默认）——不取背后内容，板自身即材质（主题混色 + 提亮 + 颗粒）
            //  · 采样壁纸——miuix 内部采样，板材质完整生效，形状任意（横竖屏共用同一张壁纸）
            //  · 透明——不取背后内容也不加材质
            // 失效则降级：壁纸档拿不到位图时退无来源，板永远有材质。
            // 注：原「系统裁剪模糊（Dialog 背景模糊）」与「FLAG_BLUR_BEHIND 全屏景深」都已退役
            //（前者区域恒等于窗口矩形，与楔形板形打架；后者 MIUI 实现为整屏糊，2026-10-25 撤档）。
            blurSource = resolveBlurSource(
                pref = readString(PrefKeys.FAN_BLUR_SOURCE, LayoutDefaults.FAN_BLUR_SOURCE_DEFAULT),
                wallpaperReady = wallpaperBitmap != null
            )
            // 壁纸对位的窗口原点不在这里清零：由 computeAndPublishGeometry 在挂窗后实测覆盖
            //（首帧绘制前，晚于本处；见该函数注释）
            val params = buildWindowParams()
            currentParams = params
            // 新会话：本窗展示时刻 + 未见过 DOWN（孤儿 UP 防护的判据基线，见 sawDownInSession）
            shownUptime = SystemClock.uptimeMillis()
            sawDownInSession = false
            sessionDownTime = 0L
            wm.addView(wrapper, params)
            HLog.i(TAG, "addView: ${SystemClock.elapsedRealtime() - tAddMs}ms source=$blurSource")
        } catch (e: Throwable) {
            HLog.e(TAG, "Failed to attach fan window", e)
            detachWindow()
            throw e // 上抛给 controller：失败可观测（熔断计数）并弃池
        }
        // 首帧绘制前算几何（origin-before-geometry，1B）：悬浮窗被系统 inset 后
        // 真实原点/尺寸只有布局后才可知。池化后视图多次 attach，OneShot 逐 show 重挂
        OneShotPreDrawListener.add(wrapper) { computeAndPublishGeometry(); true }
        HLog.i(TAG, "fan window attached (pooled=$built, firstBuild=$firstBuild), ${apps.size} apps, ${quickApps.size} quick")
    }

    /**
     * 背景来源解析（Route D 0915，2026-10-25 收敛为三档）：亚克力 = 无来源（板自身即材质，
     * 最稳、默认）；采样壁纸 = 唯一拿得到真像素的通道（模糊/混色/噪点全部生效、形状任意；
     * 横竖屏共用同一张图，0915 用户拍板），壁纸未就绪则降级为无来源；透明直通。
     */
    private fun resolveBlurSource(
        pref: String,
        wallpaperReady: Boolean
    ): FanBackdropSource = when (pref) {
        PrefKeys.FAN_BLUR_SOURCE_ACRYLIC -> FanBackdropSource.NONE

        PrefKeys.FAN_BLUR_SOURCE_WALLPAPER ->
            if (wallpaperReady) FanBackdropSource.WALLPAPER else FanBackdropSource.NONE

        PrefKeys.FAN_BLUR_SOURCE_TRANSPARENT -> FanBackdropSource.TRANSPARENT

        // 非法/未知取值（含旧 auto/behind/off/dialog）：按默认档解析（单一来源，改默认无需改这里）
        else -> resolveBlurSource(LayoutDefaults.FAN_BLUR_SOURCE_DEFAULT, wallpaperReady)
    }

    /** 逐呼出重置交互态（几何清空 → 首帧前不渲染，touch/选中态归零）。 */
    private fun resetInteractionState() {
        geometryState.value = null
        publishTouch(0f, 0f, 3, -1)
        shownSize = null
        geometryRetry = 0
        lastSelectedFanIndex = -1
        lastSelectedQuickIndex = -1
        originValid = false
        selectGuard.reset()
        // 组弹层随呼出清零（重复呼出 20 次无残留）
        popupState.value = null
        popupGroupIndex = -1
        hoverGroupIndex = -1
        hoverGroupSince = 0L
        cancelAltHover()
    }

    private fun computeAndPublishGeometry() {
        val input = pendingInput ?: return
        val wrapper = wrapperView ?: return
        if (wrapper.width <= 0 || wrapper.height <= 0) {
            if (geometryRetry++ < 1) {
                wrapper.post { computeAndPublishGeometry() }
            } else {
                HLog.w(TAG, "geometry skip: win=${wrapper.width}x${wrapper.height}")
            }
            return
        }
        // 转屏窗口期：show 时定格的方向与当前 Configuration 不一致 ⇒ 收窗，不画错位几何。
        val cfgLand = context.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (cfgLand != input.isLandscape) {
            HLog.w(
                TAG,
                "geometry skip: orientation changed cfgLand=$cfgLand input=${input.isLandscape}"
            )
            onWindowResized?.invoke()
            return
        }
        geometryRetry = 0
        val loc = IntArray(2)
        runCatching { wrapper.getLocationOnScreen(loc) }
        // 壁纸对位：把实测窗口原点交给渲染层（采样壁纸按屏幕还原后再平移这个原点）。
        // 必须写在 geometryState 赋值之前——这个字段不是 state，靠这次 geometry 变更驱动重组时被读到
        wallpaperOffset = androidx.compose.ui.unit.IntOffset(loc[0], loc[1])
        // 窗口恒为全屏 overlay：边距自适应直接用窗口本地系（锚点减去窗口实际原点）
        val g = computeFanGeometry(
            Offset(input.anchorX - loc[0], input.anchorY - loc[1]),
            IntSize(wrapper.width, wrapper.height),
            input.apps, input.quickApps, config, density, input.isLandscape,
            input.cornerAnchor
        )
        geometryState.value = g
        shownSize = IntSize(wrapper.width, wrapper.height)
        HLog.i(
            TAG,
            "geometry: origin=(${loc[0]},${loc[1]}) winSize=(${wrapper.width},${wrapper.height}) " +
                "rawAnchor=(${input.anchorX.toInt()},${input.anchorY.toInt()}) anchor=(${g.anchor.x.toInt()},${g.anchor.y.toInt()}) " +
                "outer=${g.outerRadius.toInt()} inner=${g.innerRadius.toInt()} " +
                "span=[${g.startAngle.toInt()},${g.endAngle.toInt()}] icon=${g.iconSize} " +
                "quickBar=(${g.quickBarX.toInt()},${g.quickBarY.toInt()})"
        )
    }

    /** composition/视图树一次性构建（池化后不再重建）。 */
    private fun buildComposition() {
        val lcOwner = FanLifecycleOwner()
        lifecycleOwner = lcOwner
        lcOwner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lcOwner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        val composeView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(lcOwner)
            setViewTreeSavedStateRegistryOwner(lcOwner)
            setContent {
                FanMenuWithTheme {
                    val themeColors = extractFanThemeColors()
                    // 几何未就绪（首帧布局前）不渲染任何内容——无错位闪烁；
                    // 状态就绪后重组出现扇形（晚一帧，~16ms 不可感知）
                    geometryState.value?.let { g ->
                        FanMenuCompose(
                            geometry = g,
                            touchState = touchState,
                            popup = popupState,
                            colors = themeColors,
                            // 路线 C 视觉参数：逐呼出随重组重读（几何状态变化驱动），
                            // 与 extractFanThemeColors 同一读取模式
                            fogIntensity = readFloat(
                                PrefKeys.FAN_FOG_INTENSITY, LayoutDefaults.FAN_FOG_INTENSITY
                            ),
                            dimEnabled = readBoolean(
                                PrefKeys.FAN_DIM_ENABLED, LayoutDefaults.FAN_DIM_ENABLED
                            ),
                            source = blurSource,
                            wallpaper = if (blurSource == FanBackdropSource.WALLPAPER) wallpaperBitmap else null,
                            wallpaperOffset = wallpaperOffset,
                            wallpaperDisplay = wallpaperDisplay,
                            exitTick = exitTickState.value,
                            altModeArmed = altModeArmedState.value,
                            onExitFinished = { finishExitFromCompose() },
                            onAppSelected = { app, flipped -> onAppSelected?.invoke(app, flipped) },
                            onQuickAppSelected = { app, flipped ->
                                onQuickAppSelected?.invoke(app, flipped)
                            },
                            // compose 内部请求收起 → 走同一 dismiss 语义（收拢+摘窗+通知 controller）
                            onDismiss = { dismiss() }
                        )
                    }
                }
            }
        }
        this.composeView = composeView

        val wrapper = object : FrameLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val rawX = event.rawX
                val rawY = event.rawY
                // 窗口原点带有效性持续重试：DOWN 可能早于布局完成（getLocationOnScreen
                // 返回 0），每个事件都重试直到捕获有效原点（attach 且有宽度）
                if (!originValid && isAttachedToWindow && width > 0) {
                    runCatching { getLocationOnScreen(viewOrigin) }
                    originValid = true
                    HLog.i(TAG, "fan origin=(${viewOrigin[0]},${viewOrigin[1]}) size=(${width},${height})")
                }
                // 几何未就绪（首帧布局前的 ~1 帧）：消费事件不解析——屏上无渲染，无图标
                // 可命中；事件归属本手势，漏给下层应用会成幽灵触摸
                val geometry = geometryState.value ?: return true
                val density = context.resources.displayMetrics.density
                // 行为规则 4：实际死区 = max(deadZone×density, innerRadius×0.08)，上限 60px；
                // 圆心 = 锚点（几何层不平移，PRD §9.5），选区计算直接用 geometry.anchor
                // （与渲染同一坐标源）
                val deadZonePx = maxOf(config.deadZoneDp * density, geometry.innerRadius * 0.08f).coerceAtMost(60f)
                val innerCancelPx = ((geometry.innerRadius * 0.85f - geometry.iconSize * density * 0.5f) * 0.75f)
                val outerCancelPx = ((geometry.outerRadius + geometry.iconSize * density * 0.5f) * 1.25f)
                val ax = geometry.anchor.x
                val ay = geometry.anchor.y
                val x = rawX - viewOrigin[0]
                val y = rawY - viewOrigin[1]
                val dx = x - ax
                val dy = y - ay
                val dist = sqrt(dx * dx + dy * dy)
                // 孤儿手势防护（OS4 借道路径，2026-10-04 实测）：本窗展示前就已开始的那条手势，
                // 其余下事件会迟到地落到刚呼出的扇窗上，点选态下被当成"点空白"立即收起
                // （实测 show 后 0.64~1.2s 必收）。两种投递形态都要挡：
                //   ① 只收到 UP/CANCEL（DOWN 被系统消费掉了）；
                //   ② 先收到一个**带着原始 downTime 的重新投递 DOWN**（新窗口出现时的标准
                //      行为），再收到同 downTime 的 UP。
                // 统一判据：`event.downTime < shownUptime` = 该事件属于呼出前的手势。
                // 真实点选/窗内滑动必然从本窗展示之后开始（downTime ≥ shownUptime）⇒ 不受影响。
                // B2 流驱动旁路：转发流的 DOWN/UP 恒满足 preShowGesture（呼出发生在按住
                // 期间）⇒ 旗标置位期间放行，否则拖选永无法提交（1005 15:54 导出实锤）。
                // 窗体自身收到的原始尾巴不带旗标 ⇒ 照旧被吞（两条投递路径就此分离）。
                val preShowGesture = shownUptime != 0L && event.downTime < shownUptime &&
                    !B2StreamDispatch.active
                if (preShowGesture) {
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        // 形态 ② 的起始：不承认它，避免后续 UP 被算成一次"点空白"
                        return true
                    }
                    if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                        HLog.i(
                            TAG,
                            "orphan ${if (event.action == MotionEvent.ACTION_UP) "UP" else "CANCEL"} swallowed " +
                                "(pre-show gesture tail): downTime=${event.downTime} shown=$shownUptime " +
                                "raw=(${rawX.toInt()},${rawY.toInt()}) dist=${dist.toInt()}"
                        )
                        return true
                    }
                    // 呼出前那条手势的残留 MOVE 会提前点亮高亮项并启动 selectGuard 计时
                    //（B2StreamDispatch 旁路只放行转发流，窗口直收的原始尾巴不带旗标）⇒ 一并吞掉
                    if (event.action == MotionEvent.ACTION_MOVE) return true
                }
                if (event.action == MotionEvent.ACTION_DOWN) {
                    sawDownInSession = true
                    sessionDownTime = event.downTime
                }
                onWindowTouch?.invoke()
                // 组弹层打开时独占触摸：弹层内点选/收层，弹层外点按 = 收起（不启动弧上应用）
                popupState.value?.let { ui ->
                    // 返回 false = 这条手势已离开弹层（或 DOWN 落在弹层外）：已关层，
                    // **落回主路径**继续按普通选中处理（否则"展开后收不起/选不了别的组"）。
                    if (handlePopupTouch(event, ui, geometry, x, y)) return true
                }
                // 刚用"再点组图标"收起弹层：这条手势的 UP 不能再走主路径（会被当成重新展开）
                if (swallowUpAfterPopupClose) {
                    if (event.action == MotionEvent.ACTION_UP ||
                        event.action == MotionEvent.ACTION_CANCEL
                    ) {
                        swallowUpAfterPopupClose = false
                        return true
                    }
                }
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        lastSelectedFanIndex = -1
                        lastSelectedQuickIndex = -1
                        hoverGroupIndex = -1
                        hoverGroupSince = 0L
                        selectGuard.reset()
                        // 采集层 v2：DOWN 即起点，位移从这一刻开始累加
                        StatsRecorder.onFanMove(x, y)
                        val (fanSel, quickSel) = resolveSelection(
                            x, y, dx, dy, dist, deadZonePx, geometry
                        )
                        selectGuard.onSelection(
                            selectionKey(fanSel, quickSel), SystemClock.uptimeMillis()
                        )
                        // 常驻点选态：未命中任何图标/快捷项=点空白 → 收起并吞掉该次点击
                        //（用户拍板"点外收起+吞点击"，防误触底层）。窗口全屏，常驻期间
                        // 底层收不到任何触摸；收起后下一次触摸自然回归底层。
                        if (released && fanSel == -1 && quickSel == -1) {
                            Log.d(TAG, "persistent tap outside → dismiss")
                            publishTouch(x, y, 2, -1, -1)
                            onOutsideTap?.invoke()
                            return true
                        }
                        if (fanSel != -1 || quickSel != -1) {
                            StatsRecorder.onFanPreselected()
                        }
                        publishTouch(x, y, 0, fanSel, quickSel)
                        updateAltHover(altHoverKeyFor(fanSel, quickSel, geometry))
                        Log.d(TAG, "touch DOWN fan=$fanSel quick=$quickSel dist=${dist.toInt()}")
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        StatsRecorder.onFanMove(x, y)
                        val prevFan = lastSelectedFanIndex
                        val prevQuick = lastSelectedQuickIndex

                        // 外取消豁免（迭代四 §1.1）：快捷栏在锚点 712px 外本就落在外取消
                        // 半径之外，栏上滑动会被 CLEAR/重命中振荡清掉高亮（1C 实测）。
                        // 命中圈(0.8 图标距)覆盖栏间隙，栏外空白仍正常取消；内取消（滑回锚点）不豁免
                        val inCancelZone = dist < innerCancelPx ||
                            (dist > outerCancelPx && calcQuickAppCandidate(x, y, geometry) == -1)
                        if (inCancelZone && (prevFan != -1 || prevQuick != -1)) {
                            lastSelectedFanIndex = -1
                            lastSelectedQuickIndex = -1
                            selectGuard.reset()
                            publishTouch(x, y, 0, -1, -1)
                            updateAltHover(null)
                            Log.d(TAG, "touch CLEAR by cancel zone (inner=${innerCancelPx.toInt()}, outer=${outerCancelPx.toInt()})")
                            return true
                        }

                        val (fanSel, quickSel) = resolveSelection(
                            x, y, dx, dy, dist, deadZonePx, geometry
                        )
                        selectGuard.onSelection(
                            selectionKey(fanSel, quickSel), SystemClock.uptimeMillis()
                        )

                        if (fanSel != prevFan || quickSel != prevQuick) {
                            Log.d(TAG, "sel change: fan $prevFan->$fanSel quick $prevQuick->$quickSel dist=${dist.toInt()}")
                            if (fanSel != -1 || quickSel != -1) StatsRecorder.onFanPreselected()
                        }

                        publishTouch(x, y, 0, fanSel, quickSel)
                        updateAltHover(altHoverKeyFor(fanSel, quickSel, geometry))

                        // 悬停展开组（2026-10-31 用户口径：手指停在组图标上就展开，不必松手）：
                        // 停够 GROUP_HOVER_OPEN_MS 即开层，后续事件由 handlePopupTouch 接管。
                        // 换项/离开组图标都清零，避免"扫过组图标"被误展开。
                        val hoveredGroup = geometry.quickApps.getOrNull(quickSel)
                            ?.takeIf { it.group != null }?.let { quickSel } ?: -1
                        if (hoveredGroup != -1) {
                            val now = SystemClock.uptimeMillis()
                            if (hoverGroupIndex != hoveredGroup) {
                                hoverGroupIndex = hoveredGroup
                                hoverGroupSince = now
                            } else if (now - hoverGroupSince >= LayoutDefaults.GROUP_HOVER_OPEN_MS) {
                                HLog.i(TAG, "group hover-open: idx=$hoveredGroup after ${now - hoverGroupSince}ms")
                                openGroupPopup(geometry.quickApps[hoveredGroup], hoveredGroup, geometry)
                                hoverGroupIndex = -1
                                hoverGroupSince = 0L
                            }
                        } else {
                            hoverGroupIndex = -1
                            hoverGroupSince = 0L
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        // 采集层 v2：UP 现场记取消区与松手时刻（口径要"松手时指尖在哪"，事后推不出）
                        StatsRecorder.onFanUp(
                            when {
                                dist < deadZonePx -> CancelZone.DEAD
                                dist < innerCancelPx -> CancelZone.INNER
                                dist > outerCancelPx -> CancelZone.OUTER
                                else -> CancelZone.IN_BAND
                            },
                            deadZonePx
                        )
                        var fanSel = -1
                        var quickSel = -1
                        val commitAllowed: Boolean
                        val nowUp = SystemClock.uptimeMillis()
                        if (released) {
                            // 点选态：点按即开，跳过拖选判定与拖选取消区（点空白已在 DOWN 分支收起）
                            fanSel = lastSelectedFanIndex
                            quickSel = lastSelectedQuickIndex
                            if (fanSel !in geometry.items.indices && quickSel !in geometry.quickApps.indices) {
                                val r = resolveSelection(x, y, dx, dy, dist, deadZonePx, geometry)
                                fanSel = r.first
                                quickSel = r.second
                            }
                            commitAllowed = true
                        } else {
                            // 非点选态（OS4 侧边中带拖选）：松手位置重新 resolve（含分数迟滞，
                            // 不会跳到相邻项），并与 MOVE 同口径查取消区 + [selectGuard] 停留门，
                            // 挡住"快速滑过图标即抬手"和"甩到取消区再松手"两类误触。
                            val r = resolveSelection(x, y, dx, dy, dist, deadZonePx, geometry)
                            fanSel = r.first
                            quickSel = r.second
                            val inCancelZone = dist < innerCancelPx ||
                                (dist > outerCancelPx && calcQuickAppCandidate(x, y, geometry) == -1)
                            commitAllowed = !inCancelZone &&
                                selectGuard.canCommit(selectionKey(fanSel, quickSel), nowUp)
                        }
                        val deg = Math.toDegrees(Math.atan2(dy.toDouble(), dx.toDouble()))
                        val hitItem = geometry.items.getOrNull(fanSel)
                        HLog.i(
                            TAG,
                            "UP commit: local=(${x.toInt()},${y.toInt()}) raw=(${rawX.toInt()},${rawY.toInt()}) " +
                                "dist=${dist.toInt()} deg=${"%.1f".format(deg)} fan=$fanSel" +
                                (hitItem?.let {
                                    " [${it.app.packageName} ang=${"%.1f".format(it.angle)} rad=${it.radius.toInt()} ctr=(${it.centerX.toInt()},${it.centerY.toInt()})]"
                                } ?: "") +
                                " quick=$quickSel released=$released commit=$commitAllowed " +
                                "guardMs=${selectGuard.elapsedMs(nowUp)}"
                        )

                        val anySelected = commitAllowed && fanSel in geometry.items.indices
                        val anyQuick = commitAllowed && quickSel in geometry.quickApps.indices
                        // 翻转判据在清计时**之前**定格：提交项与悬停计时项一致且已置位才成立
                        val flipped = flippedFor(altHoverKeyFor(fanSel, quickSel, geometry))
                        cancelAltHover()
                        when {
                            anySelected -> {
                                publishTouch(x, y, 2, fanSel, quickSel)
                                HLog.i(TAG, "selected fan: ${geometry.items[fanSel].app.packageName}")
                                onAppSelected?.invoke(geometry.items[fanSel].app, flipped)
                            }
                            anyQuick -> {
                                publishTouch(x, y, 2, fanSel, quickSel)
                                val item = geometry.quickApps[quickSel]
                                if (item.group != null) {
                                    // 组=入口不是动作：松手展开弹层，扇保持（不启动、不收起）
                                    openGroupPopup(item, quickSel, geometry)
                                } else {
                                    HLog.i(TAG, "selected quick: ${item.packageName}")
                                    onQuickAppSelected?.invoke(item, flipped)
                                }
                            }
                            else -> {
                                publishTouch(x, y, 2, -1, -1)
                                // 点选态快捷栏点按兜底；非点选态统一走拖选判定，不再额外兜底启动
                                if (released) handleQuickBarTap(x, y, geometry)
                            }
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        publishTouch(x, y, 3, -1, -1)
                        lastSelectedFanIndex = -1
                        lastSelectedQuickIndex = -1
                        hoverGroupIndex = -1
                        hoverGroupSince = 0L
                        selectGuard.reset()
                        cancelAltHover()
                    }
                }
                return super.dispatchTouchEvent(event)
            }
        }
        wrapper.addView(composeView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        wrapper.setViewTreeLifecycleOwner(lcOwner)
        wrapper.setViewTreeSavedStateRegistryOwner(lcOwner)
        this.wrapperView = wrapper
        // 池化复用：监听只加一次。shownSize 由 computeAndPublishGeometry 在首帧后写入；
        // 转屏/inset 让窗口尺寸变化 >32px 时收窗（M25），不留下按旧坐标画的扇形。
        wrapper.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val now = androidx.compose.ui.unit.IntSize(r - l, b - t)
            val prev = shownSize ?: return@addOnLayoutChangeListener
            if (kotlin.math.abs(now.width - prev.width) > 32 ||
                kotlin.math.abs(now.height - prev.height) > 32
            ) {
                shownSize = now
                HLog.w(TAG, "window resized $prev → $now while shown → notify controller")
                onWindowResized?.invoke()
            }
        }
    }

    private fun buildWindowParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

    /** 摘窗口并复位交互态（不动 composition/lifecycle——池化复用的前提）。 */
    private fun detachWindow() {
        val wv = wrapperView ?: return
        try {
            windowManager?.removeViewImmediate(wv)
        } catch (e: Throwable) {
            // "not attached"= 窗口已不在（等价摘除成功）；**其余异常不能假定已脱离**——
            // 残留的全屏窗会把下层每个触摸都标成 FLAG_WINDOW_IS_OBSCURED
            //（LSPosed 的"屏蔽被遮盖触摸"会整条丢弃），所以下面必须复核
            HLog.w(TAG, "removeView failed (verifying): ${e.message}")
        }
        if (wv.isAttachedToWindow) {
            // 移除未生效：先把窗口退化成"不可见"（alpha 0 + NOT_TOUCHABLE），
            // AOSP InputDispatcher::canBeObscuredBy 明确把这种窗视为不存在；再投帧重试
            HLog.e(TAG, "detachWindow: still attached after remove, forcing alpha=0")
            forceWindowTransparent()
            if (detachRetries < DETACH_RETRY_MAX) {
                detachRetries++
                val gen = attachGen
                mainHandler.postDelayed({
                    // 世代守卫：期间 re-show 已复用该窗时不得再摘
                    if (gen == attachGen) detachWindow()
                }, DETACH_RETRY_MS)
            }
        } else {
            detachRetries = 0
        }
        resetInteractionState()
    }

    /**
     * 遮挡安全终态：窗口保留但 alpha 0 + NOT_TOUCHABLE。
     * AOSP 判据：上层窗口只有「alpha==0 且 NOT_TOUCHABLE」才等同不可见，不再参与
     * FLAG_WINDOW_IS_OBSCURED / 部分遮挡；触摸事件照常落到下层应用。
     */
    private fun forceWindowTransparent() {
        val wv = wrapperView ?: return
        val params = currentParams ?: return
        runCatching {
            params.alpha = 0f
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            windowManager?.updateViewLayout(wv, params)
        }.onFailure { HLog.w(TAG, "forceWindowTransparent failed: ${it.message}") }
    }

    /**
     * 启动前视觉摘除（2026-12-06 用户实测：扇形被截进「超级小爱」的识屏截图）。
     *
     * 只置 NOT_TOUCHABLE 不够——收拢动画还要画 ~150ms，目标首帧截屏正好把它拍进去。
     * 这里直接把窗口 α=0 + INVISIBLE，并**等下一帧**再回调启动，保证目标起来时扇窗已不可见。
     *
     * 不用 FLAG_SECURE：那会让扇窗区域在截图里变成黑块，同样污染识屏输入。
     */
    fun hideForLaunch(onHidden: () -> Unit) {
        val wv = wrapperView
        if (wv == null || !wv.isAttachedToWindow) {
            onHidden()
            return
        }
        forceWindowTransparent()
        runCatching { wv.visibility = android.view.View.INVISIBLE }
            .onFailure { HLog.w(TAG, "hideForLaunch: visibility failed: ${it.message}") }
        // 证据行：与随后 launch 的日志顺序配对，验证"先不可见、后启动"（真机截图取证用）
        HLog.i(TAG, "hideForLaunch: window hidden (alpha=0, INVISIBLE), launch deferred 1 frame")
        wv.post { onHidden() }
    }

    fun dismiss() {
        val wv = wrapperView
        // 无内容可收拢（未挂载/几何未出）或未构建：维持旧瞬时语义，直接摘
        if (wv == null || !built || !wv.isAttachedToWindow || geometryState.value == null) {
            detachWindow()
            onDismiss?.invoke()
            return
        }
        // 收拢三防线之一：触摸立即穿透（交互零延迟，画面再收 150ms）
        setWindowNotTouchable()
        val gen = attachGen
        pendingExitGen = gen
        exitTickState.value = exitTickState.value + 1
        // 收拢动画（~150ms）结束点仍未摘窗 ⇒ 组合回调丢失：先把窗置全透明退出遮挡判定，
        // 不让"透明的全屏窗"在系统侧继续算遮挡（LSPosed 防劫持会因此整页不可点）
        mainHandler.postDelayed({
            if (gen == attachGen && wrapperView?.isAttachedToWindow == true) {
                HLog.w(TAG, "dismiss: exit animation lost, forcing transparent before fallback")
                forceWindowTransparent()
            }
        }, EXIT_FORCE_TRANSPARENT_MS)
        // 收拢三防线之三：兜底摘窗（组合死亡/协程丢失；世代守卫幂等，正常路径先到先摘）
        mainHandler.postDelayed({ teardownIfCurrent(gen) }, EXIT_FALLBACK_MS)
        HLog.i(TAG, "dismiss: exit animation requested (gen=$gen)")
    }

    /** 组合内收拢动画完成回调 → 摘窗（世代不符=收拢中已被 re-show 打断，忽略）。 */
    private fun finishExitFromCompose() {
        teardownIfCurrent(pendingExitGen)
    }

    /** 世代守卫摘窗：摘除+清交互态+通知 controller。幂等（世代自增后重复调用无效）。 */
    private fun teardownIfCurrent(gen: Int) {
        if (gen == -1 || gen != attachGen) return
        attachGen++
        pendingExitGen = -1
        // 先退化再摘：即便 remove 失败，窗口也已经是 alpha 0 + NOT_TOUCHABLE（不遮挡）
        forceWindowTransparent()
        detachWindow()
        onDismiss?.invoke()
    }

    /** 收拢启动即断触摸：窗口仍挂载但事件全穿透到下层（返回手势/点击零拦截）。 */
    private fun setWindowNotTouchable() {
        val params = currentParams ?: return
        runCatching {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            windowManager?.updateViewLayout(wrapperView, params)
        }.onFailure { HLog.w(TAG, "setNotTouchable failed: ${it.message}") }
    }

    /**
     * 复位池化视图的可见性（2026-12-06）。
     *
     * [hideForLaunch] 为了让截屏拍不到扇形，会把 wrapper 置 `INVISIBLE`；池化复用的前提是
     * 同一个 View 跨呼出存活 ⇒ 下次 [show] 若不还原，窗口虽然挂上了、画面却是不可见的
     * （真机表现为"第二次呼不出来"，日志里 show 一切正常）。两个 attach 点都必须调。
     */
    private fun resetWindowVisibility() {
        runCatching { wrapperView?.visibility = android.view.View.VISIBLE }
            .onFailure { HLog.w(TAG, "resetWindowVisibility failed: ${it.message}") }
    }

    /** 全量销毁（弃池时）：controller 在 show 失败后调用，host 不得再复用。 */
    fun destroy() {
        attachGen++ // 在场收拢回调/兜底全部失效
        detachWindow()
        composeView?.let { cv ->
            composeView = null
            runCatching { cv.disposeComposition() }
                .onFailure { HLog.w(TAG, "disposeComposition failed: ${it.message}") }
        }
        lifecycleOwner?.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleOwner?.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        lifecycleOwner = null
        wrapperView = null
        windowManager = null
        currentParams = null
        built = false
        pendingInput = null
        detachRetries = 0
    }

    /**
     * API 102 热重载释放（由 [FanMenuController.releaseForReload] 在主线程调用；幂等）。
     *
     * 为什么必须：本对象是热重载里最"重"的资源持有者——`WindowManager` 悬浮窗、Compose
     * composition、lifecycleOwner、视图树全部绑在本代 classloader 上。**只摘窗口不够**
     * （池化复用的前提正是"composition 跨呼出存活"），必须走 [destroy] 把 composition 与
     * lifecycle 一起释放；主线程 Handler 上还挂着收拢兜底回调（`teardownIfCurrent`）与预热
     * 摘窗回调，它们是旧代闭包，也要一并撤。
     * 释放后本实例**不得再用**（池化语义作废——controller 会清空 host/idleHost，
     * 新代下次呼出重新构造）。
     */
    fun releaseForReload() {
        runCatching { mainHandler.removeCallbacksAndMessages(null) }
            .onFailure { HLog.w(TAG, "handler cleanup failed: ${it.message}") }
        runCatching { destroy() }
            .onFailure { HLog.w(TAG, "release destroy failed: ${it.message}") }
    }

    fun dispatchTouchEvent(event: MotionEvent): Boolean {
        return wrapperView?.dispatchTouchEvent(event) ?: false
    }

    private fun resolveSelection(
        x: Float, y: Float,
        dx: Float, dy: Float,
        dist: Float,
        deadZonePx: Float,
        geometry: FanGeometry
    ): Pair<Int, Int> {
        if (dist < deadZonePx) {
            lastSelectedFanIndex = -1
            lastSelectedQuickIndex = -1
            return -1 to -1
        }

        val quickCandidate = calcQuickAppCandidate(x, y, geometry)
        lastSelectedFanIndex = resolveFanSelection(dx, dy, dist, deadZonePx, geometry)
        lastSelectedQuickIndex = quickCandidate

        return resolveDualSelection(x, y, geometry)
    }

    private fun resolveDualSelection(
        x: Float, y: Float,
        geometry: FanGeometry
    ): Pair<Int, Int> {
        val fanIdx = lastSelectedFanIndex
        val quickIdx = lastSelectedQuickIndex

        return when {
            fanIdx == -1 && quickIdx == -1 -> -1 to -1
            fanIdx == -1 -> -1 to quickIdx
            quickIdx == -1 -> fanIdx to -1
            else -> {
                val touchPos = Offset(x, y)
                val fanItem = geometry.items[fanIdx]
                val fanDist = distance(touchPos, Offset(fanItem.centerX, fanItem.centerY))
                val quickCenter = computeQuickAppCenter(quickIdx, geometry)
                val quickDist = distance(touchPos, quickCenter)
                if (fanDist <= quickDist) fanIdx to -1 else -1 to quickIdx
            }
        }
    }

    private fun computeQuickAppCenter(
        index: Int,
        geometry: FanGeometry
    ): Offset {
        val density = context.resources.displayMetrics.density
        val quickIconPx = geometry.quickIconSize * density
        val pxSpacing = quickIconPx * 0.35f
        val barPadding = quickIconPx * 0.5f
        val cx = geometry.quickBarX + barPadding + index * (quickIconPx + pxSpacing) + quickIconPx / 2f
        val cy = geometry.quickBarY + barPadding + quickIconPx / 2f
        return Offset(cx, cy)
    }

    // ===== 组竖向弹层（2026-10-31）：点组图标展开，子项竖列 + 背板 =====

    /** 打开组弹层（组是入口不是动作：松手展开，扇保持，不启动也不收起）。 */
    private fun openGroupPopup(groupApp: FanAppInfo, groupIndex: Int, geometry: FanGeometry) {
        val children = groupApp.group
        if (children.isNullOrEmpty()) return
        // 进弹层后主轨悬停作废（子项悬停由 handlePopupTouch 另起计时）
        cancelAltHover()
        val density = context.resources.displayMetrics.density
        val p = GroupPopupLayout.compute(
            geometry, groupIndex, children.size, density,
            // 手势锚点：决定弹层朝远离手的一侧展开（2026-12-07）
            anchorX = geometry.anchor.x
        )
        popupGroupIndex = groupIndex
        popupState.value = GroupPopupUi(popup = p, children = children, selectedIndex = -1)
        HLog.i(
            TAG,
            "group popup open: ${groupApp.appName} children=${children.size} " +
                "at=(${p.x.toInt()},${p.y.toInt()}) ${p.width.toInt()}x${p.height.toInt()} anchorRow=${p.anchorRow}"
        )
    }

    private fun closeGroupPopup() {
        if (popupState.value == null) return
        popupState.value = null
        popupGroupIndex = -1
        hoverGroupIndex = -1
        hoverGroupSince = 0L
        cancelAltHover()
        // 高亮/提交目标一起作废：关层后同一条手势的 UP 会走正常提交路径，
        // 残留的 lastSelectedQuickIndex 会把"再点组图标收起"变成"又展开"（来回抖）
        lastSelectedFanIndex = -1
        lastSelectedQuickIndex = -1
        HLog.i(TAG, "group popup closed")
    }

    /**
     * 弹层独占触摸：子项点选 / 点别处收起。
     *
     * 弹层打开期间**不走**扇区提交——否则"点弹层里的空白"会启动弧上高亮的那一项。
     * 命中用图标外扩方块（手指粗一点也点得中），不要求精确落在圆内。
     */
    private fun handlePopupTouch(
        event: MotionEvent,
        ui: GroupPopupUi,
        geometry: FanGeometry,
        x: Float,
        y: Float
    ): Boolean {
        val p = ui.popup
        val hit = GroupPopupLayout.hitIndex(p, x, y)
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                // 再点组图标 = 收起（先收，避免后续 MOVE/UP 被当成新的一次点选）
                if (hit < 0 && calcQuickAppCandidate(x, y, geometry) == popupGroupIndex) {
                    swallowUpAfterPopupClose = true
                    closeGroupPopup()
                    return true
                }
                if (hit >= 0 && hit != ui.selectedIndex) popupState.value = ui.copy(selectedIndex = hit)
                if (hit >= 0) {
                    val child = ui.children[hit]
                    updateAltHover(
                        if (child.hoverFlipEligible) "popup:$hit:${child.packageName}" else null
                    )
                }
                Log.d(TAG, "popup DOWN hit=$hit local=(${x.toInt()},${y.toInt()})")
                if (hit < 0) {
                    // 落在别的快捷项上（弹层跨栏后会盖住栏右侧）⇒ 关层交回主路径，别把它吞掉
                    // 弹层外起手同样关层交回（同一次按下就能去选别的组/图标）
                    closeGroupPopup()
                    return false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (hit >= 0) {
                    if (hit != ui.selectedIndex) popupState.value = ui.copy(selectedIndex = hit)
                    val child = ui.children[hit]
                    updateAltHover(
                        if (child.hoverFlipEligible) "popup:$hit:${child.packageName}" else null
                    )
                    return true
                }
                // 手指仍在**组图标**上、或还在背板范围内 ⇒ 保持展开（悬停展开后手指本来就
                // 停在栏上，不在弹层里；若这里就收层，弹层会在打开后的下一帧自己消失
                // ——2026-11-01 真机"展开了立刻没"的成因）。
                val candidate = calcQuickAppCandidate(x, y, geometry)
                val onSourceGroup = candidate == popupGroupIndex
                // 滑到**别的快捷项**上（含别的组）：同样要收层交回，否则弹层挂着会挡住那次选择
                if (candidate != -1 && !onSourceGroup) {
                    closeGroupPopup()
                    return false
                }
                if (onSourceGroup || GroupPopupLayout.inside(p, x, y)) {
                    if (ui.selectedIndex != -1) popupState.value = ui.copy(selectedIndex = -1)
                    updateAltHover(null)
                    return true
                }
                // 真的滑走了 ⇒ 收层并**交回手势**：同一条拖动可以继续滑到别的组（再次悬停
                // 展开）或别的图标（2026-11-01 用户："收不起、选不了别的组"）。
                closeGroupPopup()
                return false
            }
            MotionEvent.ACTION_UP -> {
                val child = ui.children.getOrNull(hit)
                val onSourceGroup = calcQuickAppCandidate(x, y, geometry) == popupGroupIndex
                val insideBoard = GroupPopupLayout.inside(p, x, y)
                // 翻转必须在 closeGroupPopup 清计时之前定格（与主轨 UP 同口径）
                val flipped = child != null &&
                    flippedFor("popup:$hit:${child.packageName}")
                closeGroupPopup()
                if (child != null) {
                    HLog.i(TAG, "popup child launch: ${child.packageName}")
                    onQuickAppSelected?.invoke(child, flipped)
                    return true
                }
                // 松手在组图标/背板内 ⇒ 只收层；松手在别处 ⇒ 交回主路径（可能是点了别的组）
                return onSourceGroup || insideBoard
            }
            MotionEvent.ACTION_CANCEL -> closeGroupPopup()
        }
        return true
    }

    /**
     * 极坐标评分选中（实测轮六重做）：
     * - score = (Δangle/sectorWidth)² + (Δdist/ringGap)²，角度与半径双维度归一化，
     *   治"同角位内外圈项径向竞争翻转"的预选跳变
     * - 可选带门控：|dist − item.radius| ≤ max(ringGap×0.55, iconPx×0.7)——
     *   图标周围有限可选带，环间空隙与锚点近区不再误点亮远处图标；单圈退化为纯角度
     * - 分数迟滞：仅当最优项 score < 当前项 − 0.15 才切换；当前项出带立即切换。
     *   选择稳定后 [selectGuard] 的本项停留自然累积，修"难命中"
     */
    private fun resolveFanSelection(
        dx: Float, dy: Float, dist: Float,
        deadZonePx: Float, geometry: FanGeometry
    ): Int {
        if (dist < deadZonePx || geometry.items.isEmpty()) return -1

        val touchDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        // 扇区宽度按各自环计算（外圈 span/外圈数、内圈 span/内圈数）：此前用全 items 数平摊，
        // 内圈实际扇区更宽却被同一尺度归一化 → 分数系统性偏大，选中偏向外圈、内圈难命中
        val outerCnt = geometry.items.count { it.isOuter }
        val innerCnt = geometry.items.size - outerCnt
        val density = context.resources.displayMetrics.density
        val iconPx = geometry.iconSize * density

        val radii = geometry.items.map { it.radius }.distinct()
        val dualRing = radii.size >= 2
        val ringGap = if (dualRing) abs(radii[0] - radii[1]) else 0f
        val band = if (dualRing) maxOf(ringGap * 0.55f, iconPx * 0.7f) else iconPx * 1.6f

        var bestIdx = -1
        var bestScore = Float.MAX_VALUE
        var curScore = Float.MAX_VALUE
        geometry.items.forEach { item ->
            val dRad = abs(dist - item.radius)
            if (dRad > band) return@forEach
            val ringSector = if (item.isOuter) {
                if (outerCnt > 1) geometry.spanAngle / outerCnt else geometry.spanAngle
            } else {
                if (innerCnt > 1) geometry.spanAngle / innerCnt else geometry.spanAngle
            }
            val aNorm = angleDiffDeg(touchDeg, item.angle) / ringSector
            val rNorm = if (dualRing && ringGap > 0f) dRad / ringGap else 0f
            val score = aNorm * aNorm + rNorm * rNorm
            if (item.index == lastSelectedFanIndex) curScore = score
            if (score < bestScore) {
                bestScore = score
                bestIdx = item.index
            }
        }

        if (bestIdx == -1) return -1
        if (lastSelectedFanIndex !in geometry.items.indices || curScore == Float.MAX_VALUE) {
            return bestIdx
        }
        return if (bestScore < curScore - HYSTERESIS_MARGIN) bestIdx else lastSelectedFanIndex
    }

    private fun calcQuickAppCandidate(
        x: Float, y: Float,
        geometry: FanGeometry
    ): Int {
        if (geometry.quickApps.isEmpty()) return -1

        val touchPos = Offset(x, y)
        val density = context.resources.displayMetrics.density
        val quickIconPx = geometry.quickIconSize * density
        val hitRadius = quickIconPx * 0.8f

        var bestIdx = -1
        var bestDist = Float.MAX_VALUE
        geometry.quickApps.take(6).forEachIndexed { index, _ ->
            val center = computeQuickAppCenter(index, geometry)
            val dist = distance(touchPos, center)
            if (dist < hitRadius && dist < bestDist) {
                bestDist = dist
                bestIdx = index
            }
        }

        return bestIdx
    }

    private fun angleDiffDeg(a: Float, b: Float): Float {
        var d = abs(a - b)
        while (d > 180f) d -= 360f
        return abs(d)
    }

    /**
     * 兜底点按：本次手势从未高亮任何项、松手也没落在图标上时的最后一跳。
     *
     * 命中半径直接复用 [calcQuickAppCandidate]（0.8 图标距）——旧实现这里另写 0.7，
     * 两值之间"高亮了却点不动"（`ComposeFanHost` 历史 `:1050` vs `:1091`）。
     * 组条目在此同样只展开弹层，不启动。
     */
    private fun handleQuickBarTap(x: Float, y: Float, geometry: FanGeometry) {
        val idx = calcQuickAppCandidate(x, y, geometry)
        if (idx !in geometry.quickApps.indices) {
            // 滑回/点空白：静默（避免与真点击混淆）
            Log.d(TAG, "quickBarTap: no quick hit at (${x.toInt()},${y.toInt()})")
            return
        }
        val item = geometry.quickApps[idx]
        if (item.group != null) {
            openGroupPopup(item, idx, geometry)
            return
        }
        HLog.i(TAG, "quickSelected: ${item.packageName}")
        // 兜底点按从未高亮过（无悬停计时）⇒ 翻转不成立
        onQuickAppSelected?.invoke(item, false)
    }

    @Composable
    private fun FanMenuWithTheme(content: @Composable () -> Unit) {
        val mode = prefs.getString(PrefKeys.THEME_MODE, ThemeModes.MONET_SYSTEM) ?: ThemeModes.MONET_SYSTEM
        HyperSidebarTheme(colorMode = mode) {
            content()
        }
    }

    private fun buildFanConfig(): FanConfig {
        return FanConfig(
            iconSizeDp = readFloat(PrefKeys.ICON_SIZE, LayoutDefaults.ICON_SIZE),
            innerRadiusDp = readFloat(PrefKeys.INNER_RADIUS, LayoutDefaults.INNER_RADIUS),
            outerRadiusDp = readFloat(PrefKeys.OUTER_RADIUS_MAX, LayoutDefaults.OUTER_RADIUS_MAX),
            deadZoneDp = readFloat(PrefKeys.DEAD_ZONE, LayoutDefaults.DEAD_ZONE),
            useDualRing = true,
            minRadiusDp = 60f,
            maxAppsOuter = readInt(PrefKeys.MAX_APPS_OUTER, LayoutDefaults.MAX_APPS_OUTER),
            maxAppsInner = readInt(PrefKeys.MAX_APPS_INNER, LayoutDefaults.MAX_APPS_INNER),
            landscapeIconSizeDp = readFloat(PrefKeys.LANDSCAPE_ICON_SIZE, LayoutDefaults.LANDSCAPE_ICON_SIZE),
            landscapeMaxAppsOuter = readInt(PrefKeys.LANDSCAPE_MAX_APPS_OUTER, LayoutDefaults.LANDSCAPE_MAX_APPS_OUTER),
            landscapeMaxAppsInner = readInt(PrefKeys.LANDSCAPE_MAX_APPS_INNER, LayoutDefaults.LANDSCAPE_MAX_APPS_INNER),
            landscapeInnerRadiusDp = readFloat(PrefKeys.LANDSCAPE_INNER_RADIUS, LayoutDefaults.LANDSCAPE_INNER_RADIUS),
            landscapeOuterRadiusDp = readFloat(PrefKeys.LANDSCAPE_OUTER_RADIUS, LayoutDefaults.LANDSCAPE_OUTER_RADIUS),
            cornerIconSizeDp = readFloat(PrefKeys.CORNER_ICON_SIZE, LayoutDefaults.CORNER_ICON_SIZE),
            cornerInnerRadiusDp = readFloat(PrefKeys.CORNER_INNER_RADIUS, LayoutDefaults.CORNER_INNER_RADIUS),
            cornerOuterRadiusDp = readFloat(PrefKeys.CORNER_OUTER_RADIUS, LayoutDefaults.CORNER_OUTER_RADIUS),
            cornerMaxAppsOuter = readInt(PrefKeys.CORNER_MAX_APPS_OUTER, LayoutDefaults.CORNER_MAX_APPS_OUTER),
            cornerMaxAppsInner = readInt(PrefKeys.CORNER_MAX_APPS_INNER, LayoutDefaults.CORNER_MAX_APPS_INNER)
        )
    }

    private fun readFloat(key: String, default: Float): Float {
        return try { prefs.getFloat(key, default) } catch (_: Exception) { default }
    }

    private fun readInt(key: String, default: Int): Int {
        return try { prefs.getInt(key, default) } catch (_: Exception) { default }
    }

    private fun readBoolean(key: String, default: Boolean): Boolean {
        return try { prefs.getBoolean(key, default) } catch (_: Exception) { default }
    }

    private fun readString(key: String, default: String): String {
        return try { prefs.getString(key, default) ?: default } catch (_: Exception) { default }
    }

    @Composable
    private fun extractFanThemeColors(): FanThemeColors {
        val scheme = MiuixTheme.colorScheme
        val mode = prefs.getString(PrefKeys.THEME_MODE, ThemeModes.MONET_SYSTEM) ?: ThemeModes.MONET_SYSTEM
        val isDark = mode == ThemeModes.DARK || mode == ThemeModes.MONET_DARK ||
            (mode == ThemeModes.SYSTEM || mode == ThemeModes.MONET_SYSTEM) &&
            context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

        return FanThemeColors(
            primary = scheme.primary,
            onPrimary = scheme.onPrimary,
            primaryContainer = scheme.primaryContainer,
            onPrimaryContainer = scheme.onPrimaryContainer,
            surface = scheme.surface,
            surfaceContainer = scheme.surfaceContainer,
            surfaceContainerHigh = scheme.surfaceContainerHigh,
            onSurface = scheme.onSurface,
            onSurfaceVariant = scheme.onSurfaceVariantSummary,
            outline = scheme.outline,
            background = scheme.background,
            isDark = isDark
        )
    }

    private class FanLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val lifecycleRegistry = LifecycleRegistry(this)
        private val savedStateRegistryController = SavedStateRegistryController.create(this)

        override val lifecycle: Lifecycle get() = lifecycleRegistry
        override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

        init {
            savedStateRegistryController.performAttach()
            savedStateRegistryController.performRestore(null)
        }

        fun handleLifecycleEvent(event: Lifecycle.Event) {
            lifecycleRegistry.handleLifecycleEvent(event)
        }
    }
}
