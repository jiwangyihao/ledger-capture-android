package top.jwyihao.ledgercapture.notification

import com.google.gson.JsonObject

/** The only notification-derived fields allowed in the payment outbox. */
internal data class PaymentNotice(
    val packageName: String,
    val occurredAtMs: Long,
    val direction: Direction,
    val amountMinor: Long,
    val merchant: String?,
    val transactionId: String?,
) {
    enum class Direction(val wireValue: String) {
        EXPENSE("expense"), INCOME("income"), REFUND("refund"), PENDING("pending"), UNVERIFIED("unverified"),
    }

    fun payload(): String = JsonObject().apply {
        addProperty("direction", direction.wireValue)
        addProperty("amount_minor", amountMinor)
        addProperty("currency", "CNY")
        addProperty("occurred_at_ms", occurredAtMs)
        merchant?.let { addProperty("merchant", it) }
        transactionId?.let { addProperty("transaction_id", it) }
    }.toString()
}

internal object PaymentNoticeParser {
    const val WECHAT = "com.tencent.mm"
    const val ALIPAY = "com.eg.android.AlipayGphone"

    // Currency markers are mandatory and at most nine integer digits are accepted.
    private const val AMOUNT = "([0-9]{1,9}(?:\\.[0-9]{1,2})?)"
    private const val YUAN = "(?:[￥¥] *$AMOUNT(?: *元)?|$AMOUNT *元)"
    private const val MERCHANT = "([^\\r\\n：:￥¥，。；;<>]{1,64}?)"
    private val merchantField = Regex("(?:商户|收款方)[：:] *$MERCHANT")
    private val transactionIdField = Regex("(?:交易单号|交易号)[：:] *([A-Za-z0-9][A-Za-z0-9_.:/-]{0,127})")
    private val expense = Regex("(?:付款成功|支付成功|已支付)[：:]? *$YUAN[。]?")
    private val alipayExpense = Regex("(?:你|您)有一笔 *$AMOUNT *元的支出[，,]点此查看详情[。]?")
    private val alipayNamedExpense = Regex("付款成功[：:]? *[￥¥] *$AMOUNT +$MERCHANT")
    private val wechatExpense = Regex("向 *+(?!你|您)$MERCHANT *付款 *$YUAN[。]?")
    private val income = Regex("(?:成功收款|收款成功|已收款|向 *你 *付款|向 *您 *付款)[：:]? *$YUAN[。]?")
    private val refund = Regex("(?:收到退款|退款成功|退款到账)[：:]? *$YUAN[。]?")
    private val pending = Regex("(?:待支付|待付款|应付金额)[：:]? *$YUAN[。]?")
    private val unverifiedAmount = Regex("(?:交易金额|实付金额|付款金额|支付金额|收款金额|退款金额)[：:] *$YUAN[。]?")
    private val plainAmount = Regex(YUAN)
    private val allowedTitles = mapOf(
        WECHAT to setOf("微信支付", "付款成功", "支付成功", "收款成功", "退款成功", "待支付", "交易通知"),
        ALIPAY to setOf("支付宝", "支付宝支付", "付款成功", "支付成功", "成功收款", "收款成功", "退款成功", "待付款", "交易通知", "资金变动提醒"),
    )
    private val titleDirection = mapOf(
        "付款成功" to PaymentNotice.Direction.EXPENSE,
        "支付成功" to PaymentNotice.Direction.EXPENSE,
        "成功收款" to PaymentNotice.Direction.INCOME,
        "收款成功" to PaymentNotice.Direction.INCOME,
        "退款成功" to PaymentNotice.Direction.REFUND,
        "待支付" to PaymentNotice.Direction.PENDING,
        "待付款" to PaymentNotice.Direction.PENDING,
    )

    fun parse(packageName: String, title: String, text: String, postedAtMs: Long): PaymentNotice? {
        val trimmedTitle = title.trim()
        if (postedAtMs <= 0 || trimmedTitle !in allowedTitles[packageName].orEmpty() || text.length !in 1..512) return null
        val lines = text.lines().map(String::trim).filter(String::isNotEmpty)
        val first = lines.firstOrNull() ?: return null
        val titleHint = titleDirection[trimmedTitle]
        val wechat = if (packageName == WECHAT) wechatExpense.matchEntire(first) else null
        val alipay = if (packageName == ALIPAY) alipayExpense.matchEntire(first) else null
        val alipayNamed = if (packageName == ALIPAY && titleHint == PaymentNotice.Direction.EXPENSE) {
            alipayNamedExpense.matchEntire(first)
        } else {
            null
        }
        val exp = expense.matchEntire(first)
        val inc = income.matchEntire(first)
        val refunded = refund.matchEntire(first)
        val waiting = pending.matchEntire(first)
        val uncertain = unverifiedAmount.matchEntire(first)
        val (direction, amount) = when {
            wechat != null -> PaymentNotice.Direction.EXPENSE to wechat.amountFrom(2)
            alipay != null -> PaymentNotice.Direction.EXPENSE to alipay.groupValues[1]
            alipayNamed != null -> PaymentNotice.Direction.EXPENSE to alipayNamed.groupValues[1]
            exp != null -> PaymentNotice.Direction.EXPENSE to exp.amountFrom()
            inc != null -> PaymentNotice.Direction.INCOME to inc.amountFrom()
            refunded != null -> PaymentNotice.Direction.REFUND to refunded.amountFrom()
            waiting != null -> PaymentNotice.Direction.PENDING to waiting.amountFrom()
            uncertain != null -> PaymentNotice.Direction.UNVERIFIED to uncertain.amountFrom()
            titleHint != null -> {
                val plain = plainAmount.matchEntire(first) ?: return null
                titleHint to plain.amountFrom()
            }
            else -> return null
        }
        if (titleHint != null && titleHint != direction) return null
        val amountMinor = amount.toBigDecimal().movePointRight(2).longValueExact().takeIf { it > 0 } ?: return null
        val namedMerchant = wechat?.groupValues?.get(1) ?: alipayNamed?.groupValues?.get(2)
        var merchant = namedMerchant?.let { cleanMerchant(it) ?: return null }
        var transactionId: String? = null
        for (line in lines.drop(1)) {
            val merchantMatch = merchantField.matchEntire(line)
            val idMatch = transactionIdField.matchEntire(line)
            when {
                merchantMatch != null && merchant == null -> merchant = cleanMerchant(merchantMatch.groupValues[1]) ?: return null
                idMatch != null && transactionId == null -> transactionId = idMatch.groupValues[1]
                else -> return null
            }
        }
        return PaymentNotice(packageName, postedAtMs, direction, amountMinor, merchant, transactionId)
    }

    private fun MatchResult.amountFrom(group: Int = 1): String = groupValues[group].ifEmpty { groupValues[group + 1] }

    private fun cleanMerchant(value: String): String? = value.trim().takeIf {
        it.isNotEmpty() && it.length <= 64 && it.none { ch -> ch.isISOControl() || Character.getType(ch) == Character.FORMAT.toInt() }
    }
}
