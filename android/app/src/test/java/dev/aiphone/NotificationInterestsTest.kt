package dev.aiphone

import org.junit.Assert.*
import org.junit.Test

class NotificationInterestsTest {
    private val interests = NotificationInterests()
    private var reads = 0

    private fun send(type: NoticeType, source: String = "chat") {
        interests.dispatch(type, source) {
            reads++
            Notice(type, source, "key", 0)
        }
    }

    @Test fun changingInterestsIsImmediateAndDoesNotMutateUserPolicy() {
        val events = mutableListOf<NoticeType>()
        val apps = mutableSetOf("chat")
        val subscription = interests.subscribe(Interest(setOf(NoticeType.POSTED), apps)) { events.add(it.type) }
        apps.clear()
        send(NoticeType.POSTED, "other")
        send(NoticeType.REMOVED)
        assertEquals(0, reads)
        send(NoticeType.POSTED)
        subscription.replace(Interest(setOf(NoticeType.REMOVED)))
        send(NoticeType.POSTED)
        send(NoticeType.REMOVED)
        subscription.replace(Interest(emptySet()))
        send(NoticeType.REMOVED)
        subscription.close()
        subscription.replace(Interest(setOf(NoticeType.POSTED)))
        send(NoticeType.POSTED)
        assertEquals(listOf(NoticeType.POSTED, NoticeType.REMOVED), events)
        assertEquals(2, reads)
    }

    @Test fun callbacksCanUnsubscribeBeforeDeliveryAndShareOneRead() {
        val filter = Interest(setOf(NoticeType.POSTED))
        lateinit var second: Subscription
        var delivered = 0
        interests.subscribe(filter) { second.close(); delivered++ }
        second = interests.subscribe(filter) { fail("Already closed") }
        interests.subscribe(filter) { delivered++ }
        send(NoticeType.POSTED)
        assertEquals(2, delivered)
        assertEquals(1, reads)
    }

    @Test fun commonCodeMessagesAreFiltered() {
        assertTrue(SensitiveContent.sensitive("验证码为 832942"))
        assertTrue(SensitiveContent.sensitive("Verification code AB-CD"))
        assertTrue(SensitiveContent.sensitive("Use 123456 to sign in"))
        assertFalse(SensitiveContent.sensitive("明天下午三点见面"))
    }
}
