package top.jwyihao.ledgercapture.capture

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest
import top.jwyihao.ledgercapture.crypto.WireEnvelopeCrypto

/** Local capture boundary only; business classification remains on the server. */
object OrderPagePolicy {
    private val packages = setOf(
        "com.taobao.taobao", "com.tmall.wireless", "com.jingdong.app.mall",
        "com.sankuai.meituan", "com.sankuai.meituan.takeoutnew", "me.ele",
        "com.xunmeng.pinduoduo", "com.ss.android.ugc.aweme", "com.xingin.xhs",
        "com.wudaokou.hippo", "com.sdu.didi.psnger", "com.didi.passenger",
        "com.MobileTicket",
    )
    private val successWords = listOf("支付成功", "付款成功", "交易成功", "购票成功", "预订成功")
    private val detailWords = listOf("订单详情", "订单信息", "订单编号", "订单号码", "订单号", "已完成订单", "车票详情", "行程详情")
    private val checkoutWords = listOf("确认订单", "提交订单", "去支付", "立即支付", "确认支付", "确认付款", "结算", "收银台", "待付款", "待支付")
    private val amount = Regex("(?:[¥￥]\\s*\\d[\\d,]*(?:\\.\\d{1,2})?|\\d[\\d,]*(?:\\.\\d{1,2})?\\s*元)")
    private val numericAmount = Regex("\\d[\\d,]*(?:\\.\\d{1,2})?")

    data class OrderContent(val hash: String, val payload: String, val pageKind: String)

    fun isSupportedPackage(packageName: String): Boolean = packageName in packages

    fun analyze(tree: UiTreeSerializer.SerializedUiTree): OrderContent? {
        if (!isSupportedPackage(tree.appPackage)) return null
        val payload = JsonParser.parseString(tree.json).asJsonObject
        require(payload.get("package_name")?.asString == tree.appPackage) { "tree_package_mismatch" }
        val amounts = JsonArray()
        val numericFragments = JsonArray()
        var hasCurrencyLabel = false
        val canonical = MessageDigest.getInstance("SHA-256")
        fun hashField(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            canonical.update(byteArrayOf((bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(), (bytes.size ushr 8).toByte(), bytes.size.toByte()))
            canonical.update(bytes)
        }
        hashField(tree.appPackage)
        var pageKind: String? = null
        fun inspectText(text: String) {
            if (text.isBlank()) return
            if (text == "¥" || text == "￥") hasCurrencyLabel = true
            if (numericAmount.matches(text)) numericFragments.add(text)
            if (amount.containsMatchIn(text)) amounts.add(text)
            if (successWords.any(text::contains)) pageKind = "payment_success"
            else if (pageKind != "payment_success" && detailWords.any(text::contains)) pageKind = "order_detail"
            else if (pageKind == null && checkoutWords.any(text::contains)) pageKind = "checkout"
        }
        fun walk(value: JsonElement, inheritedPackage: String, depth: Int) {
            require(depth <= 64) { "tree_depth_limit" }
            val node = value.asJsonObject
            val pkg = node.get("pkg")?.asString?.ifBlank { inheritedPackage } ?: inheritedPackage
            if (pkg != tree.appPackage) return
            // Deliberately ignore bounds, focus, node counters and the system clock in the hash.
            // The complete original text tree is retained in payload for server-side parsing.
            val text = node.get("text")?.asString.orEmpty()
            val desc = node.get("desc")?.asString.orEmpty()
            if (text.isNotBlank() || desc.isNotBlank()) {
                hashField(node.get("res_id")?.asString.orEmpty())
                hashField(text)
                hashField(desc)
                inspectText(text)
                inspectText(desc)
            }
            node.getAsJsonArray("children")?.forEach { walk(it, pkg, depth + 1) }
        }
        walk(requireNotNull(payload.get("root")), tree.appPackage, 0)
        val kind = pageKind ?: return null
        if (amounts.size() == 0 && hasCurrencyLabel) amounts.addAll(numericFragments)
        if (amounts.size() == 0) return null
        val hash = WireEnvelopeCrypto.bytesToHex(canonical.digest())
        payload.add("order_context", JsonObject().apply {
            addProperty("page_kind", kind)
            addProperty("content_sha256", hash)
            add("amount_texts", amounts)
        })
        return OrderContent(hash, payload.toString(), kind)
    }
}
