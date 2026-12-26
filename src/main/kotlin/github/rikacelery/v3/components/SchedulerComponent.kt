package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

enum class SchedulerState { Disabled, Armed, Preparing, Recording, Stopping, Failed }

@Serializable
data class RoomSession(
    val roomId: Long,
    val state: SchedulerState,
    val status: LiveState,
    val quality: String,
    val precision: String? = null,
    val error: String? = null,
    val accessKind: String? = null
)

private data class Intent(val room: Room, val observation: BroadcastObservation?, val force: Boolean, val reactivate: Boolean, val reason: EndReason)
private data class Ready(val id: Long, val attempt: Long, val source: MediaSource)
private data class Failed(val id: Long, val attempt: Long, val reason: String, val retry: Boolean = false)
private data class Retry(val id: Long, val attempt: Long)
private data class Started(val session: SessionKey)
private data class Finished(val session: SessionKey, val result: SessionResult)
private data class Remove(val id: Long)

class SchedulerComponent(
    private val registry: PlatformRegistry,
    private val sessions: SessionComponent,
    private val tuning: RuntimeTuning,
    events: EventBus,
    parent: CoroutineScope
) : Actor<Any>("SchedulerComponent", events, parent) {
    private val views = ConcurrentHashMap<Long, RoomSession>()
    private val entries = mutableMapOf<Long, Entry>()
    private val prepJob = SupervisorJob(scope.coroutineContext[Job])
    private val prepScope = CoroutineScope(scope.coroutineContext + prepJob)
    private val sessionJob = SupervisorJob(scope.coroutineContext[Job])
    private val sessionScope = CoroutineScope(scope.coroutineContext + sessionJob)
    private val writer = WriterCapabilities(unitCut = true, independentFiles = true, rawArchive = true)
    private var nextAttempt = 0L
    private var stopping = false
    private class StopAll(val acknowledged: CompletableDeferred<Unit>)

    private class Entry(var room: Room) {
        val guard = GenerationGuard(RoomId(room.id))
        var attempt = 0L
        var settingsVersion = 1L
        var observationVersion = 0L
        var consecutiveRefreshes = 0
        var observation: BroadcastObservation? = null
        var preparing: Job? = null
        var running: SessionKey? = null
        var control: SessionComponent.Control? = null
        var checkpoint: WriteCheckpoint? = null
        var restart = false
        var preserveCursor = false
        var activeQuality: String? = null
        var effectiveQuality: String? = null
        var retry: Job? = null
        var removed = false
        var precision: String? = null
    }

    suspend fun update(room: Room, observation: BroadcastObservation?, force: Boolean = false,
        reactivate: Boolean = false, reason: EndReason = EndReason.StatusChanged
    ) {
        tell(Intent(room, observation, force, reactivate, reason))
    }

    suspend fun remove(id: Long) = tell(Remove(id))
    suspend fun close() {
        val ack = CompletableDeferred<Unit>()
        if (runCatching { tell(StopAll(ack)) }.isSuccess) ack.await()
        prepJob.cancelAndJoin()
        sessionJob.children.toList().joinAll()
        closeAndJoinMailbox()
        stop()
    }
    fun snapshot() = views.values.sortedBy { it.roomId }

    private fun state(entry: Entry, state: SchedulerState, error: String? = null) {
        val room = entry.room
        val status = entry.observation?.state ?: LiveState.UNKNOWN
        val displayedQuality = entry.effectiveQuality ?: room.settings.quality
        views[room.id] = RoomSession(room.id, state, status, displayedQuality, entry.precision, error, entry.observation?.accessKind)
        RoomStateRegistry.update(room.id) {
            platform = room.channel.key.platform.value
            this.status = status.name
            quality = displayedQuality
            armed = room.armed
            schedulerState = state.name
            sessionActive = state == SchedulerState.Recording
            sessionState = state.name
            hintCode = error
        }
    }

    private fun eligible(entry: Entry): Boolean {
        if (!entry.room.armed || entry.removed) return false
        val adapter = registry.require(entry.room.channel.key.platform)
        return entry.observation?.state == LiveState.LIVE ||
            (adapter.broadcasts == null && adapter.events == null && entry.observation == null)
    }

    private class DeferredPreparation(reason: String) : Exception(reason)
    private class AccessRejected(reason: String) : Exception(reason)

    private suspend fun prepare(entry: Entry) {
        entry.retry?.cancel()
        val room = entry.room
        val observation = entry.observation
        if (!eligible(entry)) {
            state(entry, if (room.armed) SchedulerState.Armed else SchedulerState.Disabled)
            return
        }
        val attempt = ++nextAttempt
        entry.attempt = attempt
        state(entry, SchedulerState.Preparing)
        val settingsVersion = entry.settingsVersion
        val observationVersion = entry.observationVersion
        val job = prepScope.launch {
            var resolved: MediaSource? = null
            try {
                val source = withTimeout(tuning.playlistFetchTimeout) {
                    val adapter = registry.require(room.channel.key.platform)
                    val grant = authorize(adapter, room, observation, settingsVersion, observationVersion)
                    val request = SourceRequest(room.channel.key, room.settings.quality, grant, observation, room.settings.sourceOptions)
                    when (val result = adapter.media.resolve(request)) {
                        is SourceResult.Available -> {
                            resolved = result.source
                            result.source
                        }
                        is SourceResult.Unavailable -> throw DeferredPreparation(result.reason)
                    }
                }
                tell(Ready(room.id, attempt, source))
                resolved = null
            } catch (e: Throwable) {
                resolved?.let { release(it) }
                if (e is CancellationException && !isActive) return@launch
                if (e !is Exception) throw e
                val retry = e is DeferredPreparation || e is TimeoutCancellationException ||
                    e is java.io.IOException || e is DriverError.Temporary || e is DriverError.Expired
                tell(Failed(room.id, attempt, e.message ?: e.javaClass.simpleName, retry))
            }
        }
        entry.preparing = job
    }

    private suspend fun authorize(
        adapter: PlatformAdapter, room: Room, observation: BroadcastObservation?, settingsVersion: Long, observationVersion: Long
    ): GrantRef? {
        val planner = adapter.access ?: run {
            require(room.settings.accounts.isEmpty() && room.settings.accessPolicy.isEmpty()) { "Access planner required" }
            return null
        }
        val episode = requireNotNull(observation?.episode) { "Access requires an episode" }
        val request = AccessRequest(room.channel.key, episode, room.settings.accounts,
            observation.version ?: observationVersion, settingsVersion, room.settings.accessPolicy, observation.accessKind)
        val grant = when (val decision = planner.plan(request)) {
            is AccessDecision.Reuse -> decision.grant
            AccessDecision.JoinFree -> requireNotNull(adapter.grants?.joinFree(request))
            is AccessDecision.Wait -> throw DeferredPreparation(decision.reason)
            is AccessDecision.Denied -> throw AccessRejected(decision.reason)
        }
        require(grant.episode == episode && (grant.account == null || grant.account in request.accounts))
        return grant
    }

    override suspend fun handle(msg: Any) {
        when (msg) {
            is StopAll -> {
                stopping = true
                for (entry in entries.values.toList()) {
                    entry.removed = true
                    entry.attempt = ++nextAttempt
                    entry.retry?.cancel()
                    entry.preparing?.cancel()
                    if (entry.running == null) forget(entry.room.id)
                    else {
                        entry.control?.stop(EndReason.UserStop)
                        state(entry, SchedulerState.Stopping)
                    }
                }
                msg.acknowledged.complete(Unit)
            }
            is Intent -> {
                if (stopping) return
                val entry = entries.getOrPut(msg.room.id) { Entry(msg.room) }
                val old = entry.observation
                val changed = old?.state != msg.observation?.state || old?.episode != msg.observation?.episode ||
                    old?.accessKind != msg.observation?.accessKind
                val configChanged = entry.room != msg.room
                val before = entry.room.settings
                val after = msg.room.settings
                val limitsOnly = before != after && before.copy(
                    timeLimit = after.timeLimit, sizeLimitBytes = after.sizeLimitBytes
                ) == after && entry.room.armed == msg.room.armed
                val qualityChanged = entry.activeQuality != null && entry.activeQuality != msg.room.settings.quality
                val first = !views.containsKey(msg.room.id)
                if (entry.room.settings != msg.room.settings) entry.settingsVersion++
                if (old != msg.observation) entry.observationVersion++
                entry.room = msg.room
                entry.observation = msg.observation
                val retryFailed = msg.reactivate && views[msg.room.id]?.state in setOf(SchedulerState.Failed, SchedulerState.Armed)
                if (!first && !changed && !configChanged && !msg.force && !retryFailed) return
                if (limitsOnly && !changed && !msg.force && entry.running != null && entry.control?.stopped == null) {
                    entry.control?.limits?.value = after
                    return
                }
                if (changed || configChanged || msg.force || retryFailed) {
                    entry.consecutiveRefreshes = 0
                }
                if (changed || !msg.room.armed || before.quality != after.quality) {
                    entry.checkpoint = null
                    entry.preserveCursor = false
                }
                entry.retry?.cancel()
                entry.preparing?.cancel()
                entry.preparing = null
                entry.attempt = ++nextAttempt
                if (entry.running != null) {
                    if (entry.control?.stopped == null) entry.preserveCursor = !changed && msg.room.armed
                    if (qualityChanged) entry.preserveCursor = false
                    entry.restart = eligible(entry)
                    entry.control?.stop(when {
                        !msg.room.armed -> EndReason.UserStop
                        qualityChanged -> EndReason.NewInit
                        else -> msg.reason
                    })
                    state(entry, SchedulerState.Stopping)
                } else prepare(entry)
            }
            is Ready -> {
                val entry = entries[msg.id]
                if (stopping || entry == null || entry.attempt != msg.attempt || !eligible(entry)) {
                    release(msg.source)
                    return
                }
                entry.preparing = null
                val room = entry.room
                if (msg.source.timeline?.episode?.channel?.let { it != room.channel.key } == true ||
                    (entry.observation?.episode != null && msg.source.timeline != null &&
                        msg.source.timeline.episode != entry.observation?.episode)) {
                    state(entry, SchedulerState.Failed, "Foreign timeline")
                    release(msg.source)
                    return
                }
                val result = CapabilityNegotiator.negotiate(msg.source, writer, room.settings.requirements)
                if (result is NegotiationResult.Rejected) {
                    state(entry, SchedulerState.Failed, result.missing.joinToString())
                    release(msg.source)
                    return
                }
                val caps = (result as NegotiationResult.Accepted).capabilities
                val checkpoint = entry.checkpoint
                if (checkpoint != null && !caps.exactResume && room.settings.requirements.requireResume) {
                    state(entry, SchedulerState.Failed, "Cannot verify resume")
                    release(msg.source)
                    return
                }
                val key = entry.guard.start()
                val control = SessionComponent.Control()
                entry.control = control
                entry.running = key
                entry.activeQuality = room.settings.quality
                entry.effectiveQuality = msg.source.quality?.takeIf(String::isNotBlank)
                entry.precision = caps.cut.name
                entry.checkpoint = null
                sessionScope.launch {
                    val outcome = try {
                        sessions.record(room, key, msg.source, caps, checkpoint, control) { tell(Started(key)) }
                    } catch (e: Exception) {
                        if (e is CancellationException && !isActive) return@launch
                        SessionResult(EndReason.WriterError, checkpoint, e.message ?: e.javaClass.simpleName)
                    }
                    tell(Finished(key, outcome))
                }
            }
            is Failed -> {
                val entry = entries[msg.id] ?: return
                if (entry.attempt == msg.attempt) {
                    entry.preparing = null
                    state(entry, SchedulerState.Failed, msg.reason)
                    if (msg.retry) scheduleRetry(entry)
                }
            }
            is Retry -> {
                val entry = entries[msg.id] ?: return
                if (entry.attempt == msg.attempt && entry.running == null && !entry.removed) prepare(entry)
            }
            is Started -> {
                val entry = entries[msg.session.room.value] ?: return
                if (!entry.guard.accepts(msg.session)) return
                if (entry.control?.stopped == null) state(entry, SchedulerState.Recording)
                eventBus.publish(RecordingStarted(entry.room.id, entry.effectiveQuality ?: entry.room.settings.quality))
            }
            is Finished -> {
                val id = msg.session.room.value
                val entry = entries[id] ?: return
                if (!entry.guard.accepts(msg.session)) return
                entry.guard.invalidate(msg.session)
                entry.running = null
                entry.control = null
                entry.precision = null
                entry.activeQuality = null
                entry.effectiveQuality = null
                val result = msg.result
                val restart = entry.restart
                val preserve = entry.preserveCursor
                entry.restart = false
                entry.preserveCursor = false
                eventBus.publish(SessionExit(id, result.checkpoint, result.reason))
                eventBus.publish(RecordingStopped(id))
                entry.checkpoint = if (entry.room.armed && (!restart || preserve)) result.checkpoint else null
                if (!result.refreshSource || result.madeProgress) {
                    entry.consecutiveRefreshes = 0
                }
                when {
                    entry.removed -> forget(id)
                    result.reason == EndReason.WriterError -> state(entry, SchedulerState.Failed, result.failure)
                    !eligible(entry) -> state(entry, if (entry.room.armed) SchedulerState.Armed else SchedulerState.Disabled)
                    restart || result.reason == EndReason.SizeLimit || result.reason == EndReason.TimeLimit -> prepare(entry)
                    result.refreshSource -> {
                        if (entry.consecutiveRefreshes == 0) {
                            entry.consecutiveRefreshes++
                            prepare(entry)
                        } else {
                            state(entry, SchedulerState.Failed, result.failure)
                            scheduleRetry(entry)
                        }
                    }
                    result.failure != null -> {
                        state(entry, SchedulerState.Failed, result.failure)
                        if (result.retryable) scheduleRetry(entry)
                    }
                    else -> {
                        state(entry, SchedulerState.Armed)
                        if (entry.observation?.state == LiveState.LIVE) scheduleRetry(entry)
                    }
                }
            }
            is Remove -> {
                val entry = entries[msg.id] ?: return
                entry.removed = true
                entry.attempt = ++nextAttempt
                entry.retry?.cancel()
                entry.preparing?.cancel()
                if (entry.running == null) forget(msg.id)
                else {
                    entry.control?.stop(EndReason.UserStop)
                    state(entry, SchedulerState.Stopping)
                }
            }
        }
    }

    private suspend fun release(source: MediaSource) {
        val driver = source.driver as? SegmentedDriver ?: return
        withContext(NonCancellable) {
            try {
                withTimeout(tuning.sessionCutTimeout) { driver.close() }
            } catch (e: Exception) {
                logger.warn("Driver cleanup failed: {}", e.javaClass.simpleName)
            }
        }
    }

    private fun scheduleRetry(entry: Entry) {
        val retry = Retry(entry.room.id, entry.attempt)
        entry.retry?.cancel()
        entry.retry = prepScope.launch {
            delay(tuning.preconfigRetryInterval)
            tell(retry)
        }
    }

    private fun forget(id: Long) {
        entries.remove(id)
        views.remove(id)
        RoomStateRegistry.remove(id)
    }
}
