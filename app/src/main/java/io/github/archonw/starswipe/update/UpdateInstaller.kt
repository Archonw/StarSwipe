package io.github.archonw.starswipe.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File

/** Ergebnis der Android-Installation (kommt über [UpdateReceiver]). */
sealed interface InstallResult {
    data object WaitingForUser : InstallResult
    data class Failed(val message: String) : InstallResult
}

/** Übergibt eine heruntergeladene APK an Android – nur, wenn sie mit demselben Schlüssel signiert ist wie die laufende App. */
object UpdateInstaller {
    private val _result = MutableStateFlow<InstallResult?>(null)
    val result: StateFlow<InstallResult?> = _result

    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Systemseite „Unbekannte Apps installieren“ für StarSwipe. */
    fun permissionIntent(context: Context) =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    @Suppress("DEPRECATION")
    private fun certs(info: PackageInfo?): Set<String> {
        info ?: return emptySet()
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.let {
            if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory
        } else info.signatures
        return sigs.orEmpty().map { it.toCharsString() }.toSet()
    }

    /** null = in Ordnung, sonst Grund (falsches Paket, älter, fremder Schlüssel). */
    @Suppress("DEPRECATION")
    fun check(context: Context, apk: File): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val file = pm.getPackageArchiveInfo(apk.path, flags) ?: return "no_package"
        if (file.packageName != context.packageName) return "wrong_package"
        val mine = pm.getPackageInfo(context.packageName, flags)
        val newer = if (Build.VERSION.SDK_INT >= 28) file.longVersionCode > mine.longVersionCode else file.versionCode > mine.versionCode
        if (!newer) return "not_newer"
        val own = certs(mine)
        // Neue APK muss den aktuellen Schlüssel der App enthalten (Android prüft das beim Installieren ohnehin).
        if (own.isEmpty() || certs(file).intersect(own).isEmpty()) return "signature"
        return null
    }

    suspend fun install(context: Context, apk: File) = withContext(Dispatchers.IO) {
        _result.value = null
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; session.fsync(out) }
            val intent = Intent(context, UpdateReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(PendingIntent.getBroadcast(context, id, intent, flags).intentSender)
        }
    }

    internal fun report(r: InstallResult) { _result.value = r }
}

/** Rückmeldung von Android zur Installation. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                UpdateInstaller.report(InstallResult.WaitingForUser)
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // App wird ersetzt und neu gestartet
            else -> UpdateInstaller.report(InstallResult.Failed(
                intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Status $status"))
        }
    }
}
