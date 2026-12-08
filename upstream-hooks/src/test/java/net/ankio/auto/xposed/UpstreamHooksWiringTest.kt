package net.ankio.auto.xposed

import net.ankio.auto.xposed.core.utils.AnalysisUtils
import org.ezbook.server.constant.DataType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamHooksWiringTest {

    @Test
    fun xposedModuleRegistersExpectedCoreScopes() {
        val manifests = XposedModule.get()
        val packages = manifests.map { it.packageName }.toSet()

        assertTrue("android" in packages)
        assertTrue("com.android.phone" in packages)
        assertTrue("com.tencent.mm" in packages)
        assertTrue("com.eg.android.AlipayGphone" in packages)
        assertTrue("top.jwyihao.ledgercapture" in packages)
        assertFalse(XposedModule.active())
    }

    @Test
    fun analysisUtilsMapsSourcesLosslessly() {
        assertEquals("sms", AnalysisUtils.resolveSource("com.android.phone", DataType.DATA))
        assertEquals("notification", AnalysisUtils.resolveSource("cmb.pb", DataType.NOTICE))
        assertEquals("auto_hook", AnalysisUtils.resolveSource("com.tencent.mm", DataType.DATA))
        assertEquals("auto_hook", AnalysisUtils.resolveSource("com.eg.android.AlipayGphone", DataType.DATA))
    }
}
