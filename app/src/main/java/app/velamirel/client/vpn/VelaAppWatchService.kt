package app.velamirel.client.vpn

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.velamirel.client.R
import app.velamirel.client.core.VelaNative
import app.velamirel.client.settings.VelaSettingsStore
import app.velamirel.client.settings.VelaTuningSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Starts the VPN when one of the user-selected apps comes to the foreground. */
class VelaAppWatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watchJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        if (!shouldRun(this, VelaSettingsStore.load(applicationContext))) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (watchJob?.isActive != true) watchJob = scope.launch { watch() }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun CoroutineScope.watch() {
        val usage = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        val selfPackage = packageName
        var state = AppTriggerState()
        var lastProcessedMs = System.currentTimeMillis() - VelaAppTriggerLogic.LOOKBACK_MS
        var launchRetries = 0
        while (isActive) {
            if (!power.isInteractive) {
                delay(VelaAppTriggerLogic.IDLE_POLL_MS)
                continue
            }
            val tuning = VelaSettingsStore.load(applicationContext)
            if (!shouldRun(this@VelaAppWatchService, tuning)) {
                stopSelf()
                return
            }
            val now = System.currentTimeMillis()
            val from = (lastProcessedMs - VelaAppTriggerLogic.EVENT_OVERLAP_MS).coerceAtLeast(0L)
            val resumed = readResumeEvents(usage, from, now)
            lastProcessedMs = now
            val latest = VelaAppTriggerLogic.latestResumed(resumed)
            val (nextState, triggerPkg) = VelaAppTriggerLogic.advance(
                state = state,
                latestResumed = latest,
                selectedPackages = tuning.vpnTriggerPackages,
                selfPackage = selfPackage,
                vpnRunning = VelaVpnService.isRunning.value,
            )
            state = nextState
            if (triggerPkg != null) {
                VelaNative.appendHostLog("vpn", "app trigger: opening $triggerPkg")
                val started = startVpn(tuning, triggerPkg)
                if (started) {
                    launchRetries = 0
                } else if (launchRetries < VelaAppTriggerLogic.MAX_LAUNCH_RETRIES) {
                    launchRetries++
                    state = VelaAppTriggerLogic.rearmFailedAttempt(state)
                    delay(VelaAppTriggerLogic.RETRY_AFTER_FAILURE_MS)
                    continue
                } else {
                    launchRetries = 0
                }
            }
            delay(VelaAppTriggerLogic.ACTIVE_POLL_MS)
        }
    }

    private fun readResumeEvents(
        usage: UsageStatsManager,
        fromMs: Long,
        toMs: Long,
    ): List<AppResumeEvent> {
        val out = ArrayList<AppResumeEvent>()
        val events = runCatching { usage.queryEvents(fromMs, toMs) }.getOrNull() ?: return out
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            // MOVE_TO_FOREGROUND is deprecated since API 29 but keeps the same value as
            // ACTIVITY_RESUMED (1) and stays available down to minSdk 24.
            @Suppress("DEPRECATION")
            if (event.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
            val pkg = event.packageName ?: continue
            out.add(AppResumeEvent(pkg, event.timeStamp))
        }
        return out
    }

    /** Returns true when the start request is handled (started or permanently blocked). */
    private fun startVpn(tuning: VelaTuningSettings, pkg: String): Boolean {
        if (VelaVpnService.isRunning.value || tuning.vpnMode == "proxy") return true
        // Consent can only be granted from the UI; without it there is nothing to start.
        if (VpnService.prepare(this) != null) {
            VelaNative.appendHostLog("vpn", "app trigger: VPN consent is missing for $pkg")
            return true
        }
        return try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, VelaVpnService::class.java).setAction(VelaVpnService.ACTION_START),
            )
            true
        } catch (t: Throwable) {
            VelaNative.appendHostLog(
                "vpn",
                "app trigger failed for $pkg: ${t.javaClass.simpleName}: ${t.message}",
            )
            false
        }
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.trigger_title),
                NotificationManager.IMPORTANCE_MIN,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vela_notification)
            .setContentTitle(getString(R.string.trigger_title))
            .setContentText(getString(R.string.trigger_notification))
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1003
        private const val CHANNEL_ID = "vela_app_trigger"

        fun hasUsageAccess(context: Context): Boolean {
            val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            @Suppress("DEPRECATION")
            val mode = ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
            return mode == AppOpsManager.MODE_ALLOWED
        }

        private fun shouldRun(context: Context, tuning: VelaTuningSettings): Boolean =
            tuning.vpnTriggerEnabled && tuning.vpnTriggerPackages.isNotEmpty() && hasUsageAccess(context)

        /** Starts or stops the watcher to match the saved settings. */
        fun sync(context: Context, tuning: VelaTuningSettings = VelaSettingsStore.load(context)) {
            val intent = Intent(context, VelaAppWatchService::class.java)
            if (shouldRun(context, tuning)) {
                runCatching { ContextCompat.startForegroundService(context, intent) }
            } else {
                context.stopService(intent)
            }
        }
    }
}
