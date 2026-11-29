package com.vanillapay.monitor.parse

private val titles = setOf("支付宝", "支付宝收款", "收钱到账", "收款到账", "收款通知", "支付宝通知")
private val successful = Regex("""^(?:你已成功收款|您已成功收款|支付宝成功收款)\s*[¥￥]?$MONEY\s*元(?=\s|[，。！(（]|$)""")
private val personal = Regex("""^个人收款码到账\s*[¥￥]$MONEY(?:\s*元)?(?=\s|[，。！(（]|$)""")
private val receiptTitle = Regex("""你已成功收款${MONEY}元(?:[ \t\u00A0\u3000]*(?:（[^（）()\v]+）|\([^（）()\v]+\)))?""")
private const val balanceConfirmation = "已转入余额"

internal fun alipay(title: String, body: String) =
    if (title in titles) startsWithReceipt(body, successful, personal) else null

internal fun alipayTitleAmount(title: String, body: String): MatchResult? {
    if (!body.startsWith(balanceConfirmation)) return null
    val boundary = body.getOrNull(balanceConfirmation.length)
    if (boundary != null && boundary !in " \t\u00A0\u3000\r\n") return null
    return receiptTitle.matchEntire(title)
}
