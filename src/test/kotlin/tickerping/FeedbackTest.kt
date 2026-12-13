package tickerping

import kotlin.test.*
import tickerping.http.ApiFailure
import tickerping.http.json
import tickerping.notification.deliverNext
import tickerping.persistence.change
import tickerping.persistence.transaction
import tickerping.telegram.handleFeedbackButton
import tickerping.telegram.handleMessage

class FeedbackTest : PostgresTest() {
    private val admin = 5000000001L
    private val user = 6000000002L
    private val other = user + 1

    private fun send(chat: Long, text: String) {
        val message = json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(mapOf(
            "chat" to mapOf("type" to "private", "id" to chat),
            "from" to mapOf("id" to chat), "text" to text))
        transaction { handleMessage(message, admin) }
    }

    private fun next(chat: Long, fragment: String): String {
        var body: String? = null
        deliverNext {
            assertEquals(chat.toString(), it.telegramPayload(admin.toString())["chat_id"])
            assertContains(it.body, fragment)
            body = it.body
        }
        return assertNotNull(body)
    }

    private fun open(): String {
        send(user, "/feedback Очень полезно")
        val id = next(admin, "Очень полезно").substringAfter("#").substringBefore("\n")
        next(user, "Отзыв #$id")
        return id
    }

    @Test
    fun onlyAdminCanReadAndReply() {
        val id = open()
        for (command in listOf("/inbox", "/reply $id", "/reply $id Подмена")) {
            send(other, command)
            val help = next(other, "/feedback")
            assertFalse("полезно" in help || "/inbox" in help)
        }
        send(admin, "/inbox")
        next(admin, "#$id")
        send(admin, "/reply $id")
        next(admin, "Очень полезно")
        send(admin, "Спасибо за отзыв")
        next(user, "Спасибо за отзыв")
        next(admin, "поставлен в очередь")
        next(admin, "Telegram принял")
        send(admin, "/inbox")
        next(admin, "Неотвеченных обращений нет")
        send(admin, "/reply $id Повтор")
        next(admin, "уже закрыто")
    }

    @Test
    fun promptsArePrivateAndCancellable() {
        send(user, "/feedback")
        next(user, "/cancel")
        send(other, "Чужой текст")
        next(other, "Привет! Я TickerPing")
        assertTrue(messages().isEmpty())
        send(user, "/cancel")
        next(user, "отменён")
        send(user, "Не отправлять")
        assertTrue(messages().isEmpty())
        send(user, "/feedback")
        next(user, "/cancel")
        transaction { change("update feedback_drafts set expires_at=now()") }
        send(user, "Просрочено")
        assertTrue(messages().isEmpty())
        send(user, "/feedback")
        next(user, "/cancel")
        send(user, "а".repeat(3501))
        next(user, "3500")
        send(user, "Мой отзыв")
        next(admin, "Мой отзыв")
        next(user, "Спасибо")
    }

    @Test
    fun permanentFailureReopensTicketAndAllowsAnotherAnswer() {
        val id = open()
        send(admin, "/reply $id Ответ")
        deliverNext { throw ApiFailure(403, null) }
        next(admin, "поставлен в очередь")
        next(admin, "не доставлен")
        send(admin, "/inbox")
        assertFalse("отправляется" in next(admin, "#$id"))
        send(admin, "/reply $id Второй ответ")
        next(user, "Второй ответ")
    }

    @Test
    fun temporaryFailurePreservesRecipientAndPreventsDuplicates() {
        val id = open()
        send(admin, "/reply $id Ответ")
        deliverNext { throw ApiFailure(503, null) }
        send(admin, "/reply $id Дубль")
        send(admin, "/inbox")
        next(admin, "поставлен в очередь")
        next(admin, "уже отправляется")
        next(admin, "· отправляется")
        transaction { change("update message_delivery set next_attempt_at=now()") }
        next(user, "Ответ")
        next(admin, "Telegram принял")
        assertTrue(messages().isEmpty())
    }

    @Test
    fun inboxPaginatesAndRoutesToTheSelectedAuthor() {
        repeat(11) { index ->
            send(if (index == 10) other else user, "/feedback Текст-$index")
            next(admin, "Текст-$index")
            next(if (index == 10) other else user, "Спасибо")
        }
        send(admin, "/inbox")
        click(buttons().getValue("Далее →"))
        assertContains(buttons().keys, "← Назад")
        send(admin, "/inbox 2")
        val id = next(admin, "Текст-10").substringAfter("#").substringBefore(" ")
        send(admin, "/reply $id Добрый день")
        next(other, "Добрый день")
    }
    private fun click(data: String, sender: Long = admin, chat: Long = admin) {
        val query = json.readTree("""{"data":"$data","from":{"id":$sender},
            "message":{"chat":{"type":"private","id":$chat}}}""")
        transaction { handleFeedbackButton(query, admin) }
    }

    private fun buttons(): Map<String, String> {
        val result = mutableMapOf<String, String>()
        deliverNext {
            val payload = json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(it.telegramPayload(admin.toString()))
            assertEquals(admin, payload.path("chat_id").asLong())
            for (row in payload.required("reply_markup").required("inline_keyboard")) {
                for (button in row) result[button["text"].asText()] = button["callback_data"].asText()
            }
        }
        assertTrue(result.isNotEmpty())
        return result
    }

    @Test
    fun notificationButtonIsPrivateAndStaleClicksCannotRedirectAnAnswer() {
        send(user, "/feedback Идея")
        val data = buttons().getValue("Ответить")
        next(user, "Спасибо")
        click(data, sender = other)
        click(data, chat = other)
        assertTrue(messages().isEmpty())
        click(data)
        next(admin, "Идея")
        send(admin, "Спасибо за идею")
        next(user, "Спасибо за идею")
        next(admin, "поставлен в очередь")
        next(admin, "Telegram принял")
        open()
        send(admin, "/reply")
        click(buttons().values.single())
        next(admin, "Очень полезно")
        click(data)
        next(admin, "уже закрыто")
        send(admin, "Не отправлять")
        assertTrue(messages().isEmpty())
    }

    @Test
    fun bareReplyOpensInboxAndSelectsTheRightRecipient() {
        open()
        send(other, "/feedback Второй отзыв")
        val data = buttons().getValue("Ответить")
        next(other, "Спасибо")
        send(admin, "/reply")
        val options = buttons()
        assertEquals(2, options.size)
        click(options.getValue("Ответить #${data.substringAfter(':')}"))
        next(admin, "Второй отзыв")
        send(admin, "Для второго автора")
        next(other, "Для второго автора")
    }


    @Test
    fun adminCannotSubmitFeedbackAndKeepsActiveReply() {
        for (command in listOf("/start", "/help")) {
            send(admin, command)
            val text = next(admin, "/inbox")
            assertContains(text, "/reply")
            assertFalse("/feedback" in text)
        }
        send(admin, "/feedback")
        send(admin, "/feedback Тест")
        assertTrue(messages().isEmpty())
        send(admin, "/inbox")
        next(admin, "Неотвеченных обращений нет")
        val id = open()
        send(admin, "/reply $id")
        next(admin, "Очень полезно")
        send(admin, "/feedback")
        send(admin, "Ответ на отзыв")
        next(user, "Ответ на отзыв")
    }

    @Test
    fun oldAdminFeedbackPromptCannotCreateTicket() {
        transaction { change("insert into feedback_drafts(chat_id, expires_at) values (?, now() + interval '1 minute')", admin) }
        send(admin, "Старый черновик")
        assertTrue(messages().isEmpty())
    }
}
