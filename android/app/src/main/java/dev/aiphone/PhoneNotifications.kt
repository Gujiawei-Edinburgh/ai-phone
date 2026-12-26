package dev.aiphone

import android.app.Notification
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class PhoneNotifications : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) = forward(sbn, NoticeType.POSTED)
    override fun onNotificationRemoved(sbn: StatusBarNotification) = forward(sbn, NoticeType.REMOVED)

    private fun forward(sbn: StatusBarNotification, type: NoticeType) {
        if (sbn.user != Process.myUserHandle()) return
        PerceptionManager.get(this).notification(type, sbn.packageName) {
            // Extras originate in another app and may be absent or malformed.
            try {
                extract(sbn, type)
            } catch (_: RuntimeException) {
                null
            }
        }
    }

    private fun extract(sbn: StatusBarNotification, type: NoticeType): Notice? {
        val n = sbn.notification
        if (n.visibility == Notification.VISIBILITY_SECRET || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val notice = Notice(type, sbn.packageName, sbn.key, sbn.postTime)
        if (type == NoticeType.REMOVED) return notice
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = (n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: n.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()
        if (SensitiveContent.sensitive(title) || SensitiveContent.sensitive(text)) return null
        return notice.copy(title = title?.take(160), text = text?.take(1024))
    }
}
