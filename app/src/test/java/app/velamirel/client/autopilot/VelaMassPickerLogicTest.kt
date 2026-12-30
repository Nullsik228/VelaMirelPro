package app.velamirel.client.autopilot

import app.velamirel.client.dpi.DpiStrategyCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VelaMassPickerLogicTest {
    @Test
    fun targetsAndScreeningSampleCoverCriticalHosts() {
        assertTrue("expected 100 targets, got ${VelaMassPickerLogic.TARGETS.size}", VelaMassPickerLogic.TARGETS.size >= 100)
        assertEquals(VelaMassPickerLogic.TARGETS.size, VelaMassPickerLogic.TARGETS.distinct().size)
        val sample = VelaMassPickerLogic.screeningSample()
        assertEquals(VelaMassPickerLogic.SCREEN_SAMPLE_SIZE, sample.size)
        assertTrue(sample.containsAll(VelaMassPickerLogic.CRITICAL_TARGETS))
        for (host in VelaMassPickerLogic.CRITICAL_TARGETS) {
            assertTrue("$host missing from TARGETS", host in VelaMassPickerLogic.TARGETS)
        }
    }

    @Test
    fun candidatesExpandWithRescueSniAndRecipesAndStayValid() {
        val templates = DpiStrategyCatalog.BUILT_IN_TEMPLATES.map {
            PickCandidate(it.nameRu, it.args)
        }
        val candidates = VelaMassPickerLogic.buildCandidates(
            templates,
            listOf("storage.yandex.net", "vk.com", "storage.yandex.net", " "),
        )
        assertTrue("pool too small: ${candidates.size}", candidates.size >= templates.size + 8)
        assertTrue(candidates.size <= VelaMassPickerLogic.MAX_CANDIDATES)
        assertEquals(candidates.size, candidates.map { it.args }.distinct().size)
        assertTrue(candidates.any { it.name.endsWith("· 16K") })
        assertTrue(candidates.any { it.name.endsWith("· storage.yandex.net") })
        assertTrue(candidates.any { it.name.endsWith("· vk.com") })
        assertFalse(candidates.any { it.args.split(' ').contains("-H") })
        for (candidate in candidates) {
            val res = DpiStrategyCatalog.validateByeDpiStrategy(candidate.args)
            assertTrue("invalid candidate ${candidate.name}: ${res.error}", res.ok)
            assertTrue("${candidate.name} has no groups", res.groupCount >= 1)
        }
    }

    @Test
    fun rankWeightsCriticalHostsAndStabilityThenLatency() {
        val fastFragile = PickScore(
            candidate = PickCandidate("fast-fragile", "-r1+s"),
            passed = 98,
            total = 100,
            avgRttMs = 40,
            criticalPassed = 8,
            criticalTotal = 12,
            stabilityPassed = 18,
            stabilityTotal = 24,
        )
        val solid = PickScore(
            candidate = PickCandidate("solid", "-r1+s -s0+sm"),
            passed = 97,
            total = 100,
            avgRttMs = 70,
            criticalPassed = 12,
            criticalTotal = 12,
            stabilityPassed = 24,
            stabilityTotal = 24,
        )
        val weak = PickScore(
            candidate = PickCandidate("weak", "-s1"),
            passed = 60,
            total = 100,
            avgRttMs = 20,
        )
        val dead = PickScore(PickCandidate("dead", "-s1 -q1"), passed = 0, total = 100, avgRttMs = 0)
        val ranked = VelaMassPickerLogic.rank(listOf(dead, weak, fastFragile, solid))
        assertEquals("solid", ranked[0].candidate.name)
        assertEquals("fast-fragile", ranked[1].candidate.name)
        assertEquals("weak", ranked[2].candidate.name)
        assertEquals("dead", ranked[3].candidate.name)
    }

    @Test
    fun emptyScoresRankToEmpty() {
        assertTrue(VelaMassPickerLogic.rank(emptyList()).isEmpty())
    }
}
