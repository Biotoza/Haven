package sh.haven.feature.connections

/**
 * hd9.1: derive a human-readable death reason from the mosh transport trace.
 * The trace is a multi-line log; the last meaningful line (usually a verdict
 * or an error) is the reason shown on the death banner and written into the
 * event journal. Falls back to a generic phrase when the trace is empty or
 * unparseable. Kept as a top-level function so it is unit-testable without
 * constructing the view model.
 *
 * hd9.3: this is now only the FALLBACK. The transport reports the path that
 * fired itself (see [deathReasonFor]); the trace is consulted only when the
 * transport did not record a cause. The incident of 2026-11-15 showed why: the
 * banner read "transport declared dead" because the trace was empty — the
 * transport had been recreated and died on its first socket call, writing no
 * lines at all (INC-2026-11-15 §4).
 */
internal fun extractDeathReason(trace: String?): String {
    if (trace.isNullOrBlank()) return "transport declared dead"
    val lines = trace.lines().filter { it.isNotBlank() }
    if (lines.isEmpty()) return "transport declared dead"
    // Prefer the last line that looks like a verdict or an error.
    val verdictLine = lines.lastOrNull { line ->
        val l = line.lowercase()
        l.contains("verdict") || l.contains("dead") || l.contains("error") ||
            l.contains("silence") || l.contains("stall")
    }
    return verdictLine?.take(120) ?: lines.last().take(120)
}

/**
 * hd9.3: the death reason to put in `SessionDeathInfo`, built from the cause
 * the transport recorded ([cause], one of `MoshTransport.DeathCause.wire`)
 * rather than from the tail of the log. The wire name is kept in the sentence
 * so a journal entry and a bug report can be matched to a code path.
 *
 * Falls back to [extractDeathReason] when the transport reported nothing
 * (older session, or a failure before the transport existed).
 */
internal fun deathReasonFor(cause: String?, trace: String?): String = when (cause) {
    "probe-dead" ->
        "server probe confirmed the session is gone (probe-dead)"
    "skip-storm" ->
        "session wedged: no progress after skipped diffs (skip-storm)"
    "start-failure" ->
        "could not open the UDP socket (start-failure)"
    "receive-exception" ->
        "receive loop error (receive-exception)"
    null -> extractDeathReason(trace)
    else -> "$cause — ${extractDeathReason(trace)}"
}
