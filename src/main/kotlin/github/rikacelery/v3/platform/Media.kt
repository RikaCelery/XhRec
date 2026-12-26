package github.rikacelery.v3.platform

/** Resource references may contain credentials; implementations must redact them in diagnostics. */
data class ResourceRef(val value: String) {
    override fun toString() = "ResourceRef(<redacted>)"
}

/** Driver messages are safe for diagnostics. Never include credentials or signed URLs. */
sealed class DriverError(message: String) : Exception(message) {
    class Expired(reason: String) : DriverError(reason)
    class Temporary(reason: String) : DriverError(reason)
    class PermanentUnit(reason: String) : DriverError(reason)
}
data class MediaPosition(val timeline: TimelineKey, val value: String)
enum class PositionOrder { BEFORE, EQUAL, AFTER, INCOMPARABLE }
sealed interface Alignment {
    data class Successor(val position: MediaPosition) : Alignment
    data class Gap(val reason: String) : Alignment
    data object Unknown : Alignment
}
interface Positioning {
    fun compare(a: MediaPosition, b: MediaPosition): PositionOrder
    fun align(previous: MediaPosition, next: MediaWindow): Alignment
}
data class MediaUnit(val resource: ResourceRef, val position: MediaPosition? = null, val stableId: String? = null, val initialization: ResourceRef? = null)
data class MediaWindow(val units: List<MediaUnit>, val ended: Boolean = false)
/**
 * Pure content check for an initialization segment returned by the downloader.
 * A non-null reason must be safe for diagnostics; null accepts the bytes.
 */
fun interface InitializationValidator {
    fun rejectionReason(data: ByteArray): String?
}
interface MediaDriver
interface SegmentedDriver : MediaDriver {
    suspend fun close() {}
    val positioning: Positioning?
    suspend fun fetch(resource: ResourceRef): ByteArray
    /** Sliding windows need stableId, comparable positions or a unique resource per unit. */
    suspend fun readWindow(after: MediaPosition?): MediaWindow
}
interface ContinuousDriver : MediaDriver { suspend fun open(): StreamReader }
interface StreamReader { suspend fun read(): ByteArray?; suspend fun close() }
data class SourceCapabilities(
    val completeUnits: Boolean = false,
    val stablePositions: Boolean = false,
    val independentlyDecodable: Boolean = false,
)
data class MediaSource(
    val resource: ResourceRef,
    val driver: MediaDriver,
    val capabilities: SourceCapabilities,
    val timeline: TimelineKey? = null,
    val extension: String = "bin",
    val initializationValidator: InitializationValidator? = null,
    val quality: String? = null
) {
    init { require(extension.matches(Regex("[a-zA-Z0-9]{1,12}"))) }
}
data class WriterCapabilities(val unitCut: Boolean = false, val independentFiles: Boolean = false, val rawArchive: Boolean = false)
enum class CutPrecision { COMPLETE_UNIT, RECONNECT }
enum class OutputMode { INDEPENDENT, RAW_ARCHIVE }
@kotlinx.serialization.Serializable
data class RecordingRequirements(
    val allowedCuts: Set<CutPrecision> = setOf(CutPrecision.COMPLETE_UNIT),
    val requireResume: Boolean = false,
    val allowedOutputs: Set<OutputMode> = setOf(OutputMode.INDEPENDENT),
)
data class NegotiatedCapabilities(val cut: CutPrecision, val output: OutputMode, val exactResume: Boolean)
sealed interface NegotiationResult {
    data class Accepted(val capabilities: NegotiatedCapabilities) : NegotiationResult
    data class Rejected(val missing: Set<String>) : NegotiationResult
}
object CapabilityNegotiator {
    fun negotiate(source: MediaSource, writer: WriterCapabilities, requirements: RecordingRequirements): NegotiationResult {
        val c = source.capabilities
        val positioning = (source.driver as? SegmentedDriver)?.positioning
        val cut = when {
            source.driver is SegmentedDriver && c.completeUnits && writer.unitCut && CutPrecision.COMPLETE_UNIT in requirements.allowedCuts -> CutPrecision.COMPLETE_UNIT
            source.driver is ContinuousDriver && CutPrecision.RECONNECT in requirements.allowedCuts -> CutPrecision.RECONNECT
            else -> null
        }
        val output = when {
            c.independentlyDecodable && writer.independentFiles && OutputMode.INDEPENDENT in requirements.allowedOutputs -> OutputMode.INDEPENDENT
            writer.rawArchive && OutputMode.RAW_ARCHIVE in requirements.allowedOutputs -> OutputMode.RAW_ARCHIVE
            else -> null
        }
        val resume = c.stablePositions && positioning != null && source.timeline != null
        val missing = buildSet {
            if (cut == null) add("allowed cut boundary")
            if (output == null) add("allowed output")
            if (requirements.requireResume && !resume) add("verified positioning")
        }
        return if (missing.isNotEmpty()) NegotiationResult.Rejected(missing)
        else NegotiationResult.Accepted(NegotiatedCapabilities(cut!!, output!!, resume))
    }
}
sealed interface ResumeDecision {
    data class ResumeAt(val next: MediaPosition) : ResumeDecision
    data class Restart(val reason: String) : ResumeDecision
}
object ResumePlanner {
    fun plan(source: MediaSource, checkpoint: WriteCheckpoint?, window: MediaWindow): ResumeDecision {
        val position = checkpoint?.position ?: return ResumeDecision.Restart("no written media position")
        val positioning = (source.driver as? SegmentedDriver)?.positioning
        if (!source.capabilities.stablePositions || positioning == null || source.timeline != position.timeline)
            return ResumeDecision.Restart("timeline or positioning unavailable")
        return when (val alignment = positioning.align(position, window)) {
            is Alignment.Successor -> if (window.units.any { it.position == alignment.position } && alignment.position.timeline == position.timeline && positioning.compare(position, alignment.position) == PositionOrder.BEFORE)
                ResumeDecision.ResumeAt(alignment.position) else ResumeDecision.Restart("invalid successor")
            is Alignment.Gap -> ResumeDecision.Restart("gap: ${alignment.reason}")
            Alignment.Unknown -> ResumeDecision.Restart("continuity unknown")
        }
    }
}
