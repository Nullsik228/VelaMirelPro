package app.velamirel.client.autopilot

import app.velamirel.client.core.VelaNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class MassPickState(
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val current: String = "",
    val best: PickScore? = null,
    val failed: Boolean = false,
)

/** Two-stage search: screen every candidate on 20 hosts, then re-test the best ones on all 100. */
object VelaMassPicker {
    private const val PROBE_TIMEOUT_MS = 20_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val _state = MutableStateFlow(MassPickState())
    val state: StateFlow<MassPickState> = _state.asStateFlow()

    fun start(candidates: List<PickCandidate>, isMobile: Boolean) {
        if (job?.isActive == true || candidates.isEmpty()) return
        val sample = VelaMassPickerLogic.screeningSample()
        val all = VelaMassPickerLogic.TARGETS
        val finalists = minOf(VelaMassPickerLogic.FINALISTS, candidates.size)
        val steps = candidates.size * chunks(sample) + finalists * chunks(all)
        _state.value = MassPickState(running = true, total = steps)
        job = scope.launch {
            val screened = candidates.map { score(it, sample, isMobile) }
            val top = VelaMassPickerLogic.rank(screened).take(finalists)
            val full = top.map { score(it.candidate, all, isMobile) }
            val best = VelaMassPickerLogic.rank(full).firstOrNull()?.takeIf { it.passed > 0 }
            _state.value = _state.value.copy(running = false, best = best, failed = best == null)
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

    private suspend fun CoroutineScope.score(
        candidate: PickCandidate,
        hosts: List<String>,
        isMobile: Boolean,
    ): PickScore {
        var passed = 0
        var rttSum = 0L
        var rttCount = 0
        for (chunk in hosts.chunked(VelaMassPickerLogic.CHUNK_SIZE)) {
            ensureActive()
            _state.value = _state.value.copy(current = candidate.name)
            val result = VelaNative.probeCustomDpiStrategy(candidate.args, isMobile, PROBE_TIMEOUT_MS, chunk)
            ensureActive()
            // The native probe may add observed video hosts; count only the requested ones.
            val ok = result?.domains.orEmpty().filter { it.ok && it.host in chunk }
            passed += ok.size
            ok.filter { it.rttMs > 0 }.forEach { rttSum += it.rttMs; rttCount++ }
            _state.value = _state.value.copy(done = _state.value.done + 1)
        }
        val avg = if (rttCount > 0) (rttSum / rttCount).toInt() else 0
        return PickScore(candidate, passed, hosts.size, avg)
    }
}
