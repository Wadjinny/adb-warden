package com.wadjinny.adbwarden.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wadjinny.adbwarden.Core
import com.wadjinny.adbwarden.InstallState

/** "Update available" card with the download → install flow. Shows nothing while the app is current and idle. */
@Composable
fun UpdateCard(core: Core, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    val ctx = LocalContext.current
    val u = core.updater
    val latest by u.latest.collectAsState()
    val install by u.install.collectAsState()
    val session by core.session.collectAsState()
    // Back from the "install unknown apps" screen with the permission granted: carry on.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (u.install.value == InstallState.NeedsPermission && ctx.packageManager.canRequestPackageInstalls()) {
            u.dismissError(); u.downloadAndInstall()
        }
    }
    val avail = u.available(latest) ?: return
    SoftCard(modifier) {
        CardTitle(Icons.Filled.Build, t.indigo, "Update available") { StatusPill(avail.version, Status.Progress) }
        SectionGap(8.dp)
        when (val st = install) {
            is InstallState.Downloading -> {
                Body("Downloading ADB Warden ${st.version}…")
                SectionGap(8.dp)
                val f = st.fraction
                if (f != null) LinearProgressIndicator(progress = { f }, Modifier.fillMaxWidth(), color = t.indigo, trackColor = t.g100)
                else LinearProgressIndicator(Modifier.fillMaxWidth(), color = t.indigo, trackColor = t.g100)
            }
            InstallState.Installing -> Body("Handing the update to Android…")
            is InstallState.NeedsConfirm -> {
                Body("Downloaded. Confirm the install in Android's prompt. The app restarts by itself afterwards.")
                SectionGap()
                PrimaryButton("Install now", Modifier.fillMaxWidth()) { runCatching { ctx.startActivity(st.confirm) } }
            }
            InstallState.NeedsPermission -> {
                Body("Allow ADB Warden to install updates (Android asks once), then come back and tap Update again.")
                SectionGap()
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PrimaryButton("Allow") { ctx.startActivity(u.permissionIntent()) }
                    SecondaryButton("Update") { u.dismissError(); u.downloadAndInstall() }
                }
            }
            is InstallState.Failed -> {
                Body(st.message, color = t.errFg)
                SectionGap()
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PrimaryButton("Try again") { u.dismissError(); u.downloadAndInstall() }
                    SecondaryButton("Release page") { openUrl(ctx, avail.pageUrl) }
                }
            }
            InstallState.Idle -> {
                Body("Version ${avail.version} is out (this phone has ${u.currentVersion}). Update the computers too: run adb-warden update on each.")
                if (session != null) {
                    SectionGap(8.dp)
                    Caption("Installing restarts the app and ends the agent's session. Wait until it is done.")
                }
                SectionGap()
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PrimaryButton("Update", enabled = session == null) { u.downloadAndInstall() }
                    SecondaryButton("What's new") { openUrl(ctx, avail.pageUrl) }
                }
            }
        }
    }
}

fun openUrl(ctx: android.content.Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
