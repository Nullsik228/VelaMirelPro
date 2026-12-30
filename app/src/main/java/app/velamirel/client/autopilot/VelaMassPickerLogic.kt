package app.velamirel.client.autopilot

/** One strategy to evaluate. */
data class PickCandidate(val name: String, val args: String)

/** Aggregated result of a candidate over a set of hosts. */
data class PickScore(val candidate: PickCandidate, val passed: Int, val total: Int, val avgRttMs: Int)

/** Pure selection logic of the mass picker (no Android dependencies, unit-testable). */
object VelaMassPickerLogic {
    const val CHUNK_SIZE = 20
    const val FINALISTS = 4
    private const val MAX_SNI_VARIANTS = 4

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

    /** Evenly spread subset used to screen all candidates quickly. */
    fun screeningSample(targets: List<String> = TARGETS): List<String> =
        targets.filterIndexed { i, _ -> i % 5 == 0 }

    /**
     * Host-scoped templates (-H) are skipped because they cannot be compared across 100 sites.
     * For templates with a fake SNI, one extra variant per user domain is generated.
     */
    fun buildCandidates(templates: List<PickCandidate>, userSnis: List<String>): List<PickCandidate> {
        val base = templates.filter { c -> c.args.split(' ').none { it == "-H" } }
        val fakeArg = Regex("(^| )-n \\S+")
        val variants = userSnis.take(MAX_SNI_VARIANTS).flatMap { sni ->
            base.filter { fakeArg.containsMatchIn(it.args) }.map { c ->
                PickCandidate(
                    name = "${c.name} · $sni",
                    args = fakeArg.replace(c.args) { m -> "${m.groupValues[1]}-n $sni" },
                )
            }
        }
        return (variants + base).distinctBy { it.args }
    }

    private const val PASS_TOLERANCE = 2

    /**
     * Candidates within [PASS_TOLERANCE] hosts of the best coverage are treated as equal and ordered
     * by handshake time (lowest first); the rest follow by coverage.
     */
    fun rank(scores: List<PickScore>): List<PickScore> {
        val top = scores.maxOfOrNull { it.passed } ?: return emptyList()
        val rtt = { s: PickScore -> if (s.avgRttMs > 0) s.avgRttMs else Int.MAX_VALUE }
        val (near, rest) = scores.partition { it.passed > 0 && it.passed >= top - PASS_TOLERANCE }
        return near.sortedWith(compareBy<PickScore> { rtt(it) }.thenByDescending { it.passed }) +
            rest.sortedWith(compareByDescending<PickScore> { it.passed }.thenBy { rtt(it) })
    }
}
