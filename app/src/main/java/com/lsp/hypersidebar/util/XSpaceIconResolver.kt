package com.lsp.hypersidebar.util

import android.content.Context
import android.graphics.drawable.Drawable
import android.content.pm.ApplicationInfo
import android.os.UserHandle
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/** [XSpaceIconResolver] 最近一次能力探测结果，供 SelfCheck 直接导出。 */
data class XSpaceIconCapability(
    val className: String,
    val userClassAvailable: Boolean,
    val twoArgAvailable: Boolean,
    val threeArgAvailable: Boolean,
    val lastOutcome: String,
    val lastPackageName: String?,
    val lastUserId: Int,
    val degradedKeyCount: Int,
    val discoveredMethods: String = ""
)

/**
 * ROM 双开图标解析：user 0 直接使用 PM 原图标，user 999 优先复用 ROM 角标。
 *
 * ROM 证据（.ota-extract/jadx/sec-os3-full）：
 * - `miui.securityspace.XSpaceUserHandle`：BubbleStackView.java:32、BubbleViewInfoTask.java:22。
 * - `getXSpaceIcon(Context, Drawable)`：BubbleStackView.java:616-620、BubbleViewInfoTask.java:55-60。
 * - `getXSpaceIcon(Context, Drawable, int)`：AbstractC7564N0.java:10-13；调用方传 uid，
 *   见 com/miui/powercenter/batteryhistory/C10163f0.java:189-190。
 *
 * 三进程可达性 spike 需要真机；反射不可用或调用失败时只返回原图标，并由 UI 层决定是否
 * 追加可见“ · 双开”。本类不改 label，也不创建线程/接收器。
 *
 * 2026-12-18 真机实测（marble/OS4）：`:ui` 进程 rom_two_arg 可用；模块进程类可找到但
 * 两个已知签名都找不到 ⇒ 探测改为“枚举该类全部 getXSpaceIcon 声明并按参数形状自适应
 *  调用”，签名清单写进能力快照供自检导出；全部失败才降级原图标。
 * 同日二次实测：模块进程枚举结果 methods=[] —— miui-framework 里的方法对普通应用
 * 进程被隐藏 API 整表过滤（`:ui` 平台签名进程不受此限）；DexClassLoader 换类加载器
 * 也绕不过该过滤（调用方身份决定可见性）。jadx 读真实现（miui-framework.jar 的
 * XSpaceUserHandle/CrossUserUtilsCompat）：反射断链后它调的正是系统公开入口
 * `PackageManager.getUserBadgedIcon(icon, userHandle)` 画角标（前面只有一层位图缓存
 * 复制，与渲染无关）。故解析顺序：ROM 反射（`:ui` 精确路径）→ 公开 API 系统角标
 * （模块进程可用、同一系统合成实现）→ 原图降级。
 */
object XSpaceIconResolver {

    private const val TAG = "XSpaceIcon"
    const val CLASS_NAME = "miui.securityspace.XSpaceUserHandle"
    private const val METHOD_NAME = "getXSpaceIcon"
    /** uid 每用户区间（PER_USER_RANGE）：999*此值得到 user 999 的任一 uid 供 getUserHandleForUid 派生句柄。 */
    private const val UID_PER_USER_RANGE = 100000

    internal enum class IconMethodKind(val priority: Int) {
        TWO_ARG(0),
        THREE_ARG_UID(1),
        THREE_ARG_USERHANDLE(2),
        GENERIC(3)
    }

    internal class Candidate(
        val method: Method,
        val kind: IconMethodKind,
        val receiver: Any?
    )

    private data class Reflection(
        val userClass: Class<*>?,
        val candidates: List<Candidate> = emptyList(),
        val signatures: String = ""
    )

    private val reflectionLock = Any()
    private val degradedKeys = ConcurrentHashMap.newKeySet<AppKey>()

    @Volatile private var reflection: Reflection? = null
    @Volatile private var reflectionProbed = false
    @Volatile private var failureLogged = false
    @Volatile private var successLogged = false
    @Volatile private var capability = XSpaceIconCapability(
        className = CLASS_NAME,
        userClassAvailable = false,
        twoArgAvailable = false,
        threeArgAvailable = false,
        lastOutcome = "not_probed",
        lastPackageName = null,
        lastUserId = AppKey.MAIN_USER_ID,
        degradedKeyCount = 0
    )

    /** 返回最近一次探测/解析状态；不触发类加载。 */
    fun snapshot(): XSpaceIconCapability = capability

    /** SelfCheck 入口：先按当前进程 classloader 探测，再返回状态。 */
    fun snapshot(context: Context): XSpaceIconCapability {
        reflectionFor(context)
        return capability
    }

    /** 返回最近一次探测/解析状态；不触发类加载。 */
    fun describe(): String {
        val current = capability
        return buildString {
            append("class=").append(current.className)
            append(" userClass=").append(current.userClassAvailable)
            append(" twoArg=").append(current.twoArgAvailable)
            append(" threeArg=").append(current.threeArgAvailable)
            append(" last=").append(current.lastOutcome)
            append(" degradedKeys=").append(current.degradedKeyCount)
            append(" methods=[").append(current.discoveredMethods).append("]")
        }
    }

    /** SelfCheck 入口：先按当前进程 classloader 探测，再返回文本。 */
    fun describe(context: Context): String {
        reflectionFor(context)
        return describe()
    }

    /** 仅当 user 999 实际回退到原图标时为 true，供 UI 层决定可见后缀。 */
    fun degraded(packageName: String, userId: Int): Boolean =
        userId == AppKey.XSPACE_USER_ID && degradedKeys.contains(AppKey(packageName, userId))

    /**
     * 解析真包名图标。user 999 的两个 ROM 重载都失败时返回 PM 原图标。
     * 三参重载只在已取得 `ApplicationInfo.uid` 后调用。
     */
    fun resolve(context: Context, packageName: String, userId: Int): Drawable? {
        if (packageName.isBlank()) return null
        val appContext = context.applicationContext ?: context
        val key = AppKey(packageName, userId)
        val original = runCatching {
            appContext.packageManager.getApplicationIcon(packageName)
        }.onFailure {
            HLog.w(
                TAG,
                "original icon load failed: pkg=$packageName user=$userId " +
                    "(${it.javaClass.simpleName}: ${it.message})"
            )
        }.getOrNull() ?: return null

        if (userId == AppKey.MAIN_USER_ID) {
            degradedKeys.remove(key)
            record(key, "pm_original")
            return original
        }
        if (userId != AppKey.XSPACE_USER_ID) {
            degradedKeys.add(key)
            record(key, "unsupported_user_original")
            HLog.w(TAG, "unsupported icon user=$userId pkg=$packageName; fallback=original_icon")
            return original
        }

        val reflected = reflectionFor(appContext)
        var uidLoaded = false
        var uidValue: Int? = null
        fun uid(): Int? {
            if (!uidLoaded) {
                uidLoaded = true
                uidValue = runCatching {
                    appContext.packageManager.getApplicationInfo(packageName, 0).uid
                }.onFailure {
                    HLog.w(TAG, "ApplicationInfo.uid unavailable: pkg=$packageName (${it.javaClass.simpleName}: ${it.message})")
                }.getOrNull()
            }
            return uidValue
        }
        var userHandleValue: UserHandle? = null
        var userHandleTried = false
        fun userHandle(): UserHandle? {
            if (!userHandleTried) {
                userHandleTried = true
                userHandleValue = runCatching { userHandleOf(AppKey.XSPACE_USER_ID) }
                    .onFailure { HLog.w(TAG, "UserHandle construction failed: ${it.message}") }
                    .getOrNull()
            }
            return userHandleValue
        }
        for (candidate in reflected.candidates) {
            val args = buildArgs(candidate.kind, candidate.method, appContext, original, packageName, ::uid, ::userHandle) ?: continue
            val official = runCatching {
                candidate.method.invoke(candidate.receiver, *args) as? Drawable
            }.onFailure {
                HLog.w(
                    TAG,
                    "getXSpaceIcon(${candidate.kind}) failed: pkg=$packageName " +
                        "method=${candidate.method.name} (${it.javaClass.simpleName}: ${it.message})"
                )
            }.getOrNull()
            if (official != null) {
                val outcome = when (candidate.kind) {
                    IconMethodKind.TWO_ARG -> "rom_two_arg"
                    IconMethodKind.THREE_ARG_UID -> "rom_three_arg_uid"
                    IconMethodKind.THREE_ARG_USERHANDLE -> "rom_three_arg_userhandle"
                    IconMethodKind.GENERIC -> "rom_generic"
                }
                markOfficial(key, outcome)
                return official
            }
        }

        // jadx 实证的 ROM 合成入口（CrossUserUtilsCompat 末行）：系统公开 API 在模块进程
        // 同样可用（框架隐藏方法被过滤只影响反射枚举，不影响这条公开链）。getUserBadgedIcon
        // 返回系统 BadgedDrawable，角标资源/几何与 ROM 侧边栏一致；ROM 前面的位图缓存复制
        // （createDrawableWithCache）只影响缓存复用不改变像素，跳过。
        val badged = badgedIconViaPackageManager(appContext, original, packageName)
        if (badged != null) {
            markOfficial(key, "pm_badged_icon")
            return badged
        }

        degradedKeys.add(key)
        record(key, "degraded_original")
        logCapabilityMissing(packageName, userId, reflected)
        return original
    }

    private fun badgedIconViaPackageManager(context: Context, icon: Drawable, packageName: String): Drawable? {
        val userHandle = runCatching {
            UserHandle.getUserHandleForUid(AppKey.XSPACE_USER_ID * UID_PER_USER_RANGE)
        }.onFailure {
            HLog.w(TAG, "getUserHandleForUid(user999) failed: pkg=$packageName (${it.javaClass.simpleName}: ${it.message})")
        }.getOrNull() ?: return null
        return runCatching {
            context.packageManager.getUserBadgedIcon(icon, userHandle)
        }.onFailure {
            HLog.w(TAG, "getUserBadgedIcon failed: pkg=$packageName (${it.javaClass.simpleName}: ${it.message})")
        }.getOrNull()
    }

    private fun reflectionFor(context: Context): Reflection {
        reflection?.let { return it }
        synchronized(reflectionLock) {
            reflection?.let { return it }
            if (reflectionProbed) {
                return Reflection(null)
            }
            reflectionProbed = true
            val loaders = listOfNotNull(
                context.classLoader,
                ClassLoader.getSystemClassLoader(),
                XSpaceIconResolver::class.java.classLoader
            ).distinct()
            val loadedClasses = loaders.mapNotNull { loader ->
                runCatching { Class.forName(CLASS_NAME, false, loader) }.getOrNull()
            }.distinct()
            val userClass = loadedClasses.firstOrNull()
            if (userClass == null) {
                capability = capability.copy(
                    userClassAvailable = false,
                    twoArgAvailable = false,
                    threeArgAvailable = false,
                    lastOutcome = "class_missing"
                )
                logCapabilityMissing(null, AppKey.XSPACE_USER_ID, Reflection(null))
                return Reflection(null)
            }

            val allMethods = loadedClasses.flatMap { clazz ->
                runCatching {
                    clazz.methods.toList() + clazz.declaredMethods.toList()
                }.getOrDefault(emptyList())
            }.distinctBy { it.toGenericString() }
            val signatures = allMethods
                .filter { it.name == METHOD_NAME }
                .joinToString(";") { signatureOf(it) }
            val candidates = selectCandidates(allMethods)
            val reflected = Reflection(userClass, candidates, signatures)
            reflection = reflected
            capability = capability.copy(
                userClassAvailable = true,
                twoArgAvailable = candidates.any { it.kind == IconMethodKind.TWO_ARG },
                threeArgAvailable = candidates.any {
                    it.kind == IconMethodKind.THREE_ARG_UID || it.kind == IconMethodKind.THREE_ARG_USERHANDLE
                },
                discoveredMethods = signatures.take(600)
            )
            HLog.i(
                TAG,
                "XSpaceUserHandle probe: classes=${loadedClasses.size} methods=[$signatures] " +
                    "candidates=${candidates.size}"
            )
            if (candidates.isEmpty()) {
                val allDeclared = loadedClasses.flatMap { clazz ->
                    runCatching { clazz.declaredMethods.toList() }.getOrDefault(emptyList())
                }.distinctBy { it.toGenericString() }
                HLog.i(
                    TAG,
                    "XSpaceUserHandle all declared methods (${allDeclared.size}): [" +
                        allDeclared.joinToString(";") { signatureOf(it) }.take(1500) + "]"
                )
                logCapabilityMissing(null, AppKey.XSPACE_USER_ID, reflected)
            }
            return reflected
        }
    }

    private fun signatureOf(method: Method): String {
        val mods = method.modifiers
        val kind = java.lang.reflect.Modifier.isStatic(mods).let { if (it) "static" else "inst" }
        val vis = when {
            java.lang.reflect.Modifier.isPublic(mods) -> "public"
            java.lang.reflect.Modifier.isProtected(mods) -> "protected"
            java.lang.reflect.Modifier.isPrivate(mods) -> "private"
            else -> "package"
        }
        val params = method.parameterTypes.joinToString(",") { it.simpleName }
        return "$vis $kind ${method.name}($params):${method.returnType.simpleName}"
    }

    /**
     * 纯选择逻辑（JVM 可测）：只看方法名/参数形状/返回类型。
     * 优先级 TWO_ARG > THREE_ARG_UID > THREE_ARG_USERHANDLE > GENERIC。
     */
    internal fun selectCandidates(methods: Collection<Method>): List<Candidate> {
        val usable = methods.mapNotNull { method ->
            val kind = kindOf(method) ?: return@mapNotNull null
            // 静态方法 receiver=null 是合法值（直接 invoke）；实例方法造不出实例才跳过，
            // 两者不能共用一个 null 信号（2026-12-18 单测实锤的假阴性）。
            val receiver: Any? = if (java.lang.reflect.Modifier.isStatic(method.modifiers)) {
                null
            } else {
                newInstanceOrNull(method) ?: return@mapNotNull null
            }
            runCatching { method.isAccessible = true }
            Candidate(method, kind, receiver)
        }
        return usable.sortedBy { it.kind.priority }
    }

    internal fun kindOf(method: Method): IconMethodKind? {
        if (method.name != METHOD_NAME) return null
        if (!Drawable::class.java.isAssignableFrom(method.returnType)) return null
        val params = method.parameterTypes
        val supported = setOf(
            Context::class.java, Drawable::class.java, Int::class.javaPrimitiveType,
            UserHandle::class.java, String::class.java, ApplicationInfo::class.java
        )
        if (params.any { it !in supported }) return null
        return when {
            params.size == 2 && params[0] == Context::class.java && params[1] == Drawable::class.java ->
                IconMethodKind.TWO_ARG
            params.size == 3 && params[0] == Context::class.java && params[1] == Drawable::class.java &&
                params[2] == Int::class.javaPrimitiveType ->
                IconMethodKind.THREE_ARG_UID
            params.size == 3 && params[0] == Context::class.java && params[1] == Drawable::class.java &&
                params[2] == UserHandle::class.java ->
                IconMethodKind.THREE_ARG_USERHANDLE
            else -> IconMethodKind.GENERIC
        }
    }

    private fun newInstanceOrNull(method: Method): Any? {
        val constructor = runCatching { method.declaringClass.getDeclaredConstructor() }.getOrNull() ?: return null
        runCatching { constructor.isAccessible = true }
        return runCatching { constructor.newInstance() }.getOrNull()
    }

    private fun buildArgs(
        kind: IconMethodKind,
        method: Method,
        context: Context,
        original: Drawable,
        packageName: String,
        uid: () -> Int?,
        userHandle: () -> UserHandle?
    ): Array<Any?>? {
        val params = method.parameterTypes
        val args = arrayOfNulls<Any>(params.size)
        for ((index, type) in params.withIndex()) {
            args[index] = when (type) {
                Context::class.java -> context
                Drawable::class.java -> original
                Int::class.javaPrimitiveType -> uid() ?: return null
                Int::class.javaObjectType -> uid() ?: return null
                UserHandle::class.java -> if (kind == IconMethodKind.THREE_ARG_USERHANDLE || type == UserHandle::class.java) {
                    userHandle() ?: return null
                } else {
                    return null
                }
                String::class.java -> packageName
                ApplicationInfo::class.java -> runCatching {
                    context.packageManager.getApplicationInfo(packageName, 0)
                }.getOrNull() ?: return null
                else -> return null
            }
        }
        return args
    }

    private fun userHandleOf(userId: Int): UserHandle {
        runCatching {
            return UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, userId) as UserHandle
        }
        val constructor = UserHandle::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
        runCatching { constructor.isAccessible = true }
        return constructor.newInstance(userId)
    }

    private fun markOfficial(key: AppKey, outcome: String) {
        degradedKeys.remove(key)
        if (!successLogged) {
            successLogged = true
            HLog.i(TAG, "ROM XSpace icon ready: class=$CLASS_NAME method=$outcome")
        }
        record(key, outcome)
    }

    private fun logCapabilityMissing(packageName: String?, userId: Int, reflected: Reflection) {
        if (failureLogged) return
        failureLogged = true
        HLog.w(
            TAG,
            "XSpace icon capability missing/degraded: class=$CLASS_NAME " +
                "userClass=${reflected.userClass != null} " +
                "twoArg=${reflected.candidates.any { it.kind == IconMethodKind.TWO_ARG }} " +
                "threeArg=${reflected.candidates.any { it.kind != IconMethodKind.TWO_ARG }} " +
                "methods=[${reflected.signatures.take(300)}] pkg=${packageName ?: "-"} user=$userId " +
                "fallback=original_icon"
        )
    }

    private fun record(key: AppKey, outcome: String) {
        capability = capability.copy(
            lastOutcome = outcome,
            lastPackageName = key.packageName,
            lastUserId = key.userId,
            degradedKeyCount = degradedKeys.size
        )
    }
}
