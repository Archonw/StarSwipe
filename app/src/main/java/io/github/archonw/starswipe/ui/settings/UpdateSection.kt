package io.github.archonw.starswipe.ui.settings

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.archonw.starswipe.BuildConfig
import io.github.archonw.starswipe.R
import io.github.archonw.starswipe.ui.container
import io.github.archonw.starswipe.ui.factory
import io.github.archonw.starswipe.update.InstallResult
import io.github.archonw.starswipe.update.Release
import io.github.archonw.starswipe.update.UpdateChecker
import io.github.archonw.starswipe.update.UpdateInstaller
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

sealed interface UpdateUi {
    data object Idle : UpdateUi
    data object Checking : UpdateUi
    data object UpToDate : UpdateUi
    data class Available(val release: Release) : UpdateUi
    data class NeedsPermission(val release: Release) : UpdateUi
    data class Downloading(val release: Release, val done: Long) : UpdateUi
    data object Installing : UpdateUi
    data class Error(val reason: Int, val detail: String? = null) : UpdateUi
}

class UpdateViewModel(private val app: Application, http: OkHttpClient) : ViewModel() {
    private val checker = UpdateChecker(http)
    val ui = MutableStateFlow<UpdateUi>(UpdateUi.Idle)
    private var job: Job? = null

    init {
        viewModelScope.launch {
            UpdateInstaller.result.collect { r ->
                if (r is InstallResult.Failed && ui.value is UpdateUi.Installing) ui.value = UpdateUi.Error(R.string.update_failed, r.message)
            }
        }
    }

    fun check() {
        job?.cancel()
        job = viewModelScope.launch {
            ui.value = UpdateUi.Checking
            ui.value = try {
                val r = checker.latest()
                when {
                    r == null -> UpdateUi.Error(R.string.update_no_apk)
                    UpdateChecker.isNewer(r.version, BuildConfig.VERSION_NAME) -> UpdateUi.Available(r)
                    else -> UpdateUi.UpToDate
                }
            } catch (e: Exception) { UpdateUi.Error(R.string.update_failed, e.message) }
        }
    }

    fun install(release: Release) {
        if (!UpdateInstaller.canInstall(app)) { ui.value = UpdateUi.NeedsPermission(release); return }
        job?.cancel()
        job = viewModelScope.launch {
            val dir = File(app.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
            val apk = File(dir, "StarSwipe-${release.version}.apk")
            try {
                ui.value = UpdateUi.Downloading(release, 0)
                checker.download(release, apk) { ui.value = UpdateUi.Downloading(release, it) }
                when (UpdateInstaller.check(app, apk)) {
                    null -> { ui.value = UpdateUi.Installing; UpdateInstaller.install(app, apk) }
                    "signature" -> { apk.delete(); ui.value = UpdateUi.Error(R.string.update_signature) }
                    "not_newer" -> { apk.delete(); ui.value = UpdateUi.UpToDate }
                    else -> { apk.delete(); ui.value = UpdateUi.Error(R.string.update_failed, "APK") }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { ui.value = UpdateUi.Error(R.string.update_failed, e.message) }
        }
    }
}

/** Einstellungen → App-Update (nur GitHub-Variante). */
@Composable
fun UpdateSection() {
    if (!BuildConfig.SELF_UPDATE) return
    val c = container()
    val ctx = LocalContext.current
    val vm: UpdateViewModel = viewModel(factory = factory { UpdateViewModel(ctx.applicationContext as Application, c.http) })
    val ui by vm.ui.collectAsState()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.update_header), style = MaterialTheme.typography.titleMedium)
        when (val u = ui) {
            UpdateUi.Idle -> {}
            UpdateUi.Checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Text("  " + stringResource(R.string.update_checking))
            }
            UpdateUi.UpToDate -> Text(stringResource(R.string.update_up_to_date, BuildConfig.VERSION_NAME))
            is UpdateUi.Available -> {
                Text(stringResource(R.string.update_available, u.release.version, BuildConfig.VERSION_NAME))
                if (u.release.notes.isNotBlank()) Text(u.release.notes.lines().filterNot { it.startsWith("**Signing") }
                    .joinToString("\n").substringBefore("### Install").trim(), style = MaterialTheme.typography.bodySmall)
                Button(onClick = { vm.install(u.release) }) { Text(stringResource(R.string.update_install)) }
            }
            is UpdateUi.NeedsPermission -> {
                Text(stringResource(R.string.update_permission), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { ctx.startActivity(UpdateInstaller.permissionIntent(ctx)) }) { Text(stringResource(R.string.update_permission_button)) }
                Button(onClick = { vm.install(u.release) }) { Text(stringResource(R.string.update_install)) }
            }
            is UpdateUi.Downloading -> {
                val total = u.release.apkSize.coerceAtLeast(1)
                Text(stringResource(R.string.update_downloading, (u.done * 100 / total).toInt()))
                LinearProgressIndicator(progress = { (u.done.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
            UpdateUi.Installing -> Text(stringResource(R.string.update_confirm))
            is UpdateUi.Error -> Text(stringResource(u.reason) + (u.detail?.let { " ($it)" } ?: ""),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        if (ui !is UpdateUi.Checking && ui !is UpdateUi.Downloading && ui !is UpdateUi.Available && ui !is UpdateUi.NeedsPermission)
            OutlinedButton(onClick = { vm.check() }) { Text(stringResource(R.string.update_check)) }
    }
}
