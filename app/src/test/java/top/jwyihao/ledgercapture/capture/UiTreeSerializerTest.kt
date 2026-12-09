package top.jwyihao.ledgercapture.capture

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreeSerializerTest {

    @Test
    fun parsesUiAutomatorDumpXmlWithTrailingBanner() {
        val sampleDump = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.taobao.taobao" content-desc="" clickable="false" bounds="[0,0][1080,2400]">
                <node index="0" text="订单详情" resource-id="com.taobao.taobao:id/title" class="android.widget.TextView" package="com.taobao.taobao" content-desc="" clickable="false" bounds="[40,120][300,190]" />
                <node index="1" text="实付款 ¥128.50" resource-id="com.taobao.taobao:id/price" class="android.widget.TextView" package="com.taobao.taobao" content-desc="实付款" clickable="true" bounds="[40,300][500,380]" />
              </node>
            </hierarchy>
            UI hierchary dumped to: /dev/tty
        """.trimIndent()

        val result = UiTreeSerializer.fromUiAutomatorXml(sampleDump)
        assertEquals("com.taobao.taobao", result.appPackage)
        assertEquals(4, result.nodeCount)
        assertTrue(result.json.contains("实付款 ¥128.50"))

        val parsed = JsonParser.parseString(result.json).asJsonObject
        assertEquals("uiautomator_xml_tree_v1", parsed.get("format").asString)
        assertEquals("com.taobao.taobao", parsed.get("package_name").asString)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDeepTreesInsteadOfSilentlyTruncatingOrderItems() {
        val xml = "<hierarchy>" + "<node package='com.taobao.taobao'>".repeat(50) +
            "<node text='实付款 ¥128.50'/>" + "</node>".repeat(50) + "</hierarchy>"
        UiTreeSerializer.fromUiAutomatorXml(xml)
    }
}
