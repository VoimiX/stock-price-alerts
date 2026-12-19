package tickerping.notification

import tickerping.market.Market

private val rankingTicker = Regex("""(?m)^(?:([A-Z]+):)?([A-Z][A-Z0-9.-]*)(?: +[+-]\d+,\d+%| · (?:RSI )?(\d+,\d)(?: · \d\d\.\d\d \d\d:\d\d)?)$""")

private fun rankingEntities(text: String): List<Map<String, Any>> = buildList {
    for (match in rankingTicker.findAll(text)) {
        val ticker = match.groups[2] ?: continue
        val prefix = match.groups[1]?.value ?: Market.MOEX.name
        val market = Market.fromSymbol("$prefix:${ticker.value}") ?: continue
        add(mapOf("type" to "text_link", "offset" to ticker.range.first,
            "length" to ticker.value.length, "url" to market.chartUrl(ticker.value)))
        val rsi = match.groups[3] ?: continue
        val value = rsi.value.replace(',', '.').toDouble()
        if (value < 20 || value > 80) {
            add(mapOf("type" to "bold", "offset" to rsi.range.first, "length" to rsi.value.length))
        }
    }
    if (text.startsWith("RSI(14) · MOEX")) {
        for (heading in Regex("""(?m)^(?:RSI\(14\)|🟢|🔴).+$""").findAll(text)) {
            add(mapOf("type" to "bold", "offset" to heading.range.first, "length" to heading.value.length))
        }
    }
}

internal data class OutgoingMessage(
    val body: String,
    val market: String?,
    val ticker: String?,
    val company: String?,
    val chatId: String?,
    val replyMarkup: com.fasterxml.jackson.databind.JsonNode? = null,
    val photo: ByteArray? = null
) {
    fun telegramPayload(adminChat: String): Map<String, Any> {
        val chat = chatId ?: adminChat
        if (replyMarkup != null && chat == adminChat) {
            return mapOf("chat_id" to chat, "text" to body, "reply_markup" to replyMarkup,
                "link_preview_options" to mapOf("is_disabled" to true))
        }
        if (ticker == null || market == null) {
            val entities = rankingEntities(body)
            if (entities.isEmpty()) return mapOf("chat_id" to chat, "text" to body)
            return mapOf("chat_id" to chat, "text" to body, "entities" to entities,
                "link_preview_options" to mapOf("is_disabled" to true))
        }
        val title = if (company.isNullOrBlank()) ticker else "$ticker · $company"
        val text = "$title\n$body"
        val chart = Market.valueOf(market).chartUrl(ticker)
        val entities = buildList {
            add(mapOf("type" to "bold", "offset" to 0, "length" to title.length))
            add(mapOf("type" to "text_link", "offset" to 0, "length" to ticker.length, "url" to chart))
            val percent = body.substringBefore(" за ").substringAfter(' ')
            if (percent.endsWith('%')) {
                add(mapOf("type" to "bold", "offset" to text.indexOf(percent, title.length), "length" to percent.length))
            }
        }
        return mapOf("chat_id" to chat, "text" to text, "entities" to entities,
            "link_preview_options" to mapOf("is_disabled" to true))
    }
}
