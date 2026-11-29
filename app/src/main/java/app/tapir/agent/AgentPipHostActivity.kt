package app.tapir.agent

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import app.tapir.agent.core.AndroidCoreLog
import app.tapir.agent.core.VirtualScreenSurface
import kotlinx.coroutines.launch

/**
 * The invisible way into the agent screen (virtual-screen mode): the chat pill, a running task
 * card and the notification all come here. Translucent and without content, so whatever the user
 * was looking at stays on screen while it decides ([agentScreenEntry]):
 *
 *  - a view is already up: the full agent screen comes forward (a PiP window expands);
 *  - API 33+: it starts [AgentPipActivity] with ActivityOptions.makeLaunchIntoPip, so the
 *    view appears directly as a PiP window, then steps back. The platform makes this activity the
 *    PiP window's host: choosing full screen on the window brings this task back to the front
 *    (and removes the PiP window), which is when it opens the full agent screen;
 *  - API 31–32: it starts the agent screen asking it to enter PiP as soon as it is resumed;
 *  - PiP off for Tapir: the full agent screen, as before.
 *
 * Own task (so the launch-into-PiP source and target share a task that is not the chat's), not
 * exported. Not excluded from recents (2026-11-23): an excluded task that has stepped behind home
 * is trimmed from recents when the chat resumes, and removing it took the PiP window with it
 * (Android 16). So while hosting it is a Recents card labelled "Agent screen"; tapping it brings
 * this task back, which opens the full agent screen ([PipHostStep.OPEN_FULL]). It always leaves
 * with finishAndRemoveTask, so no empty card stays behind.
 */
class AgentPipHostActivity : ComponentActivity() {
    private val app: TapirApp get() = TapirApp.from(this)

    /** A request (pill, card, notification) to handle on the next resume. */
    private var request = false

    /** A PiP-only view was launched from here and may still be up. */
    private var hosting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        request = savedInstanceState == null && isRequest(intent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setTaskDescription(ActivityManager.TaskDescription.Builder().setLabel(getString(R.string.agent_pip_host_label)).build())
        }
        // A PiP window dragged away closes the PiP-only view; the host then has no reason to stay.
        lifecycleScope.launch {
            app.views.pipViewShowing.collect { showing ->
                // STARTED, not RESUMED: on "full screen" the platform brings this task back just
                // before it removes the PiP window, and that must not look like a dismissal.
                val inFront = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                if (pipHostShouldFinish(hosting, showing, inFront)) {
                    AndroidCoreLog.info("agent screen: PiP window gone; its host leaves")
                    done()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isRequest(intent)) request = true
    }

    override fun onResume() {
        super.onResume()
        val hadRequest = request
        request = false
        when (pipHostStep(hadRequest, hosting)) {
            PipHostStep.HANDLE_REQUEST -> handleRequest()
            PipHostStep.OPEN_FULL -> openFull()
            PipHostStep.FINISH -> done()
        }
    }

    private fun handleRequest() {
        val entry = agentScreenEntryNow(this).let {
            // A second press before the PiP window reports itself: expand, never a second window.
            if (hosting && it == AgentScreenEntry.LAUNCH_INTO_PIP) AgentScreenEntry.EXPAND else it
        }
        when (entry) {
            AgentScreenEntry.CHAT -> {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                done()
            }
            AgentScreenEntry.EXPAND, AgentScreenEntry.FULL_SCREEN -> openFull()
            AgentScreenEntry.START_THEN_ENTER_PIP -> {
                startActivity(AgentScreenActivity.startInPipIntent(this))
                done()
            }
            AgentScreenEntry.LAUNCH_INTO_PIP -> launchIntoPip()
        }
    }

    private fun launchIntoPip() {
        if (Build.VERSION.SDK_INT < LAUNCH_INTO_PIP_API) return openFull()
        val params = agentPipParams(this, app.core, autoEnter = false, sourceRectHint = startBounds())
        try {
            // Without FLAG_ACTIVITY_NEW_TASK: the target has to land in this task for the
            // platform to move it into PiP (otherwise it would open full screen).
            startActivity(AgentPipActivity.intent(this), ActivityOptions.makeLaunchIntoPip(params).toBundle())
        } catch (e: RuntimeException) {
            Log.w(TAG, "launch into picture-in-picture failed: ${e.javaClass.simpleName}")
            return openFull()
        }
        hosting = true
        AndroidCoreLog.info("agent screen: launched into picture-in-picture")
        // Step aside without finishing: the PiP window's "full screen" brings this task back.
        moveTaskToBack(true)
    }

    /**
     * The full agent screen; a PiP-only view closes itself when it sees it. When the chat itself
     * is the PiP window, it is expanded instead and opens the full screen from there.
     */
    private fun openFull() {
        startActivity(if (app.views.chatIsPip) MainActivity.expandAgentScreenIntent(this) else AgentScreenActivity.intent(this))
        done()
    }

    private fun done() {
        hosting = false
        // The whole task: since it shows in recents, a plain finish could leave an empty card.
        finishAndRemoveTask()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    /**
     * Where the PiP window grows from: a small rect in the lower right with the window's shape,
     * so the platform does not animate it down from the whole screen.
     */
    private fun startBounds(): Rect? {
        val screen = windowManager.currentWindowMetrics.bounds
        if (screen.isEmpty) return null
        val size = (app.core.surface.value as? VirtualScreenSurface)?.screen?.size?.value
        val ratio = pipRatio(size?.width, size?.height)
        val w = screen.width() / 4
        val h = (w * ratio.denominator.toFloat() / ratio.numerator).toInt().coerceAtMost(screen.height() / 3)
        if (w <= 0 || h <= 0) return null
        val margin = screen.width() / 24
        return Rect(screen.right - margin - w, screen.bottom - margin * 4 - h, screen.right - margin, screen.bottom - margin * 4)
    }

    companion object {
        private const val TAG = "TapirPipHost"
        private const val ACTION_SHOW = "app.tapir.agent.action.SHOW_AGENT_SCREEN"

        private fun isRequest(intent: Intent?): Boolean =
            intent != null && intent.action == ACTION_SHOW && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

        fun intent(context: Context): Intent =
            Intent(context, AgentPipHostActivity::class.java)
                .setAction(ACTION_SHOW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        /** The virtual-screen notification's tap. */
        fun showPendingIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, REQUEST_SHOW, intent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private const val REQUEST_SHOW = 4
    }
}
