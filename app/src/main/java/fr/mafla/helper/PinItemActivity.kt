package fr.mafla.helper

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Intent
import android.content.pm.LauncherApps
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import fr.mafla.R
import fr.mafla.data.PanelWidget
import fr.mafla.data.Prefs

class PinItemActivity : ComponentActivity() {

    /** The widget waiting on the system's bind permission dialog. */
    private var pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    private val bindRequest = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val id = pendingWidgetId
        if (id != AppWidgetManager.INVALID_APPWIDGET_ID) {
            val request = getSystemService(LauncherApps::class.java).getPinItemRequest(intent)
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) request?.getAppWidgetProviderInfo(this) else null
            when {
                result.resultCode != RESULT_OK -> MaflaWidgetHost.get(this).deleteAppWidgetId(id)
                request == null || info == null -> failWidget(id)
                else -> acceptWidget(request, info, id)
            }
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setBackgroundDrawable(null)

        // Recreated under the permission dialog: its result is still to come
        pendingWidgetId = savedInstanceState?.getInt(KEY_PENDING_WIDGET_ID) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (pendingWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) return

        val launcherApps = getSystemService(LauncherApps::class.java)
        val pinItemRequest = launcherApps.getPinItemRequest(intent)

        when (pinItemRequest != null) {
            true -> handleRequestType(pinItemRequest)
            false -> showToast(R.string.invalid_pin_request)
        }

        if (pendingWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_PENDING_WIDGET_ID, pendingWidgetId)
    }

    private fun handleRequestType(pinItemRequest: LauncherApps.PinItemRequest) {
        when (pinItemRequest.requestType) {
            LauncherApps.PinItemRequest.REQUEST_TYPE_SHORTCUT ->
                handleShortcutRequest(pinItemRequest)

            LauncherApps.PinItemRequest.REQUEST_TYPE_APPWIDGET ->
                handleWidgetRequest(pinItemRequest)

            else -> showToast(R.string.pin_action_not_supported)
        }
    }

    // An app asked to add one of its widgets: it goes at the bottom of the widgets panel.
    // Accepting the request doesn't bind the widget, so that comes first, with the system's
    // permission dialog when the launcher isn't allowed to yet.
    private fun handleWidgetRequest(pinItemRequest: LauncherApps.PinItemRequest) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val info = pinItemRequest.getAppWidgetProviderInfo(this)
        if (info == null) {
            showToast(R.string.widget_add_failed)
            return
        }
        val id = MaflaWidgetHost.get(this).allocateAppWidgetId()
        val bound = runCatching {
            AppWidgetManager.getInstance(this).bindAppWidgetIdIfAllowed(id, info.profile, info.provider, null)
        }.getOrDefault(false)
        if (bound) {
            acceptWidget(pinItemRequest, info, id)
            return
        }
        val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.profile)
        try {
            bindRequest.launch(intent)
            pendingWidgetId = id
        } catch (e: Exception) {
            failWidget(id)
        }
    }

    private fun acceptWidget(pinItemRequest: LauncherApps.PinItemRequest, info: AppWidgetProviderInfo, id: Int) {
        val accepted = runCatching {
            pinItemRequest.accept(bundleOf(AppWidgetManager.EXTRA_APPWIDGET_ID to id))
        }.getOrDefault(false)
        if (!accepted) {
            failWidget(id)
            return
        }
        Prefs(this).addPanelWidget(PanelWidget(id, WidgetSizes.defaultHeightDp(info, resources.displayMetrics.density)))
        showToast(R.string.widget_added)
    }

    private fun failWidget(id: Int) {
        MaflaWidgetHost.get(this).deleteAppWidgetId(id)
        showToast(R.string.widget_add_failed)
    }

    private fun handleShortcutRequest(pinItemRequest: LauncherApps.PinItemRequest) {
        val shortcutInfo = pinItemRequest.shortcutInfo
        if (shortcutInfo != null) {
            val success = runCatching { pinItemRequest.accept() }.getOrDefault(false)
            val message = when (success) {
                true -> R.string.shortcut_pinned
                false -> R.string.shortcut_pin_failed
            }
            showToast(message)
        } else {
            showToast(R.string.invalid_shortcut)
        }
    }

    private companion object {
        const val KEY_PENDING_WIDGET_ID = "pendingWidgetId"
    }
}
