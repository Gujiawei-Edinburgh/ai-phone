package dev.aiphone

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.os.Looper

enum class Unavailable { DISABLED, PERMISSION, LOCKED, NO_SOURCE, BUSY, TIMEOUT, NO_DATA }

sealed interface Reading<out T> {
    data class Value<T>(val data: T) : Reading<T>
    data class Missing(val reason: Unavailable) : Reading<Nothing>
}

data class Position(
    val latitude: Double, val longitude: Double, val accuracyMeters: Float,
    val timeMillis: Long, val precisePermission: Boolean
)

data class UiNode(
    val role: String?, val label: String?, val text: String?,
    val clickable: Boolean, val children: List<UiNode>
)

data class UiTree(val packageName: String, val roots: List<UiNode>, val truncated: Boolean)

class PhoneApplication : Application() {
    internal val perception by lazy { PerceptionManager(this) }
}

/** One instance in the Android app process. Requests and callbacks run on its main looper. */
class PerceptionManager internal constructor(private val app: Application) {
    companion object {
        const val LOCATION = "perception_location"
        const val UI_TREE = "perception_ui"
        const val NOTIFICATION_APPS = "perception_apps"

        fun get(context: Context): PerceptionManager {
            checkMainThread()
            return (context.applicationContext as PhoneApplication).perception
        }
    }

    private val prefs = preferences(app)
    private val events = NotificationInterests()
    internal val assist = AssistReader(app)
    private val locations = LocationReader(app)

    /** Cancel a pending request by closing the handle. No continuous location tracking. */
    fun currentLocation(receive: (Reading<Position>) -> Unit): AutoCloseable {
        checkMainThread()
        return locations.request(receive)
    }

    fun uiTree(receive: (Reading<UiTree>) -> Unit): AutoCloseable {
        checkMainThread()
        return assist.request(receive)
    }

    fun subscribe(interest: Interest, receive: (Notice) -> Unit): Subscription {
        checkMainThread()
        val handle = events.subscribe(interest, receive)
        return object : Subscription {
            override fun replace(interest: Interest) {
                checkMainThread()
                handle.replace(interest)
            }
            override fun close() {
                checkMainThread()
                handle.close()
            }
        }
    }

    internal fun notification(type: NoticeType, source: String, read: () -> Notice?) {
        checkMainThread()
        if (source == app.packageName) return
        val allowed = prefs.getStringSet(NOTIFICATION_APPS, emptySet()).orEmpty()
        if (source !in allowed) return
        events.dispatch(type, source) {
            if (app.locked()) {
                if (BuildConfig.DEBUG) android.util.Log.d("AIPhoneAgent", "notification blocked while locked")
                return@dispatch null
            }
            val notice = read()
            if (BuildConfig.DEBUG) android.util.Log.d("AIPhoneAgent",
                if (notice == null) "notification filtered" else "notification dispatched")
            notice
        }
    }
}

internal fun checkMainThread() = check(Looper.myLooper() == Looper.getMainLooper())
internal fun Context.locked() = getSystemService(KeyguardManager::class.java).isDeviceLocked

/** Exactly one result or silent cancellation, including when a provider replies late. */
internal class Pending<T>(
    timeoutMs: Long,
    private val cleanup: () -> Unit,
    private val receive: (Reading<T>) -> Unit
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { complete(Reading.Missing(Unavailable.TIMEOUT)) }
    private var done = false

    init { main.postDelayed(timeout, timeoutMs) }

    fun complete(result: Reading<T>?) {
        checkMainThread()
        if (done) return
        done = true
        main.removeCallbacks(timeout)
        cleanup()
        if (result != null) receive(result)
    }

    override fun close() = complete(null)
}

internal fun <T> missing(reason: Unavailable, receive: (Reading<T>) -> Unit): AutoCloseable {
    receive(Reading.Missing(reason))
    return AutoCloseable {}
}
