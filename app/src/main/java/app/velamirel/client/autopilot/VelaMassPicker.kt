package app.velamirel.client.autopilot

import app.velamirel.client.core.VelaNative
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class MassPickState(
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val current: String = "",
    val best: PickScore? = null,
    val top: List<PickScore> = emptyList(),
    val failed: Boolean = false,
    val error: String? = null,
)

/**
 * Three-stage search:
 * 1. Screen every candidate on an evenly spread sample (all critical hosts included).
 * 2. Re-test the best finalists on all 100 hosts.
 * 3. Re-check the elite on critical hosts several times to prefer stable strategies.
 *
 * Candidates are probed concurrently (bounded), so the whole run is much faster than a
 * sequential scan while the native probe keeps its own per-host concurrency.
 */
object VelaMassPicker {
    private const val PROBE_TIMEOUT_MS = 15_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val _state = MutableStateFlow(MassPickState())
    val state: StateFlow<MassPickState> = _state.asStateFlow()

    fun start(candidates: List<PickCandidate>, isMobile: Boolean) {
        if (job?.isActive == true || candidates.isEmpty()) return
        val all = VelaMassPickerLogic.TARGETS
        val sample = VelaMassPickerLogic.screeningSample(all)
        val critical = all.filter { it in VelaMassPickerLogic.CRITICAL_TARGETS }
        val finalCount = minOf(VelaMassPickerLogic.FINALISTS, candidates.size)
        val eliteCount = minOf(VelaMassPickerLogic.ELITES, finalCount)
        val total = candidates.size * chunks(sample) +
            finalCount * chunks(all) +
            eliteCount * VelaMassPickerLogic.STABILITY_ROUNDS * chunks(critical)
        _state.value = MassPickState(running = true, total = total)
        job = scope.launch {
            try {
                val sem = Semaphore(if (isMobile) 2 else 3)
                val screened = candidates.map { candidate ->
                    async { sem.withPermit { measure(candidate, sample, isMobile) } }
                }.awaitAll()
                val finalists = VelaMassPickerLogic.rank(screened)
                    .take(finalCount)
                    .map { it.candidate }
                val full = finalists.map { candidate ->
                    async { sem.withPermit { measure(candidate, all, isMobile) } }
                }.awaitAll()
                val elites = VelaMassPickerLogic.rank(full).take(eliteCount)
                val confirmed = elites.map { base ->
                    async { sem.withPermit { confirm(base, critical, isMobile) } }
                }.awaitAll()
                val top = VelaMassPickerLogic.rank(confirmed)
                    .filter { it.passed > 0 }
                    .take(3)
                ensureActive()
                _state.update {
                    it.copy(
                        running = false,
                        best = top.firstOrNull(),
                        top = top,
                        failed = top.isEmpty(),
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        running = false,
                        failed = true,
                        error = t.message ?: t.javaClass.simpleName,
                    )
                }
            }
        }
    }

    /** Takes effect after the probe batch already in flight returns. */
    fun cancel() {
        job?.cancel()
        job = null
        _state.value = MassPickState()
    }

    private fun chunks(hosts: List<String>): Int =
        (hosts.size + VelaMassPickerLogic.CHUNK_SIZE - 1) / VelaMassPickerLogic.CHUNK_SIZE

    private data class HostProbeResult(
        val passed: Int,
        val criticalPassed: Int,
        val rttSum: Long,
        val rttCount: Int,
    )

    private suspend fun CoroutineScope.measure(
        candidate: PickCandidate,
        hosts: List<String>,
        isMobile: Boolean,
    ): PickScore {
        _state.update { it.copy(current = candidate.name) }
        val res = probeHosts(candidate, hosts, isMobile)
        val avg = if (res.rttCount > 0) (res.rttSum / res.rttCount).toInt() else 0
        return PickScore(
            candidate = candidate,
            passed = res.passed,
            total = hosts.size,
            avgRttMs = avg,
            criticalPassed = res.criticalPassed,
            criticalTotal = hosts.count { it in VelaMassPickerLogic.CRITICAL_TARGETS },
        )
    }

    private suspend fun CoroutineScope.confirm(
        base: PickScore,
        critical: List<String>,
        isMobile: Boolean,
    ): PickScore {
        var stabilityPassed = 0
        var stabilityTotal = 0
        var rttSum = if (base.avgRttMs > 0) base.avgRttMs.toLong() * base.passed else 0L
        var rttCount = if (base.avgRttMs > 0) base.passed else 0
        repeat(VelaMassPickerLogic.STABILITY_ROUNDS) {
            val res = probeHosts(base.candidate, critical, isMobile)
            stabilityPassed += res.passed
            stabilityTotal += critical.size
            rttSum += res.rttSum
            rttCount += res.rttCount
        }
        val avg = if (rttCount > 0) (rttSum / rttCount).toInt() else base.avgRttMs
        return base.copy(
            avgRttMs = avg,
            stabilityPassed = stabilityPassed,
            stabilityTotal = stabilityTotal,
        )
    }

    private suspend fun CoroutineScope.probeHosts(
        candidate: PickCandidate,
        hosts: List<String>,
        isMobile: Boolean,
    ): HostProbeResult {
        var passed = 0
        var criticalPassed = 0
        var rttSum = 0L
        var rttCount = 0
        for (chunk in hosts.chunked(VelaMassPickerLogic.CHUNK_SIZE)) {
            ensureActive()
            _state.update { it.copy(current = candidate.name) }
            val result = VelaNative.probeCustomDpiStrategy(
                candidate.args,
                isMobile,
                PROBE_TIMEOUT_MS,
                chunk,
            )
            ensureActive()
            // The native probe may add observed video hosts; count only the requested ones.
            val ok = result?.domains.orEmpty().filter { it.ok && it.host in chunk }
            passed += ok.size
            for (item in ok) {
                if (item.host in VelaMassPickerLogic.CRITICAL_TARGETS) criticalPassed++
                if (item.rttMs > 0) {
                    rttSum += item.rttMs
                    rttCount++
                }
            }
            _state.update { it.copy(done = it.done + 1) }
        }
        return HostProbeResult(passed, criticalPassed, rttSum, rttCount)
    }
}
