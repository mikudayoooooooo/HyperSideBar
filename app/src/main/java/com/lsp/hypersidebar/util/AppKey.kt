package com.lsp.hypersidebar.util

/**
 * 应用实例身份。磁盘/IPC 使用 [wire]；包名始终保持真包名，不把 user 后缀带进 PM。
 *
 * user 0 沿用旧裸包名格式；双开显式写成 `pkg,,user999`，避免与 ROM 的数字 uid 混淆。
 */
data class AppKey(
    val packageName: String,
    val userId: Int
) {
    val wire: String
        get() = if (userId == MAIN_USER_ID) packageName else "$packageName,,user$userId"

    companion object {
        const val CURRENT_USER_ID = 0
        const val MAIN_USER_ID = CURRENT_USER_ID
        const val XSPACE_USER_ID = 999

        /** 本期只支持主实例和 XSpace 双开实例。 */
        val SUPPORTED_USER_IDS: Set<Int> = setOf(MAIN_USER_ID, XSPACE_USER_ID)

        private const val PACKAGE_PATTERN = "[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*"
        private val PACKAGE_RE = Regex(PACKAGE_PATTERN)
        private val WIRE_RE = Regex("($PACKAGE_PATTERN),,user(0|$XSPACE_USER_ID)")
        private val ROM_RE = Regex("($PACKAGE_PATTERN),,([0-9]+)")

        /**
         * 解析模块 wire key。非法输入原样回退为 user 0，保证坏配置仍可显示。
         * `pkg,,user0` 会规范化为 `pkg`；`pkg,,999` 不会被视为双开 user 999。
         */
        fun parse(raw: String?): AppKey {
            val value = raw.orEmpty()
            if (PACKAGE_RE.matches(value)) return AppKey(value, MAIN_USER_ID)
            val match = WIRE_RE.matchEntire(value) ?: return AppKey(value, MAIN_USER_ID)
            val packageName = match.groupValues[1]
            val userId = match.groupValues[2].toInt()
            return AppKey(packageName, if (userId == MAIN_USER_ID) MAIN_USER_ID else userId)
        }

        /** 只接受规范格式：裸包名或 `pkg,,user999`。 */
        fun isValid(raw: String?): Boolean {
            val value = raw ?: return false
            return PACKAGE_RE.matches(value) ||
                (WIRE_RE.matches(value) && !value.endsWith(",user0"))
        }

        fun format(key: AppKey): String = key.wire

        fun format(packageName: String, userId: Int): String = AppKey(packageName, userId).wire

        /** 规范化 wire 文本；非法文本原样返回。 */
        fun normalize(raw: String?): String = parse(raw).wire

        fun isSupported(userId: Int): Boolean = userId in SUPPORTED_USER_IDS

        fun isSupported(key: AppKey): Boolean = isSupported(key.userId)

        /**
         * ROM 配置格式独立解析：第二段始终是数字 uid，除以 100000 得到 userId。
         * 例如 `pkg,,99900000` → user 999，`pkg,,999` → user 0；不解析 `,,user999`。
         */
        fun parseRomKey(raw: String?): AppKey {
            val value = raw.orEmpty()
            if (PACKAGE_RE.matches(value)) return AppKey(value, MAIN_USER_ID)
            val match = ROM_RE.matchEntire(value) ?: return AppKey(value, MAIN_USER_ID)
            val uid = match.groupValues[2].toIntOrNull() ?: return AppKey(value, MAIN_USER_ID)
            val userId = uid / ANDROID_UID_USER_OFFSET
            if (!isSupported(userId)) return AppKey(value, MAIN_USER_ID)
            return AppKey(match.groupValues[1], userId)
        }

        private const val ANDROID_UID_USER_OFFSET = 100000
    }
}
