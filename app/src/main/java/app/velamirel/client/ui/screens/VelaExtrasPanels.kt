package app.velamirel.client.ui.screens

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.velamirel.client.R
import app.velamirel.client.autopilot.PickCandidate
import app.velamirel.client.autopilot.PickScore
import app.velamirel.client.autopilot.VelaMassPicker
import app.velamirel.client.autopilot.VelaMassPickerLogic
import app.velamirel.client.dpi.DpiStrategyCatalog
import app.velamirel.client.dpi.VelaDpiProxyController
import app.velamirel.client.settings.VelaTuningSettings
import app.velamirel.client.ui.mirrly.MirrlyActionRow
import app.velamirel.client.ui.mirrly.MirrlyExpandableEditorRow
import app.velamirel.client.ui.mirrly.MirrlyGroupCard
import app.velamirel.client.ui.mirrly.MirrlyGroupHeader
import app.velamirel.client.ui.mirrly.MirrlyHairlineDivider
import app.velamirel.client.ui.mirrly.MirrlyInlineHint
import app.velamirel.client.ui.mirrly.MirrlySwitchRow
import app.velamirel.client.vpn.VelaAppWatchService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Custom decoy SNI list and the 100-site strategy picker. */
@Composable
internal fun VelaSniAndPickerPanel(
    tuning: VelaTuningSettings,
    isMobile: Boolean,
    onSaveTuning: (VelaTuningSettings) -> Unit,
) {
    val state by VelaMassPicker.state.collectAsState()
    Column(modifier = Modifier.fillMaxWidth()) {
        MirrlyGroupHeader(title = stringResource(R.string.sni_header))
        MirrlyGroupCard {
            MirrlySwitchRow(
                iconRes = R.drawable.ic_vela_dpi,
                title = stringResource(R.string.sni_title),
                subtitle = stringResource(R.string.sni_help),
                checked = tuning.customSniEnabled,
                onCheckedChange = { onSaveTuning(tuning.copy(customSniEnabled = it)) },
            )
            if (tuning.customSniEnabled) {
                MirrlyHairlineDivider()
                MirrlyExpandableEditorRow(
                    iconRes = R.drawable.ic_vela_dns,
                    title = stringResource(R.string.sni_list_title),
                    summaryValue = tuning.customSniList.ifBlank { "—" },
                    initialValue = tuning.customSniList,
                    placeholder = "yandex.ru, vk.ru",
                    onSave = { onSaveTuning(tuning.copy(customSniList = it)) },
                )
            }
            MirrlyHairlineDivider()
            MirrlyActionRow(
                iconRes = R.drawable.ic_vela_autopilot,
                title = stringResource(if (state.running) R.string.pick_cancel else R.string.pick_start),
                subtitle = when {
                    state.running -> "${state.done}/${state.total} · ${state.current}"
                    state.failed -> stringResource(R.string.pick_failed) +
                        (state.error?.let { " ($it)" } ?: "")
                    else -> stringResource(R.string.pick_help)
                },
                onClick = {
                    if (state.running) {
                        VelaMassPicker.cancel()
                    } else {
                        val templates = buildList {
                            DpiStrategyCatalog.BUILT_IN_TEMPLATES.forEach {
                                add(PickCandidate(it.nameRu, it.args))
                            }
                            tuning.savedDpiStrategies.forEach {
                                add(PickCandidate(it.name, it.args))
                            }
                            if (VelaDpiProxyController.isManualCustomStrategyActive(tuning, isMobile)) {
                                val currentArgs = VelaDpiProxyController.effectiveCustomArgs(tuning, isMobile)
                                val currentName = VelaDpiProxyController.effectiveStrategyName(tuning, isMobile)
                                    .ifBlank { "Manual" }
                                if (currentArgs.isNotBlank()) add(PickCandidate(currentName, currentArgs))
                            }
                        }
                        val snis = buildList {
                            if (tuning.customSniEnabled) {
                                addAll(tuning.customSniList.split(',').map { it.trim() }.filter { it.isNotEmpty() })
                            }
                            if (tuning.whitelistBypassEnabled) {
                                addAll(
                                    VelaDpiProxyController.WHITELIST_DECOY_SNIS
                                        .split(',').map { it.trim() }.filter { it.isNotEmpty() },
                                )
                            }
                        }
                        VelaMassPicker.start(VelaMassPickerLogic.buildCandidates(templates, snis), isMobile)
                    }
                },
            )
            state.top.forEachIndexed { index, score ->
                MirrlyHairlineDivider()
                val title = if (index == 0) {
                    stringResource(R.string.pick_apply)
                } else {
                    stringResource(R.string.pick_apply_named, score.candidate.name)
                }
                val stability = if (score.stabilityTotal > 0) {
                    " · ${score.stabilityPassed}/${score.stabilityTotal}"
                } else {
                    ""
                }
                MirrlyActionRow(
                    iconRes = R.drawable.ic_vela_dpi,
                    title = title,
                    subtitle = "${score.candidate.name}: ${score.passed}/${score.total}, ${score.avgRttMs} ms$stability",
                    onClick = { applyPickedStrategy(tuning, isMobile, score, onSaveTuning) },
                )
            }
        }
    }
}

private fun applyPickedStrategy(
    tuning: VelaTuningSettings,
    isMobile: Boolean,
    score: PickScore,
    onSaveTuning: (VelaTuningSettings) -> Unit,
) {
    val name = "100: ${score.passed}/${score.total}"
    val args = score.candidate.args
    onSaveTuning(
        if (tuning.dpiSplitByNetwork && isMobile) {
            tuning.copy(
                dpiMobileCustomArgs = args,
                dpiMobileManualStrategyActive = true,
                dpiMobileActiveStrategyName = name,
            )
        } else {
            tuning.copy(
                dpiCustomArgs = args,
                dpiManualStrategyActive = true,
                dpiActiveStrategyName = name,
            )
        },
    )
}

/**
 * Foreign traffic limit (50 GB) saver and whitelist (SNI) bypass toggles.
 *
 * The 50 GB limit is counted by foreign IP addresses; a local app cannot make a foreign IP count
 * as Russian, so the saver only removes hidden foreign ad/analytics/tracker requests at DNS level.
 * Whitelist mode bypasses only the L7 SNI check by using allowlisted Russian decoy SNIs; the L3
 * IP allowlist needs a relay inside Russia and cannot be bypassed on the phone alone.
 */
@Composable
internal fun VelaLimitBypassPanel(
    tuning: VelaTuningSettings,
    onSaveTuning: (VelaTuningSettings) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        MirrlyGroupHeader(title = stringResource(R.string.limit_header))
        MirrlyGroupCard {
            MirrlySwitchRow(
                iconRes = R.drawable.ic_vela_dns,
                title = stringResource(R.string.saver_title),
                subtitle = stringResource(R.string.saver_notice),
                checked = tuning.trafficSaverEnabled,
                onCheckedChange = { onSaveTuning(tuning.copy(trafficSaverEnabled = it)) },
            )
            MirrlyInlineHint(visible = tuning.trafficSaverEnabled, text = stringResource(R.string.saver_help))
            MirrlyHairlineDivider()
            MirrlySwitchRow(
                iconRes = R.drawable.ic_vela_dpi,
                title = stringResource(R.string.whitelist_title),
                subtitle = stringResource(R.string.whitelist_notice),
                checked = tuning.whitelistBypassEnabled,
                onCheckedChange = { onSaveTuning(tuning.copy(whitelistBypassEnabled = it)) },
            )
            MirrlyInlineHint(visible = tuning.whitelistBypassEnabled, text = stringResource(R.string.whitelist_help))
        }
    }
}

/** Toggle, permission prompt and app list for starting the VPN when an app is opened. */
@Composable
internal fun VelaAppTriggerPanel(
    tuning: VelaTuningSettings,
    onSaveTuning: (VelaTuningSettings) -> Unit,
) {
    val context = LocalContext.current
    var hasAccess by remember { mutableStateOf(VelaAppWatchService.hasUsageAccess(context)) }
    var showApps by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    // The permission is granted on a system screen, so re-check while this panel is visible.
    LaunchedEffect(tuning.vpnTriggerEnabled) {
        while (tuning.vpnTriggerEnabled) {
            val granted = VelaAppWatchService.hasUsageAccess(context)
            if (granted != hasAccess) hasAccess = granted
            delay(1_000L)
        }
    }
    LaunchedEffect(tuning.vpnTriggerEnabled, tuning.vpnTriggerPackages, hasAccess) {
        VelaAppWatchService.sync(context, tuning)
    }
    LaunchedEffect(showApps) {
        if (showApps && apps.isEmpty()) {
            apps = withContext(Dispatchers.IO) { launchableApps(context) }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        MirrlyGroupHeader(title = stringResource(R.string.trigger_title))
        MirrlyGroupCard {
            MirrlySwitchRow(
                iconRes = R.drawable.ic_vela_warp,
                title = stringResource(R.string.trigger_switch),
                subtitle = stringResource(R.string.trigger_help),
                checked = tuning.vpnTriggerEnabled,
                onCheckedChange = { onSaveTuning(tuning.copy(vpnTriggerEnabled = it)) },
            )
            if (tuning.vpnTriggerEnabled) {
                if (!hasAccess) {
                    MirrlyInlineHint(visible = true, text = stringResource(R.string.trigger_no_access))
                    MirrlyHairlineDivider()
                    MirrlyActionRow(
                        iconRes = R.drawable.ic_vela_settings,
                        title = stringResource(R.string.trigger_grant),
                        trailingChevron = true,
                        onClick = {
                            runCatching { context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                                .onFailure {
                                    Toast.makeText(context, R.string.trigger_no_settings, Toast.LENGTH_LONG).show()
                                }
                        },
                    )
                }
                MirrlyHairlineDivider()
                MirrlyActionRow(
                    iconRes = R.drawable.ic_vela_settings,
                    title = stringResource(R.string.trigger_apps),
                    valueText = tuning.vpnTriggerPackages.size.toString(),
                    onClick = { showApps = !showApps },
                )
                if (showApps) {
                    apps.forEach { (pkg, label) ->
                        MirrlyHairlineDivider()
                        MirrlySwitchRow(
                            iconRes = R.drawable.ic_vela_home,
                            title = label,
                            subtitle = pkg,
                            checked = pkg in tuning.vpnTriggerPackages,
                            onCheckedChange = { on ->
                                val next = if (on) {
                                    tuning.vpnTriggerPackages + pkg
                                } else {
                                    tuning.vpnTriggerPackages - pkg
                                }
                                onSaveTuning(tuning.copy(vpnTriggerPackages = next))
                            },
                        )
                    }
                }
            }
        }
    }
}

private fun launchableApps(context: Context): List<Pair<String, String>> {
    val pm = context.packageManager
    return listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER)
        .flatMap { category ->
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
        }
        .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
        .filter { it.first != context.packageName }
        .distinctBy { it.first }
        .sortedBy { it.second.lowercase() }
}
