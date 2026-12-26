package dev.aiphone

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class VoiceTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        AgentManagerService.observe(::render)
    }

    override fun onStopListening() {
        AgentManagerService.removeObserver(::render)
        super.onStopListening()
    }

    private fun render(session: Session) {
        val idle = session.phase == Phase.IDLE
        qsTile?.apply {
            state = if (idle) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            subtitle = getString(if (idle) R.string.start else R.string.stop)
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (AgentManagerService.session.phase != Phase.IDLE) {
            AgentManagerService.stop(this)
        } else if (isLocked) {
            unlockAndRun { launchVoice() }
        } else {
            launchVoice()
        }
    }

    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchVoice() {
        if (AgentManagerService.session.phase != Phase.IDLE) return
        val intent = Intent(this, InvocationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            // The PendingIntent overload does not exist on API 31–33.
            startActivityAndCollapse(intent)
        }
    }
}
