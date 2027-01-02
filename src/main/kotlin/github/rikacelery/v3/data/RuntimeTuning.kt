package github.rikacelery.v3.data

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

data class RuntimeTuning(
    val roomPollInterval: Duration = 5.minutes,
    /** Concurrent broadcast-status reads; large catalogs otherwise time out in the queue. */
    val roomStatusPollConcurrency: Int = 8,
    val roomRefreshDebounce: Duration = 1500.milliseconds,
    val roomStatusRefreshWindow: Duration = 2.seconds,
    val webSocketReconnectInitial: Duration = 1.seconds,
    val webSocketReconnectMax: Duration = 30.seconds,
    val preconfigRetryInterval: Duration = 15.seconds,
    val playlistPollInterval: Duration = 3.seconds,
    val playlistFetchTimeout: Duration = 10.seconds,
    val playlistAttemptTimeout: Duration = 4.seconds,
    /** Maximum time without media progress. */
    val sessionStallTimeout: Duration = 90.seconds,
    /** Maximum wait for an acknowledged writer command. */
    val sessionCutTimeout: Duration = 3.minutes,
    val resumeMarkAheadThreshold: Int = 10,
    /**
     * How often the debug stream writes a heartbeat when nothing else is happening. The write is
     * also how a dropped client is detected: an idle connection is never noticed otherwise, and the
     * bus taps would stay armed — and keep costing — for the life of the process.
     */
    val debugStreamHeartbeat: Duration = 10.seconds,
    /**
     * How often the preview sampler asks the platform for a snapshot. The store keeps one sample per
     * five-minute slot per room, so a shorter tick only shortens the delay before a slot is filled —
     * it never produces more samples. Kept below the slot so that grid cannot be missed.
     */
    val previewSampleInterval: Duration = 1.minutes,
    val httpRestartDelay: Duration = 500.milliseconds,
    val downloaderRaceDelay: Duration = 8.seconds,
    val downloaderAttemptTimeout: Duration = 25.seconds,
    val downloaderDeadline: Duration = 120.seconds,
    val downloaderStallTimeout: Duration = 5.seconds,
    val downloaderRetryBackoff: Duration = 500.milliseconds,
    val spendMeterInterval: Duration = 1.minutes,
    /** Keep-alive interval for active private-show spy recordings. */
    val spyHeartbeatInterval: Duration = 10.seconds,
    val paymentRetryInterval: Duration = 5.minutes,
    /** How often platform account display snapshots (for example XHammerLive coins) are refreshed. */
    val accountRefreshInterval: Duration = 5.minutes,
    /** Budget for authorization/CSRF/one paid request/token polling, independent of playlistFetchTimeout. */
    val paymentFlowTimeout: Duration = 180.seconds
)
