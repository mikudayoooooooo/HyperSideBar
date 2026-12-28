package com.lsp.hypersidebar.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.util.Log
import com.lsp.hypersidebar.prefs.PrefKeys
import com.lsp.hypersidebar.util.HLog

private const val TAG = "ShortcutLauncher"

/**
 * 启动结果：结构化成功/失败，记录具体失败原因。
 */
sealed class LaunchResult {
    data class Success(val componentName: ComponentName?) : LaunchResult()
    data class Failure(val reason: FailureReason, val detail: String) : LaunchResult()
}

enum class FailureReason {
    INVALID_CONFIG,       // 配置字段缺失或无效
    APP_NOT_INSTALLED,    // 目标应用未安装
    ACTIVITY_NOT_FOUND,   // 目标 Activity 无法解析
    NOT_EXPORTED,         // 目标 Activity 未导出
    INTENT_PARSE_ERROR,   // Intent URI 解析失败
    SECURITY_EXCEPTION,   // 权限拒绝
    LAUNCH_EXCEPTION,     // 启动时其他异常
    ROOT_UNAVAILABLE,     // su 不可用
    ROOT_EXEC_FAILED,     // su 执行失败
    SHORTCUT_ROOT_LOOKUP_FAILED // SHORTCUT_ID root 反查（get-shortcuts）或解析失败
}

/**
 * 启动策略抽象。
 * 设置页注入 DefaultLaunchStrategy（普通 startActivity），
 * 运行时注入 SystemLaunchStrategy（startActivityAsUser via reflection）。
 * ROOT 策略作为 fallback 自动探测。
 */
interface LaunchStrategy {
    fun startActivity(context: Context, intent: Intent): Boolean
    val name: String
}

/**
 * 普通启动策略：用于设置页测试（普通 app 进程）。
 */
class DefaultLaunchStrategy : LaunchStrategy {
    override val name = "DEFAULT"

    override fun startActivity(context: Context, intent: Intent): Boolean {
        context.startActivity(intent)
        return true
    }
}

/**
 * 系统进程启动策略：用于运行时（UID 1000, com.miui.securitycenter:ui）。
 * 通过反射调用 startActivityAsUser。
 */
class SystemLaunchStrategy : LaunchStrategy {
    override val name = "SYSTEM"

    private companion object {
        /** 反射查表缓存（2026-10-30）：每次扇形启动都走这条方法，原来每调用一次
         *  `getMethod` + `isAccessible` + 名字拼接，热路径无谓开销。
         *  以 context 运行时类名 + 用户句柄为键（ContextImpl 唯一，但别假设）。 */
        @Volatile private var cachedClass: String? = null
        @Volatile private var cachedMethod: java.lang.reflect.Method? = null
    }

    override fun startActivity(context: Context, intent: Intent): Boolean {
        // 前置可解析校验（2026-10-31）：`startActivityAsUser` 对不存在/未导出的目标可能
        // 静默返回而不抛 ⇒ 旧实现恒 true，调用方据此报"启动成功"（用户症状"失败但没提示"）。
        val resolvable = runCatching {
            intent.resolveActivity(context.packageManager) != null
        }.getOrDefault(true)
        if (!resolvable) {
            HLog.w(TAG, "SYSTEM strategy: target unresolved, refusing (${intent.component})")
            return false
        }
        return try {
            val userHandle = android.os.Process.myUserHandle()
            // 必须用运行时类（ContextImpl）查找：startActivityAsUser 不声明在抽象 Context 上，
            // 用 Context::class.java 会永远 NoSuchMethodException 然后静默降级
            val cls = context.javaClass
            val method = cachedMethod?.takeIf { cachedClass == cls.name } ?: cls.getMethod(
                FreeformLauncher.START_ACTIVITY_AS_USER, Intent::class.java, UserHandle::class.java
            ).also {
                it.isAccessible = true
                cachedClass = cls.name
                cachedMethod = it
            }
            method.invoke(context, intent, userHandle)
            Log.d(TAG, "startActivityAsUser invoked via ${cls.name}")
            true
        } catch (e: NoSuchMethodException) {
            Log.d(TAG, "startActivityAsUser not found, fallback to startActivity")
            context.startActivity(intent)
            true
        }
    }
}

/**
 * 统一快捷方式启动器。
 * 设置页测试和运行时 fan menu 触发共用同一条路径。
 *
 * 流程：
 * 1. 根据 ShortcutAction 构造 Intent
 * 2. 强制 FLAG_ACTIVITY_NEW_TASK
 * 3. 解析目标 Activity
 * 4. 验证：应用存在、Activity 可解析、exported
 * 5. 使用注入的 LaunchStrategy 启动
 * 6. 失败时自动尝试 ROOT fallback（如果可用）
 */
object ShortcutLauncher {

    private val rootAvailable = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
    private var lastRootCheckTime = 0L
    private val ROOT_CACHE_TIMEOUT_MS = 30_000L

    /** SHORTCUT_ID 有序广播等 launcher startShortcut 回执的预算（bind 冷启动同量级） */
    private const val SHORTCUT_ID_REPLY_TIMEOUT_MS = 3_000L
    private val PKG_ACTIVITY_REGEX = Regex("^([a-zA-Z_][a-zA-Z0-9_]*(?:[.][a-zA-Z_][a-zA-Z0-9_]*)*|[.][a-zA-Z_][a-zA-Z0-9_.]*)$")

    /**
     * 检测 su 是否可用（带超时缓存）。Thread-safe.
     */
    @Synchronized
    fun isRootAvailable(): Boolean {
        val cached = rootAvailable.get()
        val now = System.currentTimeMillis()
        if (cached != null && now - lastRootCheckTime < ROOT_CACHE_TIMEOUT_MS) {
            return cached
        }

        // B4：经 runSuCapture（waitFor 带超时）——原实现裸 waitFor，su daemon 卡顿/
        // 授权弹窗未响应时本方法无限阻塞，且 @Synchronized 会连坐全部调用方
        val available = try {
            runSuCapture(listOf("su", "--version")).exitCode == 0
        } catch (e: Exception) {
            false
        }

        rootAvailable.set(available)
        lastRootCheckTime = now
        Log.d(TAG, "root available: $available")
        return available
    }

    /** su 子进程结果（B4）：exitCode + 双流文本；超时 exitCode=-1。 */
    private class SuResult(val exitCode: Int, val stdout: String, val stderr: String)

    /**
     * su 子进程统一执行（2026-10-26 审查 B4 首版 → 2026-11-02 审查 P1 重做）：
     * - **双流并行 drain + 全程 deadline**（[ProcCapture]）——旧版"先 readText 双流再 waitFor"
     *   在子进程不退出/不关流时超时永不生效，顺序读两条流还会 64KB 管道互等；
     * - 超时按 exitCode = -1 返回（调用方只判 `== 0` / 读 stdout，语义不变）；
     * - 强杀防僵尸进程。
     */
    private fun runSuCapture(cmd: List<String>, timeoutMs: Long = ProcCapture.DEFAULT_TIMEOUT_MS): SuResult {
        val process = runCatching { ProcessBuilder(cmd).start() }.getOrElse {
            return SuResult(-1, "", "start failed: ${it.message}")
        }
        val result = ProcCapture.capture(process, timeoutMs)
        if (result.exitCode == -1) {
            HLog.w(TAG, "su timeout after ${timeoutMs}ms: ${cmd.lastOrNull()?.take(120) ?: "cmd"}")
        }
        return SuResult(result.exitCode, result.stdout, result.stderr)
    }

    /**
     * 启动快捷方式。统一入口。
     *
     * @param context 当前上下文
     * @param action 快捷方式配置
     * @param strategy 启动策略（设置页用 Default，运行时用 System）
     * @param allowRootFallback 是否允许 ROOT 降级（默认 true）
     * @param freeformEnabled 快捷方式小窗总开关（仅 :ui 活动类路径传 true；默认关=原全屏行为）
     * @return LaunchResult
     */
    fun launch(
        context: Context,
        action: ShortcutAction,
        strategy: LaunchStrategy,
        allowRootFallback: Boolean = true,
        launcherBridgeAbsent: Boolean = false,
        freeformEnabled: Boolean = false
    ): LaunchResult {
        HLog.i(
            TAG,
            "launch: id=${action.id} kind=${action.kind} strategy=${strategy.name} freeform=$freeformEnabled"
        )

        // TOOLBOX 类型不走这里，由 TurboLayout 直接处理广播
        if (action.kind == ShortcutKind.TOOLBOX) {
            return LaunchResult.Failure(FailureReason.INVALID_CONFIG, "TOOLBOX should be handled by broadcast")
        }

        // QS_TILE 独立路径：SystemUI hook 直点（无须 root、无须固定在控制中心），
        // hook 缺席时回退 root 兜底（见 launchQsTile）
        if (action.kind == ShortcutKind.QS_TILE) {
            return launchQsTile(context, action, allowRootFallback)
        }

        // SERVICE 有独立的启动路径（startService），不走 Activity 管线
        if (action.kind == ShortcutKind.SERVICE) {
            return launchService(context, action, allowRootFallback)
        }

        // SHORTCUT_ID（动态/固定快捷方式，2026-09-08）：目标 intent 对非桌面不可见，
        // 无法组件/intent 直启——launcher 进程桥 startShortcut 代发。
        // 小窗形态时本进程若是 :ui（uid1000）先取 bundle 一并透传（模块进程取不到，
        // 透传 null → 桥按全屏起；root 反查仍按 useFreeform 落 windowingMode 5）。
        if (action.kind == ShortcutKind.SHORTCUT_ID) {
            val options = if (freeformEnabled) {
                action.packageName?.let { FreeformLauncher.getFreeformOptionsBundle(context, it) }
            } else null
            return launchShortcutId(
                context, action, RelayToken.current(), allowRootFallback, launcherBridgeAbsent,
                useFreeform = freeformEnabled,
                freeformOptions = options
            )
        }

        // COMPONENT 自动探测类型后分发
        if (action.kind == ShortcutKind.COMPONENT) {
            return launchComponent(context, action, strategy, allowRootFallback, freeformEnabled)
        }

        // 1. 构造 Intent
        val intent = when (val buildResult = buildIntent(action)) {
            is BuildIntentResult.Success -> buildResult.intent
            is BuildIntentResult.Failure -> return LaunchResult.Failure(buildResult.reason, buildResult.detail)
        }

        // 2. 强制 NEW_TASK
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        // 3-4. 解析并验证
        val validation = validateIntent(context, intent, action)
        if (validation is LaunchResult.Failure) {
            // 兜底：queryIntentActivities 会过滤其他包的非 exported Activity（API 30+），
            // intent 里带 package=（URI 形式）或表单包名存在时，直试启动——
            // ActivityNotFoundException 再落 root（shell 权限可启动非导出组件）
            val targetPkg = action.packageName ?: intent.`package`
            if (validation.reason == FailureReason.ACTIVITY_NOT_FOUND &&
                !targetPkg.isNullOrEmpty()
            ) {
                HLog.w(TAG, "launch: validateIntent refused (${validation.detail}), but package exists, trying direct launch")
                return tryLaunchDirect(context, intent, strategy, action, allowRootFallback, freeformEnabled)
            }
            // 验证失败，尝试 ROOT fallback（ROOT 可绕过 exported 检查）
            if (allowRootFallback && isRootAvailable() &&
                validation.reason == FailureReason.NOT_EXPORTED) {
                HLog.i(TAG, "launch: exported check failed, trying ROOT fallback")
                return launchViaRoot(action, intent)
            }
            HLog.w(TAG, "launch: validation failed: ${validation.reason}: ${validation.detail}")
            return validation
        }

        // 5a. 快捷方式小窗总开关：活动类快捷方式先尝试带 options 启动；失败落回 5b 原全屏策略
        if (freeformEnabled) {
            val freeform = tryFreeformLaunch(context, intent, (validation as? LaunchResult.Success)?.componentName)
            if (freeform != null) return freeform
        }

        // 5. 使用策略启动 —— 返回值如实反映（2026-10-31）：旧实现忽略 boolean，
        //    即使策略明确拒绝也打印 "SUCCESS" 并返回 Success ⇒ 用户看到"失败但没提示"。
        return try {
            if (!strategy.startActivity(context, intent)) {
                HLog.w(TAG, "launch: strategy refused (${strategy.name}), component=${intent.component}")
                return if (allowRootFallback && isRootAvailable()) {
                    HLog.i(TAG, "launch: strategy refused, trying ROOT fallback")
                    launchViaRoot(action, intent)
                } else {
                    LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, "strategy refused")
                }
            }
            val cn = intent.component ?: intent.resolveActivity(context.packageManager)
            HLog.i(TAG, "launch: SUCCESS via ${strategy.name}, component=$cn")
            LaunchResult.Success(cn)
        } catch (e: SecurityException) {
            HLog.w(TAG, "launch: SecurityException via ${strategy.name}, trying ROOT", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action, intent)
            } else {
                LaunchResult.Failure(FailureReason.SECURITY_EXCEPTION, e.message ?: "Permission denied")
            }
        } catch (e: android.content.ActivityNotFoundException) {
            // 组件缺失但包存在时，非导出目标仍可由 root（shell 身份）启动——与
            // tryLaunchDirect 对齐，别直接判死
            HLog.e(TAG, "launch: ActivityNotFoundException via ${strategy.name}", e)
            val targetPkg = action.packageName ?: intent.`package`
            if (allowRootFallback && isRootAvailable() && !targetPkg.isNullOrEmpty()) {
                HLog.i(TAG, "launch: ANF with existing package, trying ROOT fallback")
                launchViaRoot(action, intent)
            } else {
                LaunchResult.Failure(FailureReason.ACTIVITY_NOT_FOUND, e.message ?: "Activity not found")
            }
        } catch (e: Exception) {
            HLog.e(TAG, "launch: exception via ${strategy.name}", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action, intent)
            } else {
                LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, e.message ?: "Unknown error")
            }
        }
    }

    /**
     * 仅验证，不实际启动。用于设置页"测试启动"前的预检。
     */
    fun validate(context: Context, action: ShortcutAction): LaunchResult {
        if (action.kind == ShortcutKind.TOOLBOX) {
            return LaunchResult.Failure(FailureReason.INVALID_CONFIG, "TOOLBOX is built-in")
        }

        // SERVICE 用 Service 专用解析，不走 Activity 管线
        if (action.kind == ShortcutKind.SERVICE) {
            return validateService(context, action)
        }

        // QS_TILE 轻量验证：包已安装即可——磁贴是否在 QS 无法静态判断，
        // click-tile 对不在 QS 的磁贴静默失败（spike 定案），留给运行时观察
        if (action.kind == ShortcutKind.QS_TILE) {
            return validateQsTile(context, action)
        }

        // COMPONENT 自动探测后分发验证
        if (action.kind == ShortcutKind.COMPONENT) {
            val pkg = action.packageName ?: ""
            val cls = action.activityName ?: ""
            if (pkg.isEmpty() || cls.isEmpty()) {
                return LaunchResult.Failure(FailureReason.INVALID_CONFIG, "packageName or className is empty")
            }
            return when (detectComponentType(context, pkg, cls)) {
                ComponentType.SERVICE -> validateService(context, action.copy(kind = ShortcutKind.SERVICE, serviceName = cls))
                else -> {
                    val intent = Intent(Intent.ACTION_MAIN).apply {
                        component = ComponentName(pkg, normalizeActivityName(pkg, cls))
                    }
                    validateIntent(context, intent, action.copy(kind = ShortcutKind.ACTIVITY))
                }
            }
        }

        val intent = when (val buildResult = buildIntent(action)) {
            is BuildIntentResult.Success -> buildResult.intent
            is BuildIntentResult.Failure -> return LaunchResult.Failure(buildResult.reason, buildResult.detail)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        return validateIntent(context, intent, action)
    }

    // ─── Internal ────────────────────────────────────────────────────────

    private sealed class BuildIntentResult {
        data class Success(val intent: Intent) : BuildIntentResult()
        data class Failure(val reason: FailureReason, val detail: String) : BuildIntentResult()
    }

    /** 组件类型探测结果 */
    private enum class ComponentType { ACTIVITY, SERVICE, UNKNOWN }

    /**
     * COMPONENT 统一启动路径。
     * 自动探测目标类是 Activity 还是 Service，然后分发到对应路径。
     * COMPONENT 的 className 存储在 action.activityName 字段中（复用）。
     */
    private fun launchComponent(
        context: Context,
        action: ShortcutAction,
        strategy: LaunchStrategy,
        allowRootFallback: Boolean,
        freeformEnabled: Boolean
    ): LaunchResult {
        val pkg = action.packageName
        val cls = action.activityName
        if (pkg.isNullOrEmpty() || cls.isNullOrEmpty()) {
            return LaunchResult.Failure(FailureReason.INVALID_CONFIG, "packageName or className is empty")
        }

        val type = detectComponentType(context, pkg, cls)
        HLog.i(TAG, "launchComponent: $pkg/$cls detected as $type")

        return when (type) {
            ComponentType.SERVICE -> launchService(context, action.copy(
                kind = ShortcutKind.SERVICE,
                serviceName = cls
            ), allowRootFallback)
            ComponentType.ACTIVITY, ComponentType.UNKNOWN -> {
                // UNKNOWN 时先尝试 Activity（更常见），失败后 fallback 到 Service
                val activityResult = launchAsActivity(
                    context, action, strategy, allowRootFallback, freeformEnabled
                )
                if (activityResult is LaunchResult.Failure && type == ComponentType.UNKNOWN) {
                    HLog.i(TAG, "launchComponent: activity path failed, trying service")
                    launchService(context, action.copy(
                        kind = ShortcutKind.SERVICE,
                        serviceName = cls
                    ), allowRootFallback)
                } else {
                    activityResult
                }
            }
        }
    }

    /** 走 Activity 管线启动（供 COMPONENT 复用） */
    private fun launchAsActivity(
        context: Context,
        action: ShortcutAction,
        strategy: LaunchStrategy,
        allowRootFallback: Boolean,
        freeformEnabled: Boolean
    ): LaunchResult {
        val activityAction = action.copy(kind = ShortcutKind.ACTIVITY)
        val intent = when (val r = buildActivityIntent(activityAction)) {
            is BuildIntentResult.Success -> r.intent
            is BuildIntentResult.Failure -> return LaunchResult.Failure(r.reason, r.detail)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val validation = validateIntent(context, intent, activityAction)
        if (validation is LaunchResult.Failure) {
            if (validation.reason == FailureReason.ACTIVITY_NOT_FOUND && !action.packageName.isNullOrEmpty()) {
                return tryLaunchDirect(
                    context, intent, strategy, activityAction, allowRootFallback, freeformEnabled
                )
            }
            if (allowRootFallback && isRootAvailable() && validation.reason == FailureReason.NOT_EXPORTED) {
                return launchViaRoot(activityAction)
            }
            return validation
        }

        if (freeformEnabled) {
            val freeform = tryFreeformLaunch(context, intent, (validation as? LaunchResult.Success)?.componentName)
            if (freeform != null) return freeform
        }

        return try {
            strategy.startActivity(context, intent)
            LaunchResult.Success(intent.component)
        } catch (e: SecurityException) {
            HLog.w(TAG, "launchAsActivity: SecurityException via ${strategy.name}, trying ROOT", e)
            if (allowRootFallback && isRootAvailable()) launchViaRoot(activityAction)
            else LaunchResult.Failure(FailureReason.SECURITY_EXCEPTION, e.message ?: "Permission denied")
        } catch (e: Exception) {
            HLog.w(TAG, "launchAsActivity: exception via ${strategy.name}, trying ROOT", e)
            if (allowRootFallback && isRootAvailable()) launchViaRoot(activityAction)
            else LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, e.message ?: "Unknown error")
        }
    }

    /**
     * 快捷方式小窗（总开关派生的有效模式为小窗时）活动类启动尝试。
     * 只负责"能小窗就小窗"：目标 Activity 不可缩放 / ROM 不给 options（黑名单、非白名单包）/
     * startActivityAsUser 抛错，一律返回 null，由调用方落回既有全屏路径；不 toast（总开关下
     * 不支持小窗的条目很常见，逐条提示会刷屏），只在日志留判词。
     *
     * @param resolved validateIntent 解析出的目标组件（INTENT_URI 的 intent.component 多为空）
     */
    private fun tryFreeformLaunch(
        context: Context,
        intent: Intent,
        resolved: ComponentName?
    ): LaunchResult? {
        val component = resolved
            ?: intent.component
            ?: intent.resolveActivity(context.packageManager)
            ?: context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.let {
                ComponentName(it.packageName, it.name)
            }
            ?: return null
        if (!FreeformLauncher.isActivityResizeable(context, component)) {
            HLog.i(TAG, "freeform skip (target not resizeable): $component")
            return null
        }
        if (!FreeformLauncher.startActivityFreeform(context, intent, component.packageName)) {
            HLog.i(TAG, "freeform miss: $component -> fullscreen fallback")
            return null
        }
        HLog.i(TAG, "freeform launch ok: $component")
        return LaunchResult.Success(component)
    }

    /**
     * 探测组件类型：在目标包的已声明组件中查找 className。
     * 优先匹配 Activity（更常见），其次 Service。
     */
    private fun detectComponentType(context: Context, pkg: String, cls: String): ComponentType {
        val pm = context.packageManager
        val normalizedCls = normalizeActivityName(pkg, cls)
        // 展开相对名为绝对名用于匹配
        val fullCls = if (normalizedCls.startsWith(".")) "$pkg$normalizedCls" else normalizedCls

        return try {
            @Suppress("DEPRECATION")
            val pkgInfo = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES)
            val isActivity = pkgInfo.activities?.any { it.name == fullCls || ".$pkg${it.name}" == fullCls } == true
            if (isActivity) return ComponentType.ACTIVITY
            val isService = pkgInfo.services?.any { it.name == fullCls || ".$pkg${it.name}" == fullCls } == true
            if (isService) return ComponentType.SERVICE
            ComponentType.UNKNOWN
        } catch (e: Exception) {
            HLog.w(TAG, "detectComponentType: failed for $pkg/$cls: ${e.message}")
            ComponentType.UNKNOWN
        }
    }

    /**
     * SERVICE 专用启动路径。
     * 不走 Activity 管线（resolveActivity / startActivity），改用 startService。
     *
     * 流程：
     * 1. 构造 Service Intent
     * 2. 验证：包已安装、Service 可解析、exported（UID 1000 跳过）
     * 3. context.startService()
     * 4. 失败时 ROOT fallback（am startservice）
     */
    private fun launchService(
        context: Context,
        action: ShortcutAction,
        allowRootFallback: Boolean
    ): LaunchResult {
        val intent = when (val r = buildServiceIntent(action)) {
            is BuildIntentResult.Success -> r.intent
            is BuildIntentResult.Failure -> return LaunchResult.Failure(r.reason, r.detail)
        }

        // 验证
        val validation = validateService(context, action)
        if (validation is LaunchResult.Failure) {
            // 包可见性限制或非 exported 服务可能无法被 resolveService/getServiceInfo 解析，
            // 但 startService 仍可能成功（系统服务、UID 1000 等场景），先盲启动再回退到 ROOT
            if (validation.reason == FailureReason.ACTIVITY_NOT_FOUND &&
                !action.packageName.isNullOrEmpty()
            ) {
                HLog.w(TAG, "ShortcutLauncher: validateService refused (${validation.detail}), trying direct launch")
                return tryLaunchServiceDirect(context, intent, action, allowRootFallback)
            }
            // 非 exported 或不可见（包可见性限制）→ ROOT 可绕过
            if (allowRootFallback && isRootAvailable() &&
                (validation.reason == FailureReason.NOT_EXPORTED ||
                 validation.reason == FailureReason.ACTIVITY_NOT_FOUND)
            ) {
                HLog.i(TAG, "launchService: validation failed (${validation.reason}), trying ROOT")
                return launchViaRoot(action)
            }
            return validation
        }

        // 启动
        return try {
            context.startService(intent)
            HLog.i(TAG, "launchService: SUCCESS via startService, component=${intent.component}")
            LaunchResult.Success(intent.component)
        } catch (e: SecurityException) {
            HLog.w(TAG, "launchService: SecurityException, trying ROOT", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action)
            } else {
                LaunchResult.Failure(FailureReason.SECURITY_EXCEPTION, e.message ?: "Permission denied")
            }
        } catch (e: IllegalStateException) {
            // Android 8+ 后台启动限制（从设置页触发时可能出现）
            HLog.w(TAG, "launchService: IllegalStateException (background restriction), trying ROOT", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action)
            } else {
                LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, e.message ?: "Background service restriction")
            }
        } catch (e: Exception) {
            HLog.e(TAG, "launchService: exception", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action)
            } else {
                LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, e.message ?: "Unknown error")
            }
        }
    }

    /**
     * SERVICE 专用验证：使用 resolveService / getServiceInfo / GET_SERVICES。
     */
    private fun validateService(context: Context, action: ShortcutAction): LaunchResult {
        val pm = context.packageManager
        val pkg = action.packageName
        val svc = normalizeServiceName(pkg ?: "", action.serviceName ?: "")

        if (pkg.isNullOrEmpty()) {
            return LaunchResult.Failure(FailureReason.INVALID_CONFIG, "packageName is empty")
        }
        if (svc.isEmpty()) {
            return LaunchResult.Failure(FailureReason.INVALID_CONFIG, "serviceName is empty")
        }

        // 检查包已安装
        try {
            pm.getPackageInfo(pkg, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return LaunchResult.Failure(FailureReason.APP_NOT_INSTALLED, "Package not found: $pkg")
        }

        val component = ComponentName(pkg, svc)

        // 解析 Service
        val intent = Intent().apply { this.component = component }
        val resolveInfo = pm.resolveService(intent, 0)

        if (resolveInfo != null) {
            val serviceInfo = resolveInfo.serviceInfo
                ?: return LaunchResult.Failure(FailureReason.ACTIVITY_NOT_FOUND, "Resolved but no serviceInfo")

            // exported 检查（UID 1000 跳过）
            if (!serviceInfo.exported && android.os.Process.myUid() != android.os.Process.SYSTEM_UID) {
                return LaunchResult.Failure(
                    FailureReason.NOT_EXPORTED,
                    "Service not exported: ${serviceInfo.packageName}/${serviceInfo.name}"
                )
            }
            return LaunchResult.Success(ComponentName(serviceInfo.packageName, serviceInfo.name))
        }

        // resolveService 返回 null：可能是非 exported（普通进程不可见）
        // 尝试 getServiceInfo 探测
        try {
            @Suppress("DEPRECATION")
            val si = pm.getServiceInfo(component, 0)
            if (!si.exported && android.os.Process.myUid() != android.os.Process.SYSTEM_UID) {
                return LaunchResult.Failure(
                    FailureReason.NOT_EXPORTED,
                    "Service not exported: ${si.packageName}/${si.name}"
                )
            }
            return LaunchResult.Success(component)
        } catch (_: PackageManager.NameNotFoundException) {
            // 再试 GET_SERVICES 遍历
            val found = findServiceInfo(pm, component)
            if (found != null) {
                if (!found.exported && android.os.Process.myUid() != android.os.Process.SYSTEM_UID) {
                    return LaunchResult.Failure(
                        FailureReason.NOT_EXPORTED,
                        "Service not exported: ${found.packageName}/${found.name}"
                    )
                }
                return LaunchResult.Success(component)
            }
        } catch (_: SecurityException) {
            val found = findServiceInfo(pm, component)
            if (found != null) return LaunchResult.Success(component)
        }

        return LaunchResult.Failure(
            FailureReason.ACTIVITY_NOT_FOUND,
            "Service not found: ${component.flattenToShortString()}"
        )
    }

    /**
     * 在目标包的所有已声明 Service 中查找 component 对应的 ServiceInfo。
     */
    private fun findServiceInfo(pm: PackageManager, component: ComponentName): android.content.pm.ServiceInfo? {
        val pkgName = component.packageName ?: return null
        // component.className 可能是相对名（如 ".service.X"），展开为绝对名再匹配
        val fullClassName = if (component.className.startsWith("."))
            "$pkgName${component.className}" else component.className
        return try {
            @Suppress("DEPRECATION")
            val pkgInfo = pm.getPackageInfo(pkgName, PackageManager.GET_SERVICES)
            pkgInfo?.services?.find { it.name == fullClassName }
        } catch (e: Exception) {
            HLog.w(TAG, "findServiceInfo: cannot query $pkgName services: ${e.message}")
            null
        }
    }

    /**
     * QS_TILE 启动路径：首选 SystemUI hook 直点（数据层 QSTile.click，无面板门禁、
     * 零可见动作）；hook 不在 → root 三连兜底（expand-settings 唤醒 → click-tile →
     * collapse，QS 闪现）。TileService 类存储在 serviceName 字段（与 SERVICE 同构）。
     * 真机定案（2026-09-05）：`cmd statusbar click-tile` 仅在 QS 交互/展开态时真正
     * 生效（与调用 uid 无关，fire-and-forget——QS 收起时静默丢弃且 exit=0）。
     */
    /**
     * SHORTCUT_ID 启动（2026-09-08）：动态/固定快捷方式的 intent 仅桌面进程可见，
     * 本进程（模块/:ui）无从直启——有序广播请 launcher 进程 hook（默认桌面，桌面角色
     * 现成）startShortcut 代发，回执 resultCode 1=已启动。须在后台线程调用（阻塞等
     * 回执 ≤3s）。
     * OS4 兜底（2026-10-05）：launcher（com.miui.home）纯 native 无 Java 层，代发接收器
     * 结构性缺席 ⇒ 桥失败后 root 反查 `cmd shortcut get-shortcuts` + am start 兜底
     * （marble 真机已验证两步链路）。OS3 桥永远成功，兜底分支不触发，零回归。
     */
    fun launchShortcutId(
        context: Context,
        action: ShortcutAction,
        token: String?,
        allowRootFallback: Boolean = true,
        launcherBridgeAbsent: Boolean = false,
        useFreeform: Boolean = false,
        freeformOptions: android.os.Bundle? = null
    ): LaunchResult {
        val pkg = action.packageName
        val sid = action.shortcutId
        if (pkg.isNullOrEmpty() || sid.isNullOrEmpty()) {
            return LaunchResult.Failure(
                FailureReason.INVALID_CONFIG,
                "SHORTCUT_ID requires packageName + shortcutId"
            )
        }
        // OS4 纯 native 桌面没有 Java 桥（MiuiHome 无 dex）⇒ 3s 有序广播必空等。
        // 能力位由调用方判定（DirectLaunchStrategy.launcherBridgeAbsent）；OS2/3 恒 false。
        if (launcherBridgeAbsent) {
            HLog.i(
                TAG,
                "launchShortcutId: launcher bridge absent (OS4 native) → skip " +
                    "${SHORTCUT_ID_REPLY_TIMEOUT_MS}ms wait"
            )
            return if (allowRootFallback && isRootAvailable()) {
                launchShortcutIdViaRoot(pkg, sid, useFreeform)
            } else {
                LaunchResult.Failure(
                    FailureReason.LAUNCH_EXCEPTION,
                    "launcher bridge absent (OS4 native launcher)"
                )
            }
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        val intent = Intent(PrefKeys.SHORTCUT_ID_LAUNCH_REQUEST)
            .setPackage(PrefKeys.SHORTCUT_ID_LAUNCH_TARGET)
            .putExtra(PrefKeys.SHORTCUT_ID_LAUNCH_EXTRA_PKG, pkg)
            .putExtra(PrefKeys.SHORTCUT_ID_LAUNCH_EXTRA_ID, sid)
            .putExtra(PrefKeys.SHORTCUT_ID_LAUNCH_EXTRA_FREEFORM, useFreeform)
        freeformOptions?.let {
            intent.putExtra(PrefKeys.SHORTCUT_ID_LAUNCH_EXTRA_OPTIONS, it)
        }
        // 令牌由调用方按进程给定：模块进程=RelayToken.current()，:ui=remotePrefs 只读值
        //（current() 是模块进程内存缓存，:ui 里恒 null——0908 首测 fan 点击即因此被拒）
        RelayToken.attach(intent, token)
        runCatching {
            context.sendOrderedBroadcast(
                intent,
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        ok = resultCode == 1
                        latch.countDown()
                    }
                },
                Handler(Looper.getMainLooper()),
                0, null, null
            )
        }.onFailure {
            HLog.w(TAG, "launchShortcutId send failed: ${it.message}")
            return LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, it.message ?: "send failed")
        }
        latch.await(SHORTCUT_ID_REPLY_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        HLog.i(TAG, "launchShortcutId: pkg=$pkg sid=$sid ok=$ok")
        return if (ok) {
            LaunchResult.Success(null)
        } else {
            // OS4：launcher 桥结构性缺席（com.miui.home 无 Java 层）——root 反查兜底。
            // OS3 上桥永远成功，此处永不触发，零回归。
            if (allowRootFallback && isRootAvailable()) {
                launchShortcutIdViaRoot(pkg, sid, useFreeform)
            } else {
                LaunchResult.Failure(
                    FailureReason.LAUNCH_EXCEPTION,
                    "launcher startShortcut failed/rejected (hook absent? default desktop?)"
                )
            }
        }
    }

    /**
     * SHORTCUT_ID root 兜底（2026-10-05，方案见 docs/adaptation/shortcut-id-root-fallback-plan.md）：
     * ①`cmd shortcut get-shortcuts <pkg>` 反查目标快捷方式的 intent；②解析出 action/
     * component/extras 后拼 `am start` 启动。extras 一律按 String（--es）——PersistableBundle
     * 可读形式无法反解类型，实测微信 case 够用，长尾失真留日志比不启动强。
     * `am start-shortcut` 子命令不存在（实测 Unknown command），必须走反查。
     */
    private fun launchShortcutIdViaRoot(
        pkg: String, sid: String, useFreeform: Boolean = false
    ): LaunchResult {
        // ① XML 主路径（2026-12-06，issue #20）：shortcuts.xml 保留 extras 真实类型
        //（支付宝 KEY_APP_ID 是 <string>、微信 type 是 <int>），读出来直接构造 Intent，不做猜测。
        val xmlEntry = runCatching { ShortcutXmlSource.find(pkg, sid) }.getOrNull()
        if (xmlEntry != null) return launchShortcutEntryViaRoot(xmlEntry, useFreeform)
        HLog.w(TAG, "shortcut root fallback: XML miss for $pkg/$sid ⇒ 回退 dump（类型未知）")

        // ② 回退：dump 反查（结果在 stdout；launchViaRoot 只读 stderr 的模式不适用）
        val lookupCmd = listOf(
            "su", "-c",
            listOf("/system/bin/cmd", "shortcut", "get-shortcuts", pkg)
                .joinToString(" ") { shellQuote(it) }
        )
        val lookupOut: String = try {
            // B4：统一 helper（顺序本就正确，补超时收敛）
            val result = runSuCapture(lookupCmd)
            if (result.exitCode != 0) {
                HLog.w(TAG, "shortcut root fallback: get-shortcuts exit=${result.exitCode}")
                return LaunchResult.Failure(
                    FailureReason.SHORTCUT_ROOT_LOOKUP_FAILED,
                    "cmd shortcut get-shortcuts exit=${result.exitCode}"
                )
            }
            result.stdout
        } catch (e: Exception) {
            HLog.w(TAG, "shortcut root fallback: lookup exec failed: ${e.message}")
            return LaunchResult.Failure(FailureReason.SHORTCUT_ROOT_LOOKUP_FAILED, e.message ?: "su exec failed")
        }

        // ② 按块切割定位目标 shortcut（sid 字面匹配，勿用单行正则——输出含换行）
        val blockStart = "ShortcutInfo {id="
        val blocks = buildList {
            var idx = lookupOut.indexOf(blockStart)
            while (idx >= 0) {
                val next = lookupOut.indexOf(blockStart, idx + blockStart.length)
                add(lookupOut.substring(idx, if (next < 0) lookupOut.length else next))
                idx = next
            }
        }
        val block = blocks.firstOrNull { it.contains("id=$sid,") }
        if (block == null) {
            HLog.w(TAG, "shortcut root fallback: sid=$sid not found in ${blocks.size} shortcuts of $pkg")
            return LaunchResult.Failure(
                FailureReason.SHORTCUT_ROOT_LOOKUP_FAILED,
                "shortcut id=$sid not found (dynamic shortcuts gone?)"
            )
        }
        val act = Regex("act=([^}\\s]+)").find(block)?.groupValues?.get(1)
        val cmp = Regex("cmp=([^}\\s]+)").find(block)?.groupValues?.get(1)
        // intent 包约束：ShortcutInfo intents 由 ShortcutService 限定在包内解析，
        // am 侧必须等价带上 -p（dump 形如 "act=... flg=... pkg=com.tencent.mm"）
        val pkgInIntent = Regex("\\spkg=([^}\\s]+)").find(block)?.groupValues?.get(1)
        val extrasContent = Regex("(?s)PersistableBundle\\[\\{(.*?)\\}\\]").find(block)
            ?.groupValues?.get(1)
        // action 是 am start 解析目标的最低要求，缺了不盲目启动
        if (act.isNullOrEmpty()) {
            HLog.w(TAG, "shortcut root fallback: sid=$sid block has no act= (parse failed)")
            return LaunchResult.Failure(
                FailureReason.SHORTCUT_ROOT_LOOKUP_FAILED,
                "shortcut id=$sid intent unparsable"
            )
        }

        // ③ 拼 am start 旗标命令，逐参 shellQuote（extras 值可能含 shell 元字符）
        val amArgs = mutableListOf("am", "start", "-a", act)
        if (useFreeform) amArgs += listOf("--windowingMode", "5")
        cmp?.let { amArgs += listOf("-n", it) }
        pkgInIntent?.let { amArgs += listOf("-p", it) }
        // PersistableBundle.toString() 不含类型信息，只能按值形推断（2026-10-05 实锤：
        // 微信 WX_SHORTCUT 的 type/ext_info_1 是 int，全按 --es 发会被 getIntExtra
        // 读默认值 → 目标 activity 静默 finish，am 照样 exit=0 假回执）。纯整数字面量
        // → --ei、超 int 整数 → --el、true/false → --ez、其余 --es。误判代价与全
        // --es 对称（目标读错类型拿默认值），不更糟。
        extrasContent?.split(", ")?.forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = pair.substring(0, eq)
                val v = pair.substring(eq + 1)
                amArgs += when {
                    v == "true" || v == "false" -> listOf("--ez", k, v)
                    v.toIntOrNull() != null -> listOf("--ei", k, v)
                    v.toLongOrNull() != null -> listOf("--el", k, v)
                    else -> listOf("--es", k, v)
                }
            }
        }
        return execAmStart(amArgs)
    }

    /**
     * 用 XML 条目启动（类型来自 XML，**零猜测**）。
     *
     * `intent-base` 形如 `#Intent;component=…;end`，直接交给 `Intent.parseUri(…, URI_INTENT_SCHEME)`；
     * XML 的 `<extras>` 按其标签类型写回 Bundle（`<string>/<int>/<long>/<boolean>/<float>`），
     * 再复用 [intentToAmArgs] 生成 `am` 参数——该函数本来就按真实类型出 `--es/--ei/--ez/--el`。
     * 这样"支付宝 String 被发成 int"这类类型失真在链路上不可能再出现。
     */
    private fun launchShortcutEntryViaRoot(
        e: ShortcutXmlCatalog.Entry, useFreeform: Boolean = false
    ): LaunchResult {
        // `intent-base` 在 XML 里是 `#Intent;…;end`（没有 `intent:` 前缀）。
        // `Intent.parseUri(…, URI_INTENT_SCHEME)` 只认带前缀的完整 URI 形态——
        // 直接喂 `#Intent;` 会静默解析成空 Intent（无 action/component），
        // 于是 am 用默认 ACTION_VIEW 起了一个隐式 Intent ⇒ 弹出"打开方式"选择器。
        // 真机 2026-12-06 实锤：修这里之前日志是 `am start -a VIEW --es …`（无 -n）。
        val raw = e.intentBase
        val uri = if (raw.startsWith("intent:")) raw else "intent:$raw"
        val intent = runCatching {
            Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
        }.getOrNull()
        if (intent == null) {
            HLog.w(TAG, "xml entry sid=${e.shortcutId}: intent-base unparsable: ${e.intentBase.take(120)}")
            return LaunchResult.Failure(FailureReason.INTENT_PARSE_ERROR, "intent-base unparsable")
        }
        // 兜底防线：解析不出 action 也解析不出 component ⇒ 发出去只会得到选择器/无目标，
        // 直接判失败（绝不让 am 用默认 VIEW 猜一个目标）。
        if (intent.action == null && intent.component == null) {
            HLog.w(TAG, "xml entry sid=${e.shortcutId}: parsed intent has no action/component")
            return LaunchResult.Failure(
                FailureReason.INTENT_PARSE_ERROR,
                "intent-base missing action/component"
            )
        }
        // 诊断（2026-12-06）：`am` 命令里出现默认 VIEW + 无 -n 时，先看这三段就能定位
        HLog.i(
            TAG,
            "xml parse: raw=[${e.intentBase.take(120)}] " +
                "act=${intent.action} cmp=${intent.component} data=${intent.data}"
        )
        // XML extras 是快捷方式的权威载荷：同名时覆盖 intent-base 里解析出来的值
        e.extras.forEach { x ->
            when (x.type) {
                ShortcutXmlCatalog.ExtraType.STRING -> intent.putExtra(x.name, x.value)
                ShortcutXmlCatalog.ExtraType.INT ->
                    x.value.toIntOrNull()?.let { intent.putExtra(x.name, it) }
                ShortcutXmlCatalog.ExtraType.LONG ->
                    x.value.toLongOrNull()?.let { intent.putExtra(x.name, it) }
                ShortcutXmlCatalog.ExtraType.BOOLEAN ->
                    x.value.toBooleanStrictOrNull()?.let { intent.putExtra(x.name, it) }
                ShortcutXmlCatalog.ExtraType.FLOAT ->
                    x.value.toFloatOrNull()?.let { intent.putExtra(x.name, it) }
            }
        }
        val amArgs = intentToAmArgs(intent, useFreeform)
        HLog.i(
            TAG,
            "xml launch: pkg=${e.packageName} sid=${e.shortcutId} label=${e.label} " +
                "extras=${e.extras.joinToString(",") { "${it.name}:${it.type}" }}"
        )
        return execAmStart(amArgs)
    }

    /**
     * 执行 `am start` 并判定结果。
     *
     * 判据沿用 2026-10-05 实锤：exit=0 **且** stderr/stdout 不含 Error 才算成功；
     * `brought to the front` warning 属成功（目标已在栈内）。exit=0 本身不可信
     * （字符串/类型不匹配时 activity 静默 finish，am 照样打 Starting）。
     */
    private fun execAmStart(amArgs: List<String>): LaunchResult {
        val execCmd = listOf("su", "-c", amArgs.joinToString(" ") { shellQuote(it) })
        HLog.i(TAG, "shortcut root fallback: am start cmd=${amArgs.joinToString(" ")}")
        return try {
            val result = runSuCapture(execCmd)
            val stdout = result.stdout.trim()
            val stderr = result.stderr.trim()
            HLog.i(TAG, "shortcut root fallback: am start out=${stdout.lineSequence().firstOrNull() ?: ""}")
            val errored = stderr.contains("Error") || stdout.contains("Error: Activity not started")
            if (result.exitCode == 0 && !errored) {
                HLog.i(TAG, "shortcut root fallback: SUCCESS")
                LaunchResult.Success(null)
            } else {
                HLog.w(TAG, "shortcut root fallback: am start exit=${result.exitCode} stderr=$stderr")
                LaunchResult.Failure(FailureReason.ROOT_EXEC_FAILED, "exit=${result.exitCode}: $stderr")
            }
        } catch (e: Exception) {
            HLog.w(TAG, "shortcut root fallback: am start exec failed: ${e.message}")
            LaunchResult.Failure(FailureReason.ROOT_EXEC_FAILED, e.message ?: "su exec failed")
        }
    }

    private fun launchQsTile(
        context: Context,
        action: ShortcutAction,
        allowRootFallback: Boolean
    ): LaunchResult {
        val validation = validateQsTile(context, action)
        if (validation is LaunchResult.Failure) return validation
        val pkg = action.packageName
        val cls = action.serviceName ?: return LaunchResult.Failure(
            FailureReason.INVALID_CONFIG, "serviceName is empty"
        )
        // 2026-12-15：点击目标两种形态——应用磁贴 "pkg/完整类名"；下拉菜单栏内建磁贴=
        // 裸 spec（无包名、无组件名，root 的 click-tile 点不到，只能 hook 数据层直点）。
        val target = QsTileSpecs.clickTarget(pkg, cls) ?: return LaunchResult.Failure(
            FailureReason.INVALID_CONFIG, "serviceName is empty"
        )
        val isSystemSpec = pkg.isNullOrEmpty()
        // 首选 SystemUI hook 直点（模块 App 也直接可广播，与 :ui 同一接收器）
        if (QsTileClickBridge.sendBlocking(context, target, RelayToken.current())) {
            return LaunchResult.Success(if (isSystemSpec) null else ComponentName(pkg!!, cls))
        }
        if (isSystemSpec) {
            return LaunchResult.Failure(
                FailureReason.LAUNCH_EXCEPTION,
                "system QS tile requires SystemUI hook (no component for click-tile)"
            )
        }
        // 回退：root 三连（编辑页测试可见 QS 闪现，属可接受代价）
        if (!allowRootFallback) {
            return LaunchResult.Failure(FailureReason.ROOT_UNAVAILABLE, "QS tile requires root fallback disabled")
        }
        if (!isRootAvailable()) {
            return LaunchResult.Failure(FailureReason.ROOT_UNAVAILABLE, "QS tile requires root (su)")
        }
        return launchQsTileViaRoot(action)
    }

    private fun launchQsTileViaRoot(action: ShortcutAction): LaunchResult {
        val pkg = action.packageName ?: return LaunchResult.Failure(
            FailureReason.INVALID_CONFIG, "packageName is empty"
        )
        val cls = action.serviceName ?: return LaunchResult.Failure(
            FailureReason.INVALID_CONFIG, "serviceName is empty"
        )
        val fullCls = if (cls.startsWith(".")) "$pkg$cls" else cls
        if (!pkg.matches(PKG_ACTIVITY_REGEX) || !fullCls.matches(PKG_ACTIVITY_REGEX)) {
            return LaunchResult.Failure(FailureReason.INVALID_CONFIG, "Invalid tile component")
        }
        // 组合脚本（2026-09-05 用户 T4 实测定稿）：expand-settings 唤醒 QS → click-tile
        // → collapse 还原。组件名已过正则白名单（仅字母数字点），脚本为常量组合——
        // 整串作为单个 -c 参数裸传（不可再 shellQuote：su 内层 sh 会把引号包裹的
        // 整串当成一个命令名，exit=127 "not found"，11:22 实测）
        val script = "/system/bin/cmd statusbar expand-settings; sleep 0.3; " +
            "/system/bin/cmd statusbar click-tile $pkg/$fullCls; sleep 0.2; " +
            "/system/bin/cmd statusbar collapse"
        val cmd = listOf("su", "-c", script)
        HLog.i(TAG, "launchQsTileViaRoot: $script")
        return try {
            // B4：统一 helper（先读流后 waitFor + 超时；原顺序会因输出满缓冲互等）
            val result = runSuCapture(cmd)
            val errorOutput = result.stderr.trim()
            if (result.exitCode == 0) {
                HLog.i(TAG, "launchQsTileViaRoot: SUCCESS")
                LaunchResult.Success(null)
            } else {
                HLog.w(TAG, "launchQsTileViaRoot: exit=${result.exitCode}, error=$errorOutput")
                LaunchResult.Failure(FailureReason.ROOT_EXEC_FAILED, "exit=${result.exitCode}: $errorOutput")
            }
        } catch (e: Exception) {
            HLog.e(TAG, "launchQsTileViaRoot: exception", e)
            LaunchResult.Failure(FailureReason.ROOT_UNAVAILABLE, e.message ?: "su exec failed")
        }
    }

    /**
     * QS_TILE 轻量验证：
     * - 应用磁贴（有包名）：包已安装 + 字段齐全即可（QS 归属无法静态判断）；
     * - 下拉菜单栏内建磁贴（无包名，2026-12-15）：serviceName 非空且是合法裸 spec（不含 '/' 的
     *   非 custom 形态）即可——是否在面板/是否存在由 SystemUI hook 运行时裁决。
     */
    private fun validateQsTile(context: Context, action: ShortcutAction): LaunchResult {
        val pkg = action.packageName
        val cls = action.serviceName
        if (cls.isNullOrEmpty()) {
            return LaunchResult.Failure(FailureReason.INVALID_CONFIG, "serviceName is empty")
        }
        if (pkg.isNullOrEmpty()) {
            return if (!cls.contains('/') && QsTileSpecs.isSystemSpec(cls)) {
                LaunchResult.Success(null)
            } else {
                LaunchResult.Failure(FailureReason.INVALID_CONFIG, "invalid system QS tile spec: $cls")
            }
        }
        return try {
            context.packageManager.getPackageInfo(pkg, 0)
            LaunchResult.Success(ComponentName(pkg, cls))
        } catch (e: PackageManager.NameNotFoundException) {
            LaunchResult.Failure(FailureReason.APP_NOT_INSTALLED, "Package not found: $pkg")
        }
    }

    private fun buildIntent(action: ShortcutAction): BuildIntentResult = when (action.kind) {
        ShortcutKind.COMPONENT, ShortcutKind.ACTIVITY -> buildActivityIntent(action)
        ShortcutKind.INTENT_URI -> buildIntentUri(action)
        ShortcutKind.SERVICE -> buildServiceIntent(action)
        ShortcutKind.QS_TILE -> BuildIntentResult.Failure(
            FailureReason.INVALID_CONFIG, "QS_TILE is dispatched via statusbar command, not Intent"
        )
        ShortcutKind.SHORTCUT_ID -> BuildIntentResult.Failure(
            FailureReason.INVALID_CONFIG, "SHORTCUT_ID is dispatched via launcher bridge, not Intent"
        )
        ShortcutKind.TOOLBOX -> BuildIntentResult.Failure(
            FailureReason.INVALID_CONFIG, "TOOLBOX cannot be built as Intent"
        )
        // 组不是启动单元（§B0）：扇形层展开、子项各自走 actionHandle，不经 Intent/root 通道
        ShortcutKind.GROUP -> BuildIntentResult.Failure(
            FailureReason.INVALID_CONFIG, "GROUP is expanded in fan overlay, not launched as Intent"
        )
    }

    /**
     * 对 activityName 做规范化，一律返回**绝对类名**：
     * PMS/AMS 对组件类名字面匹配，前导点组件查不到也启不了（ComponentName 双参构造
     * 不展开前导点，只有 unflattenFromString/am -n 才展开）——历史版在此剥 pkg 前缀
     * 产出 ".相对名"，是 fan COMPONENT 快捷方式静默假成功的真根因（0918 saga）。
     */
    private fun normalizeActivityName(pkg: String, act: String): String {
        var cleaned = act.trim { it <= ' ' || it in '\u0000'..'\u001f' || it in '\u007f'..'\u009f' }
        if (cleaned.startsWith(".")) return pkg + cleaned  // 相对名拼回包名成绝对名
        if (!cleaned.contains('.')) return cleaned   // 不是类名，原样返回
        return cleaned  // 完整类名原样返回（含 pkg 前缀不再剥离）
    }

    /**
     * 在目标包的所有已声明 Activity 中查找 componentName 对应的 ActivityInfo。
     * 比 getActivityInfo 更宽松：不检查 exported，也不受 QUERY_ALL_PACKAGES 限制。
     * 仅用于 resolveActivity 返回 null 时的 fallback 探测。
     */
    private fun findActivityInfo(pm: PackageManager, component: ComponentName): ActivityInfo? {
        val pkgName = component.packageName ?: return null
        // component.className 可能是相对名，展开为绝对名再匹配
        val fullClassName = if (component.className.startsWith("."))
            "$pkgName${component.className}" else component.className
        return try {
            @Suppress("DEPRECATION")
            val pkgInfo = pm.getPackageInfo(pkgName, PackageManager.GET_ACTIVITIES)
            pkgInfo?.activities?.find { it.name == fullClassName }
        } catch (e: Exception) {
            HLog.w(TAG, "findActivityInfo: cannot query $pkgName activities: ${e.message}")
            null
        }
    }

    private fun buildActivityIntent(action: ShortcutAction): BuildIntentResult {
        val pkg = action.packageName
        val act = normalizeActivityName(action.packageName ?: "", action.activityName ?: "")

        if (pkg.isNullOrEmpty()) {
            return BuildIntentResult.Failure(FailureReason.INVALID_CONFIG, "packageName is empty")
        }
        if (act.isNullOrEmpty()) {
            return BuildIntentResult.Failure(FailureReason.INVALID_CONFIG, "activityName is empty")
        }

        val intent = Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(pkg, act)
            // 2026-11-01：COMPONENT 草稿也能带 action/extras —— 小爱那类目标在"应用组件"
        // 流程里先被选成 COMPONENT，启动时才由 `detectComponentType` 转成 SERVICE；
        // 若这里不带上，转过去之后就只剩 component（等于换了个功能，静默）。
            action.action?.trim()?.takeIf { it.isNotEmpty() }?.let { this.action = it }
            action.extras.forEach { (k, v) -> putExtra(k, v) }
        }
        return BuildIntentResult.Success(intent)
    }

    private fun buildServiceIntent(action: ShortcutAction): BuildIntentResult {
        val pkg = action.packageName ?: return BuildIntentResult.Failure(
            FailureReason.INVALID_CONFIG, "packageName is empty")
        val svc = normalizeServiceName(pkg, action.serviceName ?: return BuildIntentResult.Failure(
            FailureReason.INVALID_CONFIG, "serviceName is empty"))

        // 2026-11-01：SERVICE 现在支持 action + String extras（小爱识屏等靠 extras 区分功能）。
        // action 非法 ⇒ 明确失败，别发出"只有 component"的半截 Intent（VA 会当普通 ASSIST 吞掉）。
        if (!ShortcutServiceSpec.validAction(action.action)) {
            return BuildIntentResult.Failure(FailureReason.INVALID_CONFIG, "invalid action")
        }
        val intent = Intent().apply {
            component = ComponentName(pkg, svc)
            action.action?.trim()?.takeIf { it.isNotEmpty() }?.let { this.action = it }
            action.extras.forEach { (k, v) -> putExtra(k, v) }
        }
        return BuildIntentResult.Success(intent)
    }

    /**
     * 对 serviceName 做规范化（同 normalizeActivityName：一律返回绝对类名，不剥前缀）。
     */
    private fun normalizeServiceName(pkg: String, svc: String): String {
        var cleaned = svc.trim { it <= ' ' || it in '\u0000'..'\u001f' || it in '\u007f'..'\u009f' }
        if (cleaned.startsWith(".")) return pkg + cleaned
        if (!cleaned.contains('.')) return cleaned
        return cleaned
    }

    private fun buildIntentUri(action: ShortcutAction): BuildIntentResult {
        val uriStr = action.intentUri
        if (uriStr.isNullOrEmpty()) {
            return BuildIntentResult.Failure(FailureReason.INVALID_CONFIG, "intentUri is empty")
        }

        return try {
            // 形态规范化（2026-12-06）：`intent:#Intent;…` / 裸 `#Intent;…` 都要补成
            // `intent:` 前缀再解析，否则会掉进下面的 ACTION_VIEW 分支被当成网址打开。
            val intentScheme = com.lsp.hypersidebar.util.IntentUriSpec.toIntentUriScheme(uriStr)
            val intent = if (intentScheme != null) {
                val parsed = Intent.parseUri(intentScheme, Intent.URI_INTENT_SCHEME)
                // parseUri(URI_INTENT_SCHEME) 会自动追加 CATEGORY_BROWSABLE（浏览器链接语义），
                // 导致只声明 DEFAULT 的目标（如微信快捷动作派发 Activity）resolveActivity 必然
                // 落空——剥离该类别使解析行为与 am start 一致（2026-08-31 微信快捷方式实测定位）
                parsed.removeCategory(Intent.CATEGORY_BROWSABLE)
                parsed
            } else {
                // 普通 URI (如 weixin://, alipays://) 走 ACTION_VIEW
                Intent(Intent.ACTION_VIEW, Uri.parse(uriStr))
            }

            // 解析出来没有 action/component/data ⇒ 发出去只会得到默认 VIEW，
            // 直接判失败（判据与 XML 启动路径一致，绝不让系统去猜目标）
            if (!com.lsp.hypersidebar.util.IntentUriSpec.hasTarget(
                    intent.action, intent.component?.flattenToShortString(), intent.dataString
                )
            ) {
                return BuildIntentResult.Failure(
                    FailureReason.INTENT_PARSE_ERROR,
                    "intent uri has no action/component/data"
                )
            }

            // 安全清洗：剥离危险字段
            sanitizeIntent(intent)

            // 如果指定了 packageName，限制解析范围
            if (!action.packageName.isNullOrEmpty()) {
                intent.setPackage(action.packageName)
            }

            BuildIntentResult.Success(intent)
        } catch (e: Exception) {
            BuildIntentResult.Failure(
                FailureReason.INTENT_PARSE_ERROR,
                "Failed to parse URI: ${e.message}"
            )
        }
    }

    /**
     * Intent 安全清洗：
     * - 清除 ClipData
     * - 清除 FLAG_GRANT_* 权限位
     * - 剥离 selector
     * - 清除 grants
     *
     * extras 不清洗（2026-08-31 修订）：INTENT_URI 快捷方式的载荷（如微信快捷动作的
     * LaunchType/digest/token）就在 extras 里，清空=目标收到空 intent 无动作；
     * 本模块为个人自用配置，intent 内容即用户本人输入，非不可信来源。
     */
    private fun sanitizeIntent(intent: Intent) {
        intent.clipData = null
        intent.selector = null

        // 清除所有 grant 标志
        intent.flags = intent.flags and
            Intent.FLAG_GRANT_READ_URI_PERMISSION.inv() and
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION.inv() and
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION.inv() and
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION.inv()
    }

    private fun validateIntent(context: Context, intent: Intent, action: ShortcutAction): LaunchResult {
        val pm = context.packageManager

        // 检查目标应用是否安装
        val targetPkg = action.packageName
            ?: intent.`package`
            ?: intent.component?.packageName

        if (targetPkg != null) {
            try {
                pm.getPackageInfo(targetPkg, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                return LaunchResult.Failure(
                    FailureReason.APP_NOT_INSTALLED,
                    "Package not found: $targetPkg"
                )
            }
        }

        // 解析目标 Activity
        val resolveInfo = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?: pm.resolveActivity(intent, 0)

        if (resolveInfo == null) {
            // resolveActivity 对非 exported Activity 返回 null，
            // 回退用 getActivityInfo 探测：如果 Activity 确实存在，放行让 launch() 去试。
            val component = intent.component ?: run {
                HLog.w(TAG, "validateIntent: resolveActivity null and no component: " +
                    "action=${intent.action} pkg=${intent.`package`} categories=${intent.categories}")
                return LaunchResult.Failure(
                    FailureReason.ACTIVITY_NOT_FOUND,
                    "No component set and resolveActivity returned null"
                )
            }
            // 第一层：直接 getActivityInfo（对 exported Activity 有效）
            try {
                @Suppress("DEPRECATION")
                pm.getActivityInfo(component, 0)
                Log.d(TAG, "validateIntent: resolveActivity null but getActivityInfo found ${component.flattenToShortString()}, allowing")
                return LaunchResult.Success(component)
            } catch (_: PackageManager.NameNotFoundException) {
                // 第二层：getPackageInfo(GET_ACTIVITIES) 遍历 Activity 列表（比 getActivityInfo 宽松）
                val found = findActivityInfo(pm, component)
                if (found != null) {
                    Log.d(TAG, "validateIntent: getActivityInfo miss but foundActivityInfo hit ${component.flattenToShortString()}, allowing")
                    return LaunchResult.Success(component)
                }
            } catch (_: SecurityException) {
                // 系统 UID 下 SecurityException 可能说明 Activity 存在但不可见，再试 findActivityInfo
                val found = findActivityInfo(pm, component)
                if (found != null) {
                    Log.d(TAG, "validateIntent: getActivityInfo SecurityException but foundActivityInfo hit ${component.flattenToShortString()}, allowing")
                    return LaunchResult.Success(component)
                }
            }
            return LaunchResult.Failure(
                FailureReason.ACTIVITY_NOT_FOUND,
                "No activity resolves and all fallbacks failed: ${component.flattenToShortString()}"
            )
        }

        // 检查 exported
        val activityInfo = resolveInfo.activityInfo ?: return LaunchResult.Failure(
            FailureReason.ACTIVITY_NOT_FOUND,
            "Resolved but no activityInfo"
        )

        // uid 注记（0918 ps+dumpsys 定案）：:ui（com.miui.securitycenter:ui）真实 uid=1000/system
        // （sharedUser=android.uid.system，持 START_ANY_ACTIVITY），非 exported 目标由 uid-1000
        // 进程直启是放行的；0907"并非 uid 1000"系 getCallingUid 误读已作废，当年"直启静默假成功"
        // 实为相对类名组件 bug（normalizeActivityName 剥前缀产出 ".相对名"），0918 已修
        if (!activityInfo.exported && android.os.Process.myUid() != android.os.Process.SYSTEM_UID) {
            return LaunchResult.Failure(
                FailureReason.NOT_EXPORTED,
                "Activity not exported: ${activityInfo.packageName}/${activityInfo.name}"
            )
        }

        return LaunchResult.Success(
            ComponentName(activityInfo.packageName, activityInfo.name)
        )
    }

    /**
     * ROOT 启动：通过 su -c "am start ..." 绕过 exported 限制。
     */
    private fun launchViaRoot(action: ShortcutAction, intent: Intent? = null): LaunchResult {
        // INTENT_URI 优先从已解析的 Intent 生成 am 旗标命令（-a/--es 形式）：
        // 位置参数传 intent:// URI 会在 am 内部再走一次 parseUri（追加 BROWSABLE，
        // 真机实测 shell 也解析失败）；buildAmCommand 的 URI 分支会因 ';' 直接拒绝。
        val cmdArgs: List<String> = when (action.kind) {
            ShortcutKind.INTENT_URI ->
                intent?.let { intentToAmArgs(it) } ?: buildAmCommand(action)?.toList()
            else -> buildAmCommand(action)?.toList()
        } ?: return LaunchResult.Failure(
            FailureReason.INVALID_CONFIG,
            "Cannot build am command for kind=${action.kind}"
        )

        // su -c expects a single command string, not individual arguments；
        // 参数值可能含 shell 元字符（intent URI 里的 # ; & 空格等），逐参单引号包裹
        val fullCmd = listOf("su", "-c", cmdArgs.joinToString(" ") { shellQuote(it) })
        HLog.i(TAG, "launchViaRoot: ${fullCmd.joinToString(" ")}")

        return try {
            // B4：统一 helper（先读流后 waitFor + 超时）
            val result = runSuCapture(fullCmd)
            val errorOutput = result.stderr.trim()

            if (result.exitCode == 0) {
                HLog.i(TAG, "launchViaRoot: SUCCESS")
                LaunchResult.Success(null)
            } else {
                HLog.w(TAG, "launchViaRoot: exit=${result.exitCode}, error=$errorOutput")
                if (errorOutput.contains("not exported") || errorOutput.contains("Permission Denial")) {
                    LaunchResult.Failure(FailureReason.NOT_EXPORTED, errorOutput)
                } else {
                    LaunchResult.Failure(FailureReason.ROOT_EXEC_FAILED, "exit=${result.exitCode}: $errorOutput")
                }
            }
        } catch (e: Exception) {
            HLog.e(TAG, "launchViaRoot: exception", e)
            LaunchResult.Failure(FailureReason.ROOT_UNAVAILABLE, e.message ?: "su exec failed")
        }
    }

    /**
     * 把已解析的 Intent 转成 am start 旗标参数（root 路径用）。
     * 基本类型 extras 逐项输出；am CLI 表达不了的类型（Bundle/Serializable 等）跳过。
     */
    private fun intentToAmArgs(
        intent: Intent, useFreeform: Boolean = false
    ): List<String> {
        val args = mutableListOf("am", "start")
        if (useFreeform) args += listOf("--windowingMode", "5")
        intent.action?.let { args += listOf("-a", it) }
        intent.`package`?.let { args += listOf("-p", it) }
        intent.component?.let { args += listOf("-n", it.flattenToShortString()) }
        intent.categories?.filter { it != Intent.CATEGORY_BROWSABLE }?.forEach {
            args += listOf("-c", it)
        }
        val extras = intent.extras
        if (extras != null) {
            for (key in extras.keySet()) {
                when (val v: Any? = extras[key]) {
                    null -> {}
                    is String -> args += listOf("--es", key, v)
                    is Int -> args += listOf("--ei", key, v.toString())
                    is Long -> args += listOf("--el", key, v.toString())
                    is Boolean -> args += listOf("--ez", key, v.toString())
                    is Float -> args += listOf("--ef", key, v.toString())
                    is Double -> args += listOf("--ef", key, v.toString())
                    else -> HLog.w(TAG, "intentToAmArgs: skip unsupported extra $key=${v::class.java.simpleName}")
                }
            }
        }
        return args
    }

    /** su -c 单命令串的参数安全引用（POSIX 单引号包裹，内部单引号转义）。 */
    private fun shellQuote(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"

    /**
     * 兜底启动：跳过 validateIntent 的 exported/not-found 检查，直接 try-catch 启动。
     * 用于 validateIntent 误判非 exported Activity 的场景。
     */
    private fun tryLaunchDirect(
        context: Context,
        intent: Intent,
        strategy: LaunchStrategy,
        action: ShortcutAction,
        allowRootFallback: Boolean,
        freeformEnabled: Boolean = false
    ): LaunchResult {
        if (freeformEnabled) {
            val freeform = tryFreeformLaunch(context, intent, intent.component)
            if (freeform != null) return freeform
        }
        return try {
            if (!strategy.startActivity(context, intent)) {
                HLog.w(TAG, "tryLaunchDirect: strategy refused (${strategy.name}), component=${intent.component}")
                return if (allowRootFallback && isRootAvailable()) {
                    HLog.i(TAG, "tryLaunchDirect: strategy refused, trying ROOT fallback")
                    launchViaRoot(action, intent)
                } else {
                    LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, "strategy refused")
                }
            }
            val cn = intent.component ?: intent.resolveActivity(context.packageManager)
            HLog.i(TAG, "tryLaunchDirect: SUCCESS via ${strategy.name}, component=$cn")
            LaunchResult.Success(cn)
        } catch (e: SecurityException) {
            HLog.w(TAG, "tryLaunchDirect: SecurityException via ${strategy.name}, trying ROOT", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action, intent)
            } else {
                LaunchResult.Failure(FailureReason.SECURITY_EXCEPTION, e.message ?: "Permission denied")
            }
        } catch (e: android.content.ActivityNotFoundException) {
            // Android 对非 exported Activity 在 Instrumentation 层面抛 ANF 而非 SecurityException
            // 预检区分"包存在但 exported=false"（可 ROOT fallback）vs "真不存在"
            val comp = intent.component
            val pkg = comp?.packageName ?: intent.`package`
            if (pkg != null && allowRootFallback) {
                val pkgInstalled = runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
                if (pkgInstalled && isRootAvailable()) {
                    HLog.w(TAG, "tryLaunchDirect: ActivityNotFoundException but package exists, trying ROOT fallback", e)
                    return launchViaRoot(action, intent)
                }
            }
            HLog.e(TAG, "tryLaunchDirect: ActivityNotFoundException via ${strategy.name}", e)
            LaunchResult.Failure(FailureReason.ACTIVITY_NOT_FOUND, e.message ?: "Activity not found")
        } catch (e: Exception) {
            HLog.e(TAG, "tryLaunchDirect: exception via ${strategy.name}", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action, intent)
            } else {
                LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, e.message ?: "Unknown error")
            }
        }
    }

    /**
      * 兜底启动：跳过 validateService 的解析检查，直接 try-catch 启动 startService。
      * 用于 validateService 因包可见性限制误判 ACTIVITY_NOT_FOUND（实际服务存在且可启动）的场景。
      */
    private fun tryLaunchServiceDirect(
        context: Context,
        intent: Intent,
        action: ShortcutAction,
        allowRootFallback: Boolean
    ): LaunchResult {
        return try {
            context.startService(intent)
            HLog.i(TAG, "tryLaunchServiceDirect: SUCCESS via startService, component=${intent.component}")
            LaunchResult.Success(intent.component)
        } catch (e: SecurityException) {
            HLog.w(TAG, "tryLaunchServiceDirect: SecurityException, trying ROOT", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action)
            } else {
                LaunchResult.Failure(FailureReason.SECURITY_EXCEPTION, e.message ?: "Permission denied")
            }
        } catch (e: IllegalStateException) {
            // Android 8+ 后台启动限制（从设置页触发时可能出现）
            HLog.w(TAG, "tryLaunchServiceDirect: IllegalStateException (background restriction), trying ROOT", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action)
            } else {
                LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, e.message ?: "Background service restriction")
            }
        } catch (e: Exception) {
            HLog.e(TAG, "tryLaunchServiceDirect: exception", e)
            if (allowRootFallback && isRootAvailable()) {
                launchViaRoot(action)
            } else {
                LaunchResult.Failure(FailureReason.LAUNCH_EXCEPTION, e.message ?: "Unknown error")
            }
        }
    }

    private fun buildAmCommand(action: ShortcutAction): Array<String>? {
        return when (action.kind) {
            ShortcutKind.COMPONENT, ShortcutKind.ACTIVITY -> {
                val pkg = action.packageName ?: return null
                val act = normalizeActivityName(pkg, action.activityName ?: return null)
                // normalizeActivityName 0918 起产出绝对类名；此处前导点展开保留兜底
                //（PKG_ACTIVITY_REGEX 不接受前导点）
                val fullAct = if (act.startsWith(".")) "$pkg$act" else act
                if (!pkg.matches(PKG_ACTIVITY_REGEX) || !fullAct.matches(PKG_ACTIVITY_REGEX)) {
                    return null
                }
                val base = mutableListOf("am", "start")
                action.action?.trim()?.takeIf { it.isNotEmpty() && ShortcutServiceSpec.validAction(it) }
                    ?.let { base += "-a"; base += it }
                base += "-n"; base += "$pkg/$fullAct"
                action.extras.forEach { (k, v) ->
                    if (!ShortcutServiceSpec.validKey(k) || v.contains('\n')) return null
                    base += "--es"; base += k; base += v
                }
                base.toTypedArray()
            }
            ShortcutKind.INTENT_URI -> {
                val uri = action.intentUri ?: return null
                if (uri.contains('"') || uri.contains(';') || uri.contains('|') ||
                    uri.contains('&') || uri.contains('`') || uri.contains('$') ||
                    uri.contains(' ') || uri.contains('\\') || uri.contains('\n') ||
                    uri.contains('\'')) {
                    return null
                }
                if (uri.startsWith("intent://") || uri.startsWith("#Intent")) {
                    // intent:// URI 必须用 -U（am 内部走 Intent.parseUri），
                    // 用 -d 会把整串当成 data URI，目标收到的是错误 intent
                    arrayOf("am", "start", "-U", uri)
                } else {
                    val pkg = action.packageName
                    if (!pkg.isNullOrEmpty()) {
                        // 限制解析范围要用 -p；裸包名位置参数会被 am 忽略
                        arrayOf("am", "start", "-a", "android.intent.action.VIEW", "-d", uri, "-p", pkg)
                    } else {
                        arrayOf("am", "start", "-a", "android.intent.action.VIEW", "-d", uri)
                    }
                }
            }
            ShortcutKind.SERVICE -> {
                val pkg = action.packageName ?: return null
                val svc = normalizeServiceName(pkg, action.serviceName ?: return null)
                val fullSvc = if (svc.startsWith(".")) "$pkg$svc" else svc
                if (!pkg.matches(PKG_ACTIVITY_REGEX) || !fullSvc.matches(PKG_ACTIVITY_REGEX)) {
                    return null
                }
                // 与直启同源（ShortcutServiceSpec）：action/extras 少一个都等于换了个功能
                ShortcutServiceSpec.amStartServiceCommand(pkg, fullSvc, action.action, action.extras)
                    ?.toTypedArray() ?: return null
            }
            ShortcutKind.QS_TILE -> {
                val pkg = action.packageName ?: return null
                val cls = normalizeServiceName(pkg, action.serviceName ?: return null)
                val fullCls = if (cls.startsWith(".")) "$pkg$cls" else cls
                if (!pkg.matches(PKG_ACTIVITY_REGEX) || !fullCls.matches(PKG_ACTIVITY_REGEX)) {
                    return null
                }
                // statusbar 是 cmd 的子命令而非独立二进制（漏掉 cmd 前缀 exit=127，
                // 2026-09-05 编辑页测试实测）；绝对路径防 su 环境 PATH 不全
                arrayOf("/system/bin/cmd", "statusbar", "click-tile", "$pkg/$fullCls")
            }
            ShortcutKind.TOOLBOX -> null
            ShortcutKind.SHORTCUT_ID -> null
            // 组不是启动单元（§B0）：root 兜底通道不适用（同 buildIntent 注释）
            ShortcutKind.GROUP -> null
        }
    }
}
