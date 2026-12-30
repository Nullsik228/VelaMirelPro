package app.velamirel.client.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VelaAppTriggerLogicTest {
    private val self = "app.velamirel.client"
    private val selected = setOf("com.google.android.youtube", "org.telegram.messenger")

    @Test
    fun latestResumedPicksNewestEventAndIgnoresSystemUi() {
        val events = listOf(
            AppResumeEvent("com.google.android.youtube", 100),
            AppResumeEvent("com.android.systemui", 200),
            AppResumeEvent("com.android.launcher3", 150),
        )
        assertEquals("com.android.launcher3", VelaAppTriggerLogic.latestResumed(events)?.packageName)
        assertNull(VelaAppTriggerLogic.latestResumed(emptyList()))
        assertNull(VelaAppTriggerLogic.latestResumed(listOf(AppResumeEvent("com.android.systemui", 1))))
    }

    @Test
    fun selectedAppTriggersOncePerForegroundEntry() {
        val start = AppTriggerState(foreground = "com.android.launcher3")
        val (state, trigger) = VelaAppTriggerLogic.advance(
            state = start,
            latestResumed = AppResumeEvent("com.google.android.youtube", 10),
            selectedPackages = selected,
            selfPackage = self,
            vpnRunning = false,
        )
        assertEquals("com.google.android.youtube", trigger)
        assertEquals("com.google.android.youtube", state.foreground)
        assertEquals("com.google.android.youtube", state.attemptedFor)

        // Same app, next poll: no repeated launch.
        val (sameState, second) = VelaAppTriggerLogic.advance(
            state = state,
            latestResumed = AppResumeEvent("com.google.android.youtube", 11),
            selectedPackages = selected,
            selfPackage = self,
            vpnRunning = false,
        )
        assertNull(second)
        assertEquals(state, sameState)

        // Leave to a non-selected app, then return: trigger again.
        val (leftState, leftTrigger) = VelaAppTriggerLogic.advance(
            state = sameState,
            latestResumed = AppResumeEvent("com.android.launcher3", 20),
            selectedPackages = selected,
            selfPackage = self,
            vpnRunning = false,
        )
        assertNull(leftTrigger)
        val (_, back) = VelaAppTriggerLogic.advance(
            state = leftState,
            latestResumed = AppResumeEvent("com.google.android.youtube", 30),
            selectedPackages = selected,
            selfPackage = self,
            vpnRunning = false,
        )
        assertEquals("com.google.android.youtube", back)
    }

    @Test
    fun unselectedSelfAndRunningVpnNeverTrigger() {
        val base = AppTriggerState()
        val (_, unselected) = VelaAppTriggerLogic.advance(
            state = base,
            latestResumed = AppResumeEvent("com.android.chrome", 1),
            selectedPackages = selected,
            selfPackage = self,
            vpnRunning = false,
        )
        assertNull(unselected)

        val (_, own) = VelaAppTriggerLogic.advance(
            state = base,
            latestResumed = AppResumeEvent(self, 1),
            selectedPackages = selected + self,
            selfPackage = self,
            vpnRunning = false,
        )
        assertNull(own)

        val (_, running) = VelaAppTriggerLogic.advance(
            state = base,
            latestResumed = AppResumeEvent("com.google.android.youtube", 1),
            selectedPackages = selected,
            selfPackage = self,
            vpnRunning = true,
        )
        assertNull(running)
    }

    @Test
    fun failedAttemptCanBeRearmedButSuccessfulAttemptStaysQuiet() {
        val (state, trigger) = VelaAppTriggerLogic.advance(
            state = AppTriggerState(),
            latestResumed = AppResumeEvent("org.telegram.messenger", 5),
            selectedPackages = selected,
            selfPackage = self,
            vpnRunning = false,
        )
        assertEquals("org.telegram.messenger", trigger)
        val rearmed = VelaAppTriggerLogic.rearmFailedAttempt(state)
        val (_, retry) = VelaAppTriggerLogic.advance(
            state = rearmed,
            latestResumed = AppResumeEvent("org.telegram.messenger", 6),
            selectedPackages = selected,
            selfPackage = self,
            vpnRunning = false,
        )
        assertEquals("org.telegram.messenger", retry)
    }
}
