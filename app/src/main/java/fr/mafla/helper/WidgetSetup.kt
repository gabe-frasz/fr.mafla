package fr.mafla.helper

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import fr.mafla.R
import fr.mafla.data.Constants
import fr.mafla.data.Prefs

/**
 * Takes a widget picked in the widget picker through what the system needs before it can
 * show: permission to bind it (a system dialog, the first time for each app) and the widget's
 * own setup screen, if it has one. [onAdded] runs once it's ready; backing out anywhere frees
 * its id. Create it in the activity's onCreate, so the permission result can come back.
 */
class WidgetSetup(
    private val activity: ComponentActivity,
    private val onAdded: (id: Int, info: AppWidgetProviderInfo) -> Unit,
) {
    private val prefs = Prefs(activity)
    private val host get() = MaflaWidgetHost.get(activity)
    private val manager get() = AppWidgetManager.getInstance(activity)

    // [DEBUG-w1d6] Temporary: the steps of the current add, shown on screen when it fails
    private val debugTrace = mutableListOf<String>()

    // [DEBUG-w1d6]
    private fun debug(line: String) {
        debugTrace += line
        Log.d("DEBUG-w1d6", line)
    }

    private val bindRequest = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val id = prefs.pendingWidgetId
        debug("bind dialog result=${result.resultCode} pendingId=$id") // [DEBUG-w1d6]
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return@registerForActivityResult
        if (result.resultCode == Activity.RESULT_OK) configureOrFinish(id) else cancel(id)
    }

    fun add(info: AppWidgetProviderInfo) {
        // [DEBUG-w1d6]
        debugTrace.clear()
        debug(
            "add ${info.provider.flattenToShortString()} profile=${info.profile} " +
                    "configure=${info.configure?.flattenToShortString()} " +
                    "features=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.widgetFeatures else -1} " +
                    "sdk=${Build.VERSION.SDK_INT} ${Build.MANUFACTURER} ${Build.MODEL}"
        )

        // One left over from a setup that never came back
        prefs.pendingWidgetId.takeIf { it != AppWidgetManager.INVALID_APPWIDGET_ID }?.let {
            debug("cancel stale pendingId=$it") // [DEBUG-w1d6]
            cancel(it)
        }

        val id = host.allocateAppWidgetId()
        prefs.pendingWidgetId = id
        debug("allocated id=$id") // [DEBUG-w1d6]
        val bound = try {
            manager.bindAppWidgetIdIfAllowed(id, info.profile, info.provider, null)
        } catch (e: Exception) {
            debug("bindIfAllowed threw ${e.debugText()}") // [DEBUG-w1d6]
            false
        }
        debug("bindIfAllowed=$bound") // [DEBUG-w1d6]
        if (bound) {
            configureOrFinish(id)
            return
        }
        val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.profile)
        try {
            bindRequest.launch(intent)
        } catch (e: Exception) {
            debug("bind dialog launch threw ${e.debugText()}") // [DEBUG-w1d6]
            fail(id)
        }
    }

    /** Result of the widget's setup screen; the activity forwards it. */
    fun onConfigureResult(resultCode: Int) {
        val id = prefs.pendingWidgetId
        debug("configure result=$resultCode pendingId=$id") // [DEBUG-w1d6]
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
        if (resultCode == Activity.RESULT_OK) finish(id) else cancel(id)
    }

    private fun configureOrFinish(id: Int) {
        val info = manager.getAppWidgetInfo(id)
        debug("info after bind=${info?.provider?.flattenToShortString()}") // [DEBUG-w1d6]
        if (info == null) return fail(id)
        val setupOptional = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                info.widgetFeatures and AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL != 0
        if (info.configure == null || setupOptional) {
            finish(id)
            return
        }
        try {
            debug("start configure ${info.configure.flattenToShortString()}") // [DEBUG-w1d6]
            host.startAppWidgetConfigureActivityForResult(
                activity, id, 0, Constants.REQUEST_CODE_CONFIGURE_WIDGET, null
            )
        } catch (e: Exception) {
            debug("start configure threw ${e.debugText()}") // [DEBUG-w1d6]
            fail(id)
        }
    }

    private fun finish(id: Int) {
        prefs.pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
        val info = manager.getAppWidgetInfo(id)
        debug("info at finish=${info?.provider?.flattenToShortString()}") // [DEBUG-w1d6]
        if (info == null) return fail(id)
        onAdded(id, info)
    }

    private fun cancel(id: Int) {
        prefs.pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
        host.deleteAppWidgetId(id)
    }

    private fun fail(id: Int) {
        cancel(id)
        activity.showToast(R.string.widget_add_failed)
        showDebugTrace() // [DEBUG-w1d6]
    }

    // [DEBUG-w1d6]
    private fun Exception.debugText() =
        stackTraceToString().lines().take(8).joinToString("\n")

    // [DEBUG-w1d6]
    private fun showDebugTrace() {
        val text = debugTrace.joinToString("\n\n")
        try {
            val dialog = AlertDialog.Builder(activity)
                .setTitle("Widget debug")
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(android.R.string.copy) { _, _ ->
                    activity.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("Widget debug", text))
                }
                .show()
            dialog.findViewById<TextView>(android.R.id.message)?.apply {
                setTextIsSelectable(true)
                textSize = 12f
            }
        } catch (e: Exception) {
            Log.d("DEBUG-w1d6", "dialog failed", e)
        }
    }
}
