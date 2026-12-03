package com.wadjinny.adbwarden.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wadjinny.adbwarden.Core

/**
 * Asks the user to grant what the consent prompt needs. Shown while "display over other apps" or
 * notifications are missing; urgent when both are, since then agents cannot ask at all.
 */
@Composable
fun PromptPermissionsCard(core: Core, onOpenSetup: () -> Unit, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    val blockedAt by core.promptBlockedAt.collectAsState()
    val missing = remember(tick, blockedAt) { core.promptBlockers() }
    if (missing.isEmpty()) return
    val both = missing.size == 2
    val names = missing.map { if (it == "overlay") "Display over other apps" else "Notifications" }
    SoftCard(modifier) {
        CardTitle(Icons.Filled.Warning, if (both) t.errFg else t.amber, if (both) "Agents can't ask you" else "Permission needed") {
            StatusPill(if (both) "Blocked" else "Limited", if (both) Status.Err else Status.Warn)
        }
        SectionGap(8.dp)
        Body(
            when {
                both && blockedAt > 0 -> "A request for control was refused at ${formatTime(blockedAt)} because ADB Warden can't show the consent prompt. "
                both -> "ADB Warden can't show the consent prompt, so requests for control are refused. "
                missing[0] == "overlay" -> "Requests only arrive as a notification; they can't open full screen. "
                else -> "Requests open on screen, but with no notification you get no sound and nothing to come back to if you miss one. "
            } + "Allow ${names.joinToString(" and ")} in Setup."
        )
        SectionGap()
        PrimaryButton("Open Setup", Modifier.fillMaxWidth(), onClick = onOpenSetup)
    }
}
