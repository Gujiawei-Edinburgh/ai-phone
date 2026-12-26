package dev.aiphone

import android.Manifest.permission.*
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager.PERMISSION_GRANTED
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

internal const val SHARE = "share_perception"
private const val EPOCH = "history_epoch"

internal fun SharedPreferences.resetHistory() {
    edit().putString(EPOCH, UUID.randomUUID().toString()).apply()
}

private fun Context.notificationAccess() =
    getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(
        ComponentName(this, PhoneNotifications::class.java))

/** Reuse context only for unchanged model settings and disclosure permissions. */
internal fun Context.perceptionScope(offline: Boolean): String {
    if (offline) return "offline"
    val prefs = preferences(this)
    return listOf("live", prefs.getString(EPOCH, ""), prefs.getBoolean(SHARE, false),
        checkSelfPermission(ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED,
        checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED,
        notificationAccess()).joinToString("/")
}

/** Android side of one wake. Request zero carries events. Empty commands cancel a read. */
internal class WakePerception(
    private val app: Context,
    private val offline: Boolean,
    private val send: (Long, String) -> Unit
) : AutoCloseable {
    private val prefs = preferences(app)
    private val manager = PerceptionManager.get(app)
    private var closed = false
    private val reads = mutableMapOf<Long, AutoCloseable?>()
    private data class Watch(val key: String, val source: String, val type: NoticeType)
    private val watches = mutableMapOf<Long, Watch>()
    private val subscriptions = mutableMapOf<String, Subscription>()
    private val notices = mutableMapOf<String, Pair<String, Int>>()

    private fun denied(): String? = when {
        offline -> "offline"
        !prefs.getBoolean(SHARE, false) -> "sharing_disabled"
        app.locked() -> "locked"
        else -> null
    }

    private fun error(code: String) = JSONObject().put("error", code)

    private fun finish(id: Long, result: JSONObject) {
        if (closed || !reads.containsKey(id)) return
        reads.remove(id)
        val text = (denied()?.let(::error) ?: result).toString()
        send(id, if (text.toByteArray().size <= 60000) text else error("too_large").toString())
    }

    fun request(id: Long, command: String) {
        checkMainThread()
        if (closed || id <= 0) return
        if (command.isEmpty()) {
            if (watches.remove(id) != null) refresh()
            reads.remove(id)?.close()
            return
        }
        reads[id] = null
        denied()?.let { return finish(id, error(it)) }
        try {
            val message = JSONObject(command)
            val args = message.getJSONObject("args")
            val handle = when (message.getString("method")) {
                "GetCurrentLocation" -> manager.currentLocation { reading ->
                    finish(id, reading.result {
                        JSONObject().put("latitude", it.latitude).put("longitude", it.longitude)
                            .put("accuracy_meters", it.accuracyMeters.toDouble())
                            .put("measured_at", it.timeMillis).put("precise_permission", it.precisePermission)
                    })
                }
                "GetUiTree" -> {
                    val expected = args.getString("expected_package")
                    if (expected.isBlank()) return finish(id, error("invalid_arguments"))
                    manager.uiTree { reading ->
                        finish(id, reading.result { tree ->
                            if (tree.packageName != expected) error("wrong_app") else tree.json()
                        })
                    }
                }
                "RegisterInterest" -> return finish(id, register(id, args))
                else -> return finish(id, error("unknown_method"))
            }
            // Permission failures may complete synchronously.
            if (reads.containsKey(id)) reads[id] = handle
        } catch (_: JSONException) {
            finish(id, error("invalid_arguments"))
        } catch (_: SecurityException) {
            finish(id, error("permission_denied"))
        }
    }

    private fun <T> Reading<T>.result(convert: (T) -> JSONObject): JSONObject = when (this) {
        is Reading.Value -> convert(data)
        is Reading.Missing -> error(if (reason == Unavailable.PERMISSION) "permission_denied" else reason.name.lowercase())
    }

    private fun register(id: Long, args: JSONObject): JSONObject {
        val interest = args.getString("interest")
        val type = when (interest.substringBefore(':')) {
            "notification.posted" -> NoticeType.POSTED
            "notification.removed" -> NoticeType.REMOVED
            else -> return error("invalid_arguments")
        }
        val source = interest.substringAfter(':', "")
        val key = args.getString("registration_id")
        if (source.isBlank() || key.isBlank()) return error("invalid_arguments")
        if (!app.notificationAccess() || source !in prefs.getStringSet(
                PerceptionManager.NOTIFICATION_APPS, emptySet()).orEmpty()) return error("permission_denied")
        if (watches.size >= 32) return error("interest_limit")
        watches[id] = Watch(key, source, type)
        refresh()
        return JSONObject().put("registration_id", key).put("waiting", true)
    }

    // One subscription per package avoids duplicate events and cross-package type leakage.
    private fun refresh() {
        val groups = watches.values.groupBy { it.source }
        for (source in subscriptions.keys - groups.keys) subscriptions.remove(source)?.close()
        for ((source, group) in groups) {
            val interest = Interest(group.map { it.type }.toSet(), setOf(source))
            val current = subscriptions[source]
            if (current == null) subscriptions[source] = manager.subscribe(interest, ::notice)
            else current.replace(interest)
        }
    }

    private fun notice(event: Notice) {
        if (closed || denied() != null || !app.notificationAccess()) return
        val now = System.currentTimeMillis()
        val matches = watches.filterValues {
            it.source == event.source && event.type == it.type
        }
        if (matches.isEmpty()) return
        val previous = notices[event.key]
        val id = previous?.first ?: UUID.randomUUID().toString()
        val revision = (previous?.second ?: 0) + 1
        if (event.type == NoticeType.REMOVED) notices.remove(event.key) else notices[event.key] = id to revision
        send(0, JSONObject().put("kind", event.type.name).put("package", event.source)
            .put("notice_id", id).put("revision", revision).put("registration_ids", JSONArray(matches.values.map { it.key }))
            .put("posted_at", event.postedAtMillis).put("observed_at", now)
            .put("title", event.title).put("text", event.text).toString())
    }

    override fun close() {
        closed = true
        reads.values.forEach { it?.close() }
        reads.clear()
        subscriptions.values.forEach { it.close() }
        subscriptions.clear()
        watches.clear()
        notices.clear()
    }
}

private fun UiTree.json(): JSONObject {
    var remaining = 120
    var clipped = truncated
    fun children(nodes: List<UiNode>): JSONArray {
        val array = JSONArray()
        for (node in nodes) {
            if (remaining-- <= 0) { clipped = true; break }
            array.put(JSONObject().put("role", node.role).put("label", node.label)
                .put("text", node.text).put("clickable", node.clickable).put("children", children(node.children)))
        }
        return array
    }
    return JSONObject().put("package", packageName).put("captured_at", System.currentTimeMillis())
        .put("roots", children(roots)).put("truncated", clipped)
}
