package mygo_core.runtime

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Inspects Android App Links verification/user-approval state for the
 * official share host and opens the system "Open by default" screen so sideload
 * users can approve direct link opening with one tap.
 */
internal object ShareAppLinks {
    internal const val SHARE_HOST = "share.asuka-mujica.rei.ci"

    fun isEnabled(context: Context): Boolean {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return runCatching {
                val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://$SHARE_HOST/s/a"))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                @Suppress("DEPRECATION")
                val resolved = app.packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
                resolved?.activityInfo?.packageName == app.packageName
            }.getOrDefault(false)
        }
        return runCatching {
            val dvm = app.getSystemService(DomainVerificationManager::class.java)
                ?: return false
            val userState = dvm.getDomainVerificationUserState(app.packageName) ?: return false
            if (!userState.isLinkHandlingAllowed) return false
            val state = userState.hostToStateMap[SHARE_HOST]
            state == DomainVerificationUserState.DOMAIN_STATE_VERIFIED ||
                state == DomainVerificationUserState.DOMAIN_STATE_SELECTED
        }.getOrDefault(false)
    }

    fun openSettings(context: Context): Boolean {
        val app = context.applicationContext
        val pkgUri = Uri.fromParts("package", app.packageName, null)
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, pkgUri))
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
        }
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching { app.startActivity(intent); true }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }
}
