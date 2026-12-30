package app.velamirel.client.autopilot

/** One strategy to evaluate. */
data class PickCandidate(val name: String, val args: String)

/** Aggregated result of a candidate over a set of hosts. */
data class PickScore(
    val candidate: PickCandidate,
    val passed: Int,
    val total: Int,
    val avgRttMs: Int,
    val criticalPassed: Int = 0,
    val criticalTotal: Int = 0,
    val stabilityPassed: Int = 0,
    val stabilityTotal: Int = 0,
) {
    /** Weighted coverage: critical hosts and repeated stability checks count extra. */
    val weight: Int
        get() = passed * 10 + criticalPassed * 15 + stabilityPassed * 10
}

/** Pure selection logic of the mass picker (no Android dependencies, unit-testable). */
object VelaMassPickerLogic {
    const val CHUNK_SIZE = 20
    const val FINALISTS = 6
    const val ELITES = 3
    const val STABILITY_ROUNDS = 2
    const val SCREEN_SAMPLE_SIZE = 16
    const val MAX_CANDIDATES = 160
    private const val MAX_SNI_VARIANTS = 4
    private const val PASS_TOLERANCE = 2
    private const val MAX_ARGS_LEN = 1000

    /** Hosts that break most often; they get extra weight in ranking and a repeated check. */
    val CRITICAL_TARGETS: Set<String> = setOf(
        "www.youtube.com",
        "redirector.googlevideo.com",
        "i.ytimg.com",
        "discord.com",
        "gateway.discord.gg",
        "chatgpt.com",
        "claude.ai",
        "www.instagram.com",
        "web.telegram.org",
        "x.com",
        "github.com",
        "rutracker.org",
    )

    val TARGETS: List<String> = """
        www.youtube.com youtubei.googleapis.com i.ytimg.com yt3.ggpht.com redirector.googlevideo.com
        claude.ai api.anthropic.com chatgpt.com api.openai.com gemini.google.com
        grok.com x.ai www.perplexity.ai copilot.microsoft.com huggingface.co
        discord.com gateway.discord.gg cdn.discordapp.com media.discordapp.net www.instagram.com
        i.instagram.com scontent.cdninstagram.com www.facebook.com static.xx.fbcdn.net www.threads.net
        x.com twitter.com pbs.twimg.com video.twimg.com www.linkedin.com
        www.reddit.com www.tiktok.com www.pinterest.com www.snapchat.com bsky.app
        web.telegram.org telegram.org www.whatsapp.com web.whatsapp.com signal.org
        viber.com www.twitch.tv static-cdn.jtvnw.net vimeo.com www.dailymotion.com
        soundcloud.com open.spotify.com api.spotify.com www.netflix.com www.primevideo.com
        www.google.com www.bing.com duckduckgo.com search.brave.com www.wikipedia.org
        ru.wikipedia.org medium.com quora.com www.bbc.com www.dw.com
        meduza.io www.svoboda.org www.nytimes.com www.theguardian.com www.reuters.com
        github.com raw.githubusercontent.com gitlab.com stackoverflow.com www.docker.com
        registry-1.docker.io www.npmjs.com pypi.org crates.io developer.mozilla.org
        www.cloudflare.com www.fastly.com aws.amazon.com azure.microsoft.com vercel.com
        www.figma.com www.notion.so slack.com zoom.us trello.com
        www.canva.com www.dropbox.com mega.nz proton.me mail.proton.me
        protonvpn.com www.torproject.org rutracker.org www.patreon.com store.steampowered.com
        steamcommunity.com www.epicgames.com www.roblox.com www.speedtest.net fast.com
    """.trimIndent().split(Regex("\\s+"))

    /**
     * Evenly spread subset used to screen all candidates quickly. All critical hosts are always
     * included so a strategy that breaks YouTube, Discord or AI services is not promoted.
     */
    fun screeningSample(targets: List<String> = TARGETS): List<String> {
        if (targets.size <= SCREEN_SAMPLE_SIZE) return targets
        val picked = LinkedHashSet<String>()
        targets.filter { it in CRITICAL_TARGETS }.forEach { picked.add(it) }
        val rest = targets.filter { it !in CRITICAL_TARGETS }
        val need = (SCREEN_SAMPLE_SIZE - picked.size).coerceAtLeast(1)
        val step = rest.size.toFloat() / need.toFloat()
        for (i in 0 until need) {
            val idx = (i * step).toInt().coerceIn(0, rest.size - 1)
            picked.add(rest[idx])
        }
        return targets.filter { it in picked }
    }

    /** Strong multi-group combos that are not present in the built-in template list. */
    val EXTRA_RECIPES: List<PickCandidate> = listOf(
        PickCandidate(
            "Anti-16KB + Chameleon RU",
            "-r1+s -r1+sm -s0+s -s0+sm -s0+se --wssize 1024:2097152 -Y " +
                "-At,r --hostfakesplit midsld,disorder -n storage.yandex.net",
        ),
        PickCandidate(
            "PQ-TLS + Anti-16KB",
            "-f-1 -r1+s --autottl 2:3-4 -n www.google.com -Q orig,rand,rndsni " +
                "-At,r --wssize 1024:2097152 -r1+s -r1+sm -s0+sm",
        ),
        PickCandidate(
            "MSS + MultiRec + Fake",
            "-r1+s -r1+sm --mss 216 -d1 -s0+sm -At,r -f-1 -r1+s --autottl 2:2-4 -n mail.ru",
        ),
        PickCandidate(
            "DisOOB + Chameleon + 16KB",
            "-q1 -t1 -r1+s -At,r -f-1 -r1+s --autottl 2:2-4 -n www.google.com -At,r --wssize 1024:2097152 -r1+s",
        ),
        PickCandidate(
            "HostFakeSplit + 16KB",
            "--hostfakesplit midsld,disorder -n max.ru -At,r --wssize 1024:2097152 -r1+s -r1+sm -s0+sm",
        ),
        PickCandidate(
            "Disorder + PQ-TLS",
            "-r1+sm -d1 -s0+sm -s3+s -At,r --wssize 1024:2097152 -r1+s -r1+sm -s0+se",
        ),
        PickCandidate(
            "Tiny MSS + Fake RU",
            "--mss 216 -r1+s -s0+sm -At,r --hostfakesplit midsld,disorder -n vk.com --autottl 2:2-4",
        ),
        PickCandidate(
            "MultiRec + HostFake + QUIC drop",
            "-r1+s -r1+sm -s0+s -s0+sm -s0+se --drop-quic -At,r --hostfakesplit midsld,disorder -n yastatic.net",
        ),
    )

    private val ANTI_16KB_RESCUE = " -At,r --wssize 1024:2097152 -r1+s -r1+sm -s0+sm"

    /**
     * Expands the templates into a broad, deduplicated candidate pool:
     * base strategies, an Anti-16KB rescue cascade for each, decoy-SNI variants for fake-capable
     * strategies, and curated multi-group recipes. Templates with a host filter (-H) are skipped
     * because they cannot be compared across all 100 sites.
     */
    fun buildCandidates(templates: List<PickCandidate>, userSnis: List<String>): List<PickCandidate> {
        val bases = templates
            .filter { c ->
                c.args.isNotBlank() &&
                    c.args.trim().length <= MAX_ARGS_LEN &&
                    c.args.split(' ').none { it == "-H" }
            }
            .map { PickCandidate(it.name, it.args.trim()) }
            .distinctBy { it.args }
        val out = ArrayList<PickCandidate>()
        out += bases
        bases.forEach { base ->
            out += PickCandidate("${base.name} · 16K", "${base.args}$ANTI_16KB_RESCUE")
        }
        val fakeArg = Regex("(^| )-n \\S+")
        userSnis.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_SNI_VARIANTS)
            .forEach { sni ->
                bases.filter { fakeArg.containsMatchIn(it.args) }.forEach { c ->
                    out += PickCandidate(
                        name = "${c.name} · $sni",
                        args = fakeArg.replace(c.args) { m -> "${m.groupValues[1]}-n $sni" },
                    )
                }
            }
        out += EXTRA_RECIPES
        return out
            .filter { it.args.length <= MAX_ARGS_LEN }
            .distinctBy { it.args }
            .take(MAX_CANDIDATES)
    }

    /**
     * Candidates within [PASS_TOLERANCE] hosts of the best weighted coverage are treated as equal
     * and ordered by handshake time (lowest first); the rest follow by weighted coverage.
     */
    fun rank(scores: List<PickScore>): List<PickScore> {
        if (scores.isEmpty()) return emptyList()
        val positive = scores.filter { it.passed > 0 }
        val failed = scores.filter { it.passed <= 0 }
        val rtt = { s: PickScore -> if (s.avgRttMs > 0) s.avgRttMs else Int.MAX_VALUE }
        val maxWeight = positive.maxOfOrNull { it.weight } ?: 0
        val tolerance = PASS_TOLERANCE * 10
        val (near, far) = positive.partition { it.weight >= maxWeight - tolerance }
        return near.sortedWith(compareBy<PickScore> { rtt(it) }.thenByDescending { it.weight }) +
            far.sortedWith(compareByDescending<PickScore> { it.weight }.thenBy { rtt(it) }) +
            failed.sortedByDescending { it.passed }
    }
}
