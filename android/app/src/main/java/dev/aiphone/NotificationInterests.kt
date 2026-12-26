package dev.aiphone

/** Android posts both new notifications and updates under the same key. */
enum class NoticeType { POSTED, REMOVED }

data class Notice(
    val type: NoticeType, val source: String, val key: String, val postedAtMillis: Long,
    val title: String? = null, val text: String? = null
)

/** A null package filter means all user-approved apps. An empty set matches nothing. */
data class Interest(val types: Set<NoticeType>, val packages: Set<String>? = null) {
    internal fun snapshot() = Interest(types.toSet(), packages?.toSet())
    internal fun matches(type: NoticeType, source: String) =
        type in types && (packages == null || source in packages)
}

interface Subscription : AutoCloseable {
    fun replace(interest: Interest)
}

internal class NotificationInterests {
    private val registrations = mutableSetOf<Entry>()

    private inner class Entry(interest: Interest, val receive: (Notice) -> Unit) : Subscription {
        var filter = interest.snapshot()
        override fun replace(interest: Interest) {
            filter = interest.snapshot()
        }
        override fun close() {
            registrations.remove(this)
        }
    }

    fun subscribe(interest: Interest, receive: (Notice) -> Unit): Subscription =
        Entry(interest, receive).also { registrations.add(it) }

    fun dispatch(type: NoticeType, source: String, read: () -> Notice?) {
        // Never unpack extras for an uninterested source. Callbacks may unsubscribe.
        val entries = registrations.filter { it.filter.matches(type, source) }
        if (entries.isEmpty()) return
        val notice = read() ?: return
        for (entry in entries) {
            if (entry in registrations && entry.filter.matches(type, source)) entry.receive(notice)
        }
    }
}

internal object SensitiveContent {
    private val privateText = Regex(
        """(?i)验证码|动态码|校验码|密码|一次性口令|\b(otp|passcode|password|verification code|security code)\b|(?<!\d)\d{4,8}(?!\d)"""
    )
    fun sensitive(text: String?): Boolean = text != null && privateText.containsMatchIn(text)
}
