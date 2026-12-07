package org.mochiapps.glasses.wearable

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.WindowManager

/**
 * Where the HUD's windows go. With "Display over other apps" allowed they are ordinary overlays.
 * Low-memory glasses such as Rokid offer no switch for that, so there the HUD draws through its
 * gestures accessibility service, which the wearer can turn on in Accessibility settings.
 */
internal object HudWindows {
    class Host(val manager: WindowManager, val type: Int)

    fun host(context: Context): Host? = when {
        Settings.canDrawOverlays(context) ->
            Host(context.getSystemService(WindowManager::class.java), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        else -> HudKeyService.instance?.let {
            Host(it.getSystemService(WindowManager::class.java), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        }
    }

    /** True once the wearer has allowed one of the two ways, even before the service has connected. */
    fun allowed(context: Context): Boolean = Settings.canDrawOverlays(context) || gesturesOn(context)

    fun gesturesOn(context: Context): Boolean {
        val mine = ComponentName(context, HudKeyService::class.java)
        return Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').any { ComponentName.unflattenFromString(it) == mine }
    }

    /** Android turns the overlay switch off on low-memory devices; the settings page then only says it is unavailable. */
    fun overlaySwitchMissing(context: Context): Boolean =
        context.getSystemService(android.app.ActivityManager::class.java).isLowRamDevice
}
