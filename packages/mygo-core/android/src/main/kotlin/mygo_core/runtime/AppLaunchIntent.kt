package mygo_core.runtime

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/** The Asuka host's Activity: always enabled, whichever launcher alias (app icon) is current. */
internal const val HOST_ACTIVITY_CLASS = "dev.asuka.AsukaActivity"

/**
 * How a notification / session reopens the app. The launcher's own intent
 * names the current `<activity-alias>` (app icon), which is disabled once the
 * user picks another icon, so a PendingIntent frozen with it would be dropped:
 * target [HOST_ACTIVITY_CLASS] directly, and fall back to the launcher intent
 * only in a host without it. Generic over the intent type for JVM tests.
 */
internal interface LaunchIntents<I : Any> {
    fun explicit(pkg: String, cls: String): I
    fun resolves(intent: I): Boolean
    fun launcher(pkg: String): I?
    fun addFlags(intent: I, flags: Int): I
}

internal fun <I : Any> buildHostIntent(pkg: String, intents: LaunchIntents<I>): I? {
    val host = intents.explicit(pkg, HOST_ACTIVITY_CLASS)
    if (intents.resolves(host)) {
        return intents.addFlags(host, Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
    return intents.launcher(pkg)?.let { intents.addFlags(it, Intent.FLAG_ACTIVITY_SINGLE_TOP) }
}

private class AndroidLaunchIntents(private val context: Context) : LaunchIntents<Intent> {
    override fun explicit(pkg: String, cls: String): Intent = Intent().setComponent(ComponentName(pkg, cls))
    // Intent.resolveActivityInfo(pm, 0) queries PackageManager even for explicit components
    // (unlike resolveActivity, which short-circuits on mComponent) and returns null when missing or disabled.
    override fun resolves(intent: Intent): Boolean = intent.resolveActivityInfo(context.packageManager, 0) != null
    override fun launcher(pkg: String): Intent? = context.packageManager.getLaunchIntentForPackage(pkg)
    override fun addFlags(intent: Intent, flags: Int): Intent = intent.addFlags(flags)
}

/** An intent that opens (or brings forward) the app's host Activity; null when the app has none. */
internal fun buildHostActivityIntent(context: Context): Intent? =
    buildHostIntent(context.packageName, AndroidLaunchIntents(context))

/** [buildHostActivityIntent] as an immutable PendingIntent; null when the app has no Activity to open. */
internal fun buildHostLaunchPendingIntent(context: Context, requestCode: Int = 0): PendingIntent? {
    val intent = buildHostActivityIntent(context) ?: return null
    return PendingIntent.getActivity(
        context, requestCode, intent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
