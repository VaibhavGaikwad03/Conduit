package io.conduit.network

internal object ConnectionPolicy {
    const val PENDING_LIMIT = 16
    const val HEARTBEAT_INTERVAL_MS = 15_000L
    const val HEARTBEAT_TIMEOUT_MS = 10_000L
    const val ENDPOINT_LIFETIME_MS = 90_000L
    const val UNAUTHENTICATED_LIFETIME_MS = 120_000L
    const val SELECTION_PACKET = "session-select"

    fun isSelector(localId: String, remoteId: String) = localId < remoteId

    fun canRetry(running: Boolean, paired: Boolean, held: Boolean, occupied: Boolean, endpointAgeMs: Long) =
        running && paired && !held && !occupied && endpointAgeMs < ENDPOINT_LIFETIME_MS

    fun retryDelayMs(failures: Int, jitter: Double): Long =
        (minOf(25_000, 1_000 shl minOf(failures, 5)) * (0.8 + 0.4 * jitter)).toLong()
}

internal class HeartbeatProbe(private val id: String, private val startedAt: Long, private val legacy: Boolean) {
    fun roundTripMs(replyTo: String?, now: Long): Long? {
        val elapsed = now - startedAt
        return elapsed.takeIf {
            it < ConnectionPolicy.HEARTBEAT_TIMEOUT_MS && (replyTo == id || (legacy && replyTo == null))
        }
    }
}
