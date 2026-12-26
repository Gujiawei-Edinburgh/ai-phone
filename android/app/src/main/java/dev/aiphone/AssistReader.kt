package dev.aiphone

import android.app.assist.AssistStructure
import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.view.View

/**
 * Request a fresh structure through the selected system assistant. No snapshot
 * cache, accessibility service or screenshot fallback. Only one request at a time.
 */
internal class AssistReader(private val app: Context) {
    companion object {
        const val REQUEST = "dev.aiphone.readTree"
        private const val BLOCK = VoiceInteractionSession.SHOW_WITH_ASSIST or
            VoiceInteractionSession.SHOW_WITH_SCREENSHOT
    }

    private var service: PhoneAssistant? = null
    private var serial = 0L
    private var pending: Pending<UiTree>? = null
    private var session: VoiceInteractionSession? = null

    fun ready(assistant: PhoneAssistant) {
        assistant.setDisabledShowContext(BLOCK)
        service = assistant
    }

    fun disconnect(assistant: PhoneAssistant) {
        if (service !== assistant) return
        service = null
        pending?.complete(Reading.Missing(Unavailable.NO_SOURCE))
    }

    private fun unavailable(): Unavailable? = when {
        !preferences(app).getBoolean(PerceptionManager.UI_TREE, false) -> Unavailable.DISABLED
        app.locked() -> Unavailable.LOCKED
        service == null -> Unavailable.NO_SOURCE
        else -> null
    }

    fun request(receive: (Reading<UiTree>) -> Unit): AutoCloseable {
        unavailable()?.let { return missing(it, receive) }
        if (pending != null) return missing(Unavailable.BUSY, receive)
        val assistant = checkNotNull(service)
        val args = Bundle().apply { putLong(REQUEST, ++serial) }
        val call = Pending(5000, {
            pending = null
            val window = session
            session = null
            runCatching { service?.setDisabledShowContext(BLOCK) }
            runCatching { window?.hide() }
        }, receive)
        pending = call
        try {
            assistant.setDisabledShowContext(VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
            assistant.showSession(args, VoiceInteractionSession.SHOW_WITH_ASSIST)
        } catch (_: RuntimeException) {
            call.complete(Reading.Missing(Unavailable.NO_SOURCE))
        }
        return call
    }

    fun attach(id: Long, window: VoiceInteractionSession): Boolean {
        if (id != serial || pending == null) return false
        session = window
        return true
    }

    fun deliver(id: Long, state: VoiceInteractionSession.AssistState) {
        if (id != serial || session == null || state.index != 0) return
        val call = pending ?: return
        unavailable()?.let { return call.complete(Reading.Missing(it)) }
        val tree = try {
            state.assistStructure?.let { TreeCopy().read(it) }
        } catch (_: RuntimeException) {
            null
        }
        call.complete(if (tree == null) Reading.Missing(Unavailable.NO_DATA) else Reading.Value(tree))
    }
}

/** Copy a bounded read-only subset. Skip editable, hidden and blocked subtrees. */
private class TreeCopy {
    private var remaining = 512
    private var truncated = false

    fun read(structure: AssistStructure): UiTree? {
        val component = structure.activityComponent ?: return null
        if (component.className == SettingsActivity::class.java.name) return null
        val roots = mutableListOf<UiNode>()
        for (i in 0 until structure.windowNodeCount) {
            if (remaining == 0) { truncated = true; break }
            node(structure.getWindowNodeAt(i).rootViewNode, 0)?.let { roots.add(it) }
        }
        return if (roots.isEmpty()) null else UiTree(component.packageName, roots, truncated)
    }

    private fun node(view: AssistStructure.ViewNode, depth: Int): UiNode? {
        remaining--
        if (view.isAssistBlocked || view.visibility != View.VISIBLE || view.inputType != 0 ||
            view.className?.endsWith("EditText") == true) return null
        val children = mutableListOf<UiNode>()
        for (i in 0 until view.childCount) {
            if (remaining == 0 || depth >= 32) { truncated = true; break }
            node(view.getChildAt(i), depth + 1)?.let { children.add(it) }
        }
        fun clean(value: CharSequence?) = value?.toString()?.takeUnless(SensitiveContent::sensitive)?.take(256)
        return UiNode(view.className?.take(128), clean(view.contentDescription), clean(view.text),
            view.isClickable, children)
    }
}
