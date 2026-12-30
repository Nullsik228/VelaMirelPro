package app.velamirel.client.vpn

/** One app-resume event from UsageStatsManager, kept pure so it can be unit-tested. */
data class AppResumeEvent(val packageName: String, val timestampMs: Long)

data class AppTriggerState(
    val foreground: String? = null,
    val attemptedFor: String? = null,
)

/**
 * Pure state machine that starts the VPN when a user-selected app comes to the foreground.
 *
 * Only the newest resume event in the queried window is used, so a missed poll or a late event
 * still resolves to the app that is actually in front. Re-entering a selected app re-arms the
 * trigger; a manual VPN stop inside the same app is respected until the user leaves it.
 */
object VelaAppTriggerLogic {
    const val LOOKBACK_MS = 60_000L
    const val EVENT_OVERLAP_MS = 5_000L
    const val ACTIVE_POLL_MS = 750L
    const val IDLE_POLL_MS = 3_000L
    const val RETRY_AFTER_FAILURE_MS = 3_000L
    const val MAX_LAUNCH_RETRIES = 2

    /** System UI events do not mean that the user opened or closed an app. */
    private val IGNORED_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.keyguard",
    )

    fun latestResumed(events: List<AppResumeEvent>): AppResumeEvent? =
        events.asSequence()
            .filter { it.packageName.isNotBlank() && it.packageName !in IGNORED_PACKAGES }
            .maxByOrNull { it.timestampMs }

    /**
     * Applies the newest resume event and decides whether the VPN must start now.
     * Returns the next state together with the package to trigger (or null).
     */
    fun advance(
        state: AppTriggerState,
        latestResumed: AppResumeEvent?,
        selectedPackages: Set<String>,
        selfPackage: String,
        vpnRunning: Boolean,
    ): Pair<AppTriggerState, String?> {
        var next = state
        val pkg = latestResumed?.packageName
        if (!pkg.isNullOrBlank() && pkg != next.foreground) {
            next = AppTriggerState(foreground = pkg, attemptedFor = null)
        }
        val current = next.foreground
        val trigger = current != null &&
            current != selfPackage &&
            current in selectedPackages &&
            next.attemptedFor != current &&
            !vpnRunning
        if (!trigger) return next to null
        return next.copy(attemptedFor = current) to current
    }

    /** Allows one more launch attempt while the same app stays in front. */
    fun rearmFailedAttempt(state: AppTriggerState): AppTriggerState =
        state.copy(attemptedFor = null)
}
