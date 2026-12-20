package com.lsp.hypersidebar.util

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.UserHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * XSpaceIconResolver 候选选择纯逻辑：真实签名未知时按参数形状自适应，
 * 优先级 TWO_ARG > THREE_ARG_UID > THREE_ARG_USERHANDLE > GENERIC。
 */
class XSpaceIconResolverSelectionTest {

    class TwoArgHandle {
        companion object {
            @JvmStatic
            fun getXSpaceIcon(context: Context, drawable: Drawable): Drawable? = null
        }
    }

    class ThreeUidHandle {
        companion object {
            @JvmStatic
            fun getXSpaceIcon(context: Context, drawable: Drawable, uid: Int): Drawable? = null
        }
    }

    class ThreeUserHandleHandle {
        companion object {
            @JvmStatic
            fun getXSpaceIcon(context: Context, drawable: Drawable, user: UserHandle): Drawable? = null
        }
    }

    class InstanceHandle {
        fun getXSpaceIcon(context: Context, drawable: Drawable): Drawable? = null
    }

    class WrongReturnHandle {
        companion object {
            @JvmStatic
            fun getXSpaceIcon(context: Context, drawable: Drawable): String = ""
        }
    }

    private fun methodsOf(vararg classes: Class<*>) =
        classes.flatMap { it.methods.toList() + it.declaredMethods.toList() }.distinctBy { it.toGenericString() }

    @Test
    fun priorityIsTwoArgThenUidThenUserHandle() {
        val candidates = XSpaceIconResolver.selectCandidates(
            methodsOf(TwoArgHandle::class.java, ThreeUidHandle::class.java, ThreeUserHandleHandle::class.java)
        )
        assertEquals(
            listOf(
                XSpaceIconResolver.IconMethodKind.TWO_ARG,
                XSpaceIconResolver.IconMethodKind.THREE_ARG_UID,
                XSpaceIconResolver.IconMethodKind.THREE_ARG_USERHANDLE
            ),
            candidates.map { it.kind }
        )
    }

    @Test
    fun instanceMethodGetsReceiverAndWrongReturnIsExcluded() {
        val candidates = XSpaceIconResolver.selectCandidates(
            methodsOf(InstanceHandle::class.java, WrongReturnHandle::class.java)
        )
        assertEquals(1, candidates.size)
        assertEquals(XSpaceIconResolver.IconMethodKind.TWO_ARG, candidates.single().kind)
        assertTrue(candidates.single().receiver is InstanceHandle)
    }

    @Test
    fun unrelatedMethodsYieldNoCandidates() {
        val candidates = XSpaceIconResolver.selectCandidates(String::class.java.methods.toList())
        assertTrue(candidates.isEmpty())
    }
}
