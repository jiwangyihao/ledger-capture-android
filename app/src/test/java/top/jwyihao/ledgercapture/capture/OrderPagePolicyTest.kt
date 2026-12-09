package top.jwyihao.ledgercapture.capture

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class OrderPagePolicyTest {
    private fun tree(pkg: String = "com.taobao.taobao", title: String = "订单详情", number: String = "A123", price: String = "实付款 ¥128.50", bounds: String = "[0,0][100,100]"): UiTreeSerializer.SerializedUiTree {
        val children = JsonArray()
        for (text in listOf(title, "商品：洗衣液 2 瓶", "订单号 $number", price)) children.add(JsonObject().apply {
            addProperty("pkg", pkg)
            addProperty("text", text)
            addProperty("bounds", bounds)
        })
        return UiTreeSerializer.SerializedUiTree(pkg, JsonObject().apply {
            addProperty("package_name", pkg)
            add("root", JsonObject().apply { addProperty("pkg", pkg); add("children", children) })
        }.toString(), 5)
    }

    @Test fun recognizesAllRequestedShoppingAppsAndThreeOrderPageKinds() {
        for (pkg in listOf("com.taobao.taobao", "com.tmall.wireless", "com.jingdong.app.mall", "com.sankuai.meituan", "com.sankuai.meituan.takeoutnew", "me.ele", "com.xunmeng.pinduoduo", "com.ss.android.ugc.aweme", "com.xingin.xhs", "com.wudaokou.hippo", "com.sdu.didi.psnger", "com.MobileTicket")) {
            for ((title, kind) in listOf("结算" to "checkout", "支付成功" to "payment_success", "订单详情" to "order_detail")) {
                val original = tree(pkg, title, number = "")
                val json = JsonParser.parseString(original.json).asJsonObject
                json.getAsJsonObject("root").getAsJsonArray("children").remove(2)
                val parsed = OrderPagePolicy.analyze(original.copy(json = json.toString()))!!
                assertEquals("$pkg $title", kind, parsed.pageKind)
                val payload = JsonParser.parseString(parsed.payload).asJsonObject
                assertTrue(payload.toString().contains("洗衣液 2 瓶"))
                assertEquals("实付款 ¥128.50", payload.getAsJsonObject("order_context").getAsJsonArray("amount_texts")[0].asString)
            }
        }
    }

    @Test fun excludesUnrelatedAppsAndPagesWithoutAmount() {
        assertNull(OrderPagePolicy.analyze(tree(pkg = "com.example.chat")))
        assertNull(OrderPagePolicy.analyze(tree(title = "猜你喜欢", price = "128.50积分")))
        val input = tree(title = "猜你喜欢")
        val json = JsonParser.parseString(input.json).asJsonObject
        json.getAsJsonObject("root").getAsJsonArray("children").remove(2)
        assertNull(OrderPagePolicy.analyze(input.copy(json = json.toString())))
    }

    @Test fun contentHashIgnoresLayoutButSeparatesDifferentOrders() {
        val first = OrderPagePolicy.analyze(tree())!!
        val shifted = OrderPagePolicy.analyze(tree(bounds = "[5,7][105,107]"))!!
        assertEquals(first.hash, shifted.hash)
        assertNotEquals(first.hash, OrderPagePolicy.analyze(tree(number = "A124"))!!.hash)
        assertNotEquals(first.hash, OrderPagePolicy.analyze(tree(price = "实付款 ¥129.50"))!!.hash)
    }

    @Test fun foreignOverlayTextDoesNotTriggerCapture() {
        val original = tree(title = "猜你喜欢", price = "促销")
        val json = JsonParser.parseString(original.json).asJsonObject
        val children = json.getAsJsonObject("root").getAsJsonArray("children")
        children.remove(2)
        children.add(JsonObject().apply { addProperty("pkg", "com.android.systemui"); addProperty("text", "支付成功 ¥200") })
        assertNull(OrderPagePolicy.analyze(original.copy(json = json.toString())))
    }

    @Test fun retainsPricesSplitAcrossCurrencyAndNumberNodes() {
        val original = tree()
        val json = JsonParser.parseString(original.json).asJsonObject
        val children = json.getAsJsonObject("root").getAsJsonArray("children")
        children.remove(3)
        children.add(JsonObject().apply { addProperty("text", "¥") })
        children.add(JsonObject().apply { addProperty("text", "128.50") })
        val result = OrderPagePolicy.analyze(original.copy(json = json.toString()))!!
        val amounts = JsonParser.parseString(result.payload).asJsonObject.getAsJsonObject("order_context").getAsJsonArray("amount_texts")
        assertEquals("128.50", amounts.single().asString)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMismatchedTreePackage() {
        val original = tree()
        OrderPagePolicy.analyze(original.copy(json = original.json.replace("\"package_name\":\"com.taobao.taobao\"", "\"package_name\":\"com.example.chat\"")))
    }
}
