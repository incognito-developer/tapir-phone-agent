package app.tapir.agent.settings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.tapir.agent.R
import app.tapir.agent.brain.AndroidAppPolicy
import app.tapir.agent.brain.LauncherApps
import app.tapir.agent.brain.Sensitivity
import app.tapir.agent.pilot.AppLevel
import app.tapir.agent.ui.settings.AppLevelRow
import app.tapir.agent.ui.settings.SensitiveKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.tapir.agent.ui.settings.AppLevel as UiLevel

internal fun AppLevel.toUi(): UiLevel = when (this) {
    AppLevel.ALLOWED -> UiLevel.Allowed
    AppLevel.EXTRA_CONFIRM -> UiLevel.ExtraConfirm
    AppLevel.ASK_EVERY_TIME -> UiLevel.AskEveryTime
    AppLevel.FORBIDDEN -> UiLevel.Forbidden
}

internal fun UiLevel.toPilot(): AppLevel = when (this) {
    UiLevel.Allowed -> AppLevel.ALLOWED
    UiLevel.ExtraConfirm -> AppLevel.EXTRA_CONFIRM
    UiLevel.AskEveryTime -> AppLevel.ASK_EVERY_TIME
    UiLevel.Forbidden -> AppLevel.FORBIDDEN
}

/** How many apps are at each level: allowed, confirm taps, ask first, forbidden. Pure. */
internal fun levelCounts(rows: List<AppLevelRow>): List<Int> =
    listOf(UiLevel.Allowed, UiLevel.ExtraConfirm, UiLevel.AskEveryTime, UiLevel.Forbidden).map { l -> rows.count { it.level == l } }

internal fun Sensitivity.toUi(): SensitiveKind = when (this) {
    Sensitivity.SYSTEM_SETTINGS -> SensitiveKind.SystemSettings
    Sensitivity.INSTALLS -> SensitiveKind.Installs
    Sensitivity.SYSTEM -> SensitiveKind.System
    Sensitivity.FINANCE -> SensitiveKind.Finance
}

/**
 * Rows for [app.tapir.agent.ui.settings.AppLevelsScreen]: every app with a launcher entry (plus
 * the installed permission controller and package installer), its icon and the level that applies
 * now. Only Tapir itself is locked; sensitive apps start forbidden and say so. Main thread only.
 */
internal class AppLevelsController(
    context: Context,
    private val scope: CoroutineScope,
    private val policy: AndroidAppPolicy,
    private val apps: LauncherApps,
) {
    private val c = context.applicationContext
    private val icons = HashMap<String, ImageBitmap?>()
    private val _rows = MutableStateFlow<List<AppLevelRow>>(emptyList())
    val rows: StateFlow<List<AppLevelRow>> = _rows.asStateFlow()

    init {
        scope.launch { policy.chosen.collect { refresh() } }
    }

    fun summary(rows: List<AppLevelRow>): String {
        val (a, e, k, f) = levelCounts(rows)
        return c.getString(R.string.levels_summary, a, e, k, f)
    }

    fun setLevel(packageName: String, level: UiLevel) = policy.choose(packageName, level.toPilot())

    /** Re-reads the app list (e.g. when the screen opens). */
    fun refresh() {
        scope.launch {
            val list = apps.list()
            val rows = withContext(Dispatchers.IO) {
                val launcher = list.map { it.packageName to it.label }
                val known = launcher.map { it.first }.toSet()
                (launcher + policy.extraRows().filter { it.first !in known }).sortedBy { it.second.lowercase() }.map { (pkg, label) ->
                    val sensitivity = policy.sensitivity(pkg, label)
                    AppLevelRow(
                        packageName = pkg,
                        label = label,
                        level = policy.effective(pkg, label).toUi(),
                        locked = policy.locked(pkg),
                        icon = synchronized(icons) { icons.getOrPut(pkg) { icon(pkg) } },
                        sensitive = sensitivity?.toUi(),
                        startsForbidden = sensitivity != null && !policy.isChosen(pkg),
                    )
                }
            }
            _rows.value = rows
        }
    }

    private fun icon(packageName: String): ImageBitmap? = try {
        drawableToBitmap(c.packageManager.getApplicationIcon(packageName), ICON_PX).asImageBitmap()
    } catch (e: Exception) {
        null
    }

    private fun drawableToBitmap(d: Drawable, size: Int): Bitmap {
        if (d is BitmapDrawable && d.bitmap != null) return Bitmap.createScaledBitmap(d.bitmap, size, size, true)
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(b)
        d.setBounds(0, 0, size, size)
        d.draw(canvas)
        return b
    }

    private companion object {
        const val ICON_PX = 96
    }
}
