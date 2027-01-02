package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.payments.*
import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.LogChange
import github.rikacelery.v3.utils.LogSafe
import github.rikacelery.v3.utils.StateChangeTracker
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
    val accessKind: String? = null,
    val payment: PaymentView? = null
)

private data class Intent(val room: Room, val observation: BroadcastObservation?, val force: Boolean, val reactivate: Boolean, val reason: EndReason)
private data class Ready(val id: Long, val attempt: Long, val source: MediaSource, val activation: PaymentActivation? = null, val reconfigure: Boolean = false)
private data class Failed(val id: Long, val attempt: Long, val reason: String, val retry: Boolean = false, val armed: Boolean = false, val paymentRetry: Boolean = false, val reconfigure: Boolean = false)
private data class Retry(val id: Long, val attempt: Long)
private data class PaymentRetry(val id: Long, val attempt: Long)
private data class Started(val session: SessionKey)
private data class Finished(val session: SessionKey, val result: SessionResult)
private data class Remove(val id: Long)

class SchedulerComponent(
    private val registry: PlatformRegistry,
    private val sessions: SessionComponent,
    private val tuning: RuntimeTuning,
    events: EventBus,
    parent: CoroutineScope,
    private val payments: PaymentCoordinator? = null
) : Actor<Any>("SchedulerComponent", events, parent) {
    private val views = ConcurrentHashMap<Long, RoomSession>()
    private val entries = mutableMapOf<Long, Entry>()
    private val stateTracker = StateChangeTracker()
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
        var qualityProbe: Job? = null
        var running: SessionKey? = null
        var control: SessionComponent.Control? = null
        var checkpoint: WriteCheckpoint? = null
        var restart = false
        var preserveCursor = false
        var activeQuality: String? = null
        var effectiveQuality: String? = null
        var activeTimeline: TimelineKey? = null
        var activeResource: String? = null
        var retry: Job? = null
        var removed = false
        var precision: String? = null
        var activation: PaymentActivation? = null
        var meter: Job? = null
        @Volatile var paymentStopReason: String? = null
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
        val platformName = room.channel.key.platform.value
        val previous = views[room.id]
        val status = entry.observation?.state ?: LiveState.UNKNOWN
        val displayedQuality = entry.effectiveQuality ?: room.settings.quality
        val oldState = previous?.state?.name ?: "None"
        val safeReason = LogSafe.reason(error)
        val accessKind = entry.observation?.accessKind ?: "-"
        val episode = entry.observation?.episode?.occurrence ?: "-"
        val transition = "$oldState->${state.name}|reason=$safeReason|accessKind=$accessKind|episode=$episode"
        val tuple = "$transition|status=${status.name}|quality=$displayedQuality|armed=${room.armed}"
        if (previous != null || state !in setOf(SchedulerState.Armed, SchedulerState.Disabled)) {
            when (val change = stateTracker.next("scheduler:${room.id}", tuple, transition)) {
                is LogChange.First -> logger.info(
                    "roomId={} platform={} scope=scheduler state={}->{} reason={} accessKind={} episode={} quality={} armed={} attempt={}",
                    room.id, platformName, oldState, state.name, safeReason, accessKind, episode, displayedQuality, room.armed, entry.attempt
                )
                is LogChange.Repeat -> logger.debug(
                    "roomId={} platform={} scope=scheduler event=state_repeat state={}->{} reason={} repeat={} attempt={}",
                    room.id, platformName, oldState, state.name, safeReason, change.count, entry.attempt
                )
                LogChange.None -> Unit
            }
        } else {
            stateTracker.next("scheduler:${room.id}", tuple, transition)
        }
        views[room.id] = RoomSession(room.id, state, status, displayedQuality, entry.precision, error, entry.observation?.accessKind, payments?.viewFor(room))
        RoomStateRegistry.update(room.id) {
            platform = platformName
            this.status = status.name
            quality = displayedQuality
            armed = room.armed
            schedulerState = state.name
            sessionActive = state == SchedulerState.Recording
            sessionState = state.name
            hintCode = error
        }
    }

    private fun warnPermanentFailure(entry: Entry, reason: String?, event: String = "permanent_failure") {
        val room = entry.room
        logger.warn(
            "roomId={} platform={} scope=scheduler event={} reason={} retryable=false attempt={} accessKind={}",
            room.id, room.channel.key.platform.value, event, LogSafe.reason(reason), entry.attempt, entry.observation?.accessKind ?: "-"
        )
    }

    private fun eligible(entry: Entry): Boolean {
        if (!entry.room.armed || entry.removed) return false
        val adapter = registry.require(entry.room.channel.key.platform)
        return entry.observation?.state == LiveState.LIVE ||
            (adapter.broadcasts == null && adapter.events == null && entry.observation == null)
    }

    private class DeferredPreparation(reason: String) : Exception(reason)
    private class ArmedWait(reason: String, val retry: Boolean) : Exception(reason)
    private class AccessRejected(reason: String) : Exception(reason)
    private data class Authorized(val grant: GrantRef?, val activation: PaymentActivation? = null)

    private fun actionsFor(accessKind: String?, paidKind: String?): Set<PaidAction> = when (accessKind) {
        "groupShow" -> setOf(if (paidKind == "perMinute") PaidAction.GROUP_MINUTE else PaidAction.TICKET)
        null, "public" -> emptySet()
        else -> setOf(PaidAction.SPY_MINUTE)
    }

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
            var activation: PaymentActivation? = null
            try {
                val adapter = registry.require(room.channel.key.platform)
                val paidKind = if (observation?.accessKind == "groupShow") {
                    try { adapter.paidShowKind(room.channel.key) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                } else null
                val authorized = withTimeout(tuning.paymentFlowTimeout) {
                    authorize(adapter, room, observation, settingsVersion, observationVersion, paidKind)
                }
                activation = authorized.activation
                val source = withTimeout(tuning.playlistFetchTimeout) {
                    val request = SourceRequest(room.channel.key, room.settings.quality, authorized.grant, observation, room.settings.sourceOptions)
                    when (val result = adapter.media.resolve(request)) {
                        is SourceResult.Available -> {
                            resolved = result.source
                            result.source
                        }
                        is SourceResult.Unavailable -> throw DeferredPreparation(result.reason)
                    }
                }
                tell(Ready(room.id, attempt, source, activation))
                resolved = null
            } catch (e: Throwable) {
                resolved?.let { release(it) }
                if (e is CancellationException && !isActive) return@launch
                if (e !is Exception) throw e
                if (e is ArmedWait) {
                    tell(Failed(room.id, attempt, e.message ?: "payment wait", armed = true, paymentRetry = e.retry))
                    return@launch
                }
                val retry = e is DeferredPreparation || e is TimeoutCancellationException ||
                    e is java.io.IOException || e is DriverError.Temporary || e is DriverError.Expired
                val safe = LogSafe.reason(e)
                logger.debug(
                    "roomId={} platform={} scope=scheduler event=prepare_failed attempt={} errorClass={} retryable={} reason={}",
                    room.id, room.channel.key.platform.value, attempt, LogSafe.errorClass(e), retry, safe
                )
                tell(Failed(room.id, attempt, e.message ?: e.javaClass.simpleName, retry))
            }
        }
        entry.preparing = job
    }

    /**
     * A target-quality edit must not interrupt a stream that resolves to the same actual rendition.
     * Resolve the new target while the old session keeps recording; [Ready.reconfigure] then
     * compares the real quality/timeline and only stops the old session when the rendition differs.
     * This path is public/free only: paid actions keep the existing stop-and-reauthorize flow.
     */
    private fun startQualityProbe(entry: Entry) {
        val room = entry.room
        val observation = entry.observation
        val settingsVersion = entry.settingsVersion
        val observationVersion = entry.observationVersion
        val attempt = ++nextAttempt
        entry.attempt = attempt
        val job = prepScope.launch {
            var resolved: MediaSource? = null
            try {
                val adapter = registry.require(room.channel.key.platform)
                val authorized = withTimeout(tuning.paymentFlowTimeout) {
                    authorize(adapter, room, observation, settingsVersion, observationVersion, paidKind = null)
                }
                check(authorized.activation == null) { "quality probe must not acquire a paid action" }
                val source = withTimeout(tuning.playlistFetchTimeout) {
                    val request = SourceRequest(
                        room.channel.key, room.settings.quality, authorized.grant, observation, room.settings.sourceOptions
                    )
                    when (val result = adapter.media.resolve(request)) {
                        is SourceResult.Available -> {
                            resolved = result.source
                            result.source
                        }
                        is SourceResult.Unavailable -> throw DeferredPreparation(result.reason)
                    }
                }
                tell(Ready(room.id, attempt, source, activation = null, reconfigure = true))
                resolved = null
            } catch (e: Throwable) {
                resolved?.let { release(it) }
                if (e is CancellationException && !isActive) return@launch
                if (e !is Exception) throw e
                logger.debug(
                    "roomId={} platform={} scope=scheduler event=quality_probe_failed attempt={} errorClass={} reason={}",
                    room.id, room.channel.key.platform.value, attempt, LogSafe.errorClass(e), LogSafe.reason(e)
                )
                tell(Failed(room.id, attempt, e.message ?: e.javaClass.simpleName, reconfigure = true))
            }
        }
        entry.qualityProbe = job
    }

    private fun sameResolvedStream(entry: Entry, candidate: MediaSource): Boolean {
        val candidateQuality = candidate.quality?.takeIf(String::isNotBlank)
        if (entry.effectiveQuality != candidateQuality) return false
        val activeTimeline = entry.activeTimeline
        val candidateTimeline = candidate.timeline
        if (activeTimeline != null && candidateTimeline != null && activeTimeline != candidateTimeline) return false
        if (candidateQuality == null && activeTimeline == null && candidateTimeline == null) {
            return entry.activeResource == candidate.resource.value
        }
        return true
    }

    private fun restartForQualityProbe(entry: Entry) {
        entry.checkpoint = null
        entry.preserveCursor = false
        entry.restart = eligible(entry)
        if (entry.control?.stopped == null) entry.control?.stop(EndReason.NewInit)
        state(entry, SchedulerState.Stopping)
    }

    private suspend fun authorize(
        adapter: PlatformAdapter, room: Room, observation: BroadcastObservation?, settingsVersion: Long, observationVersion: Long,
        paidKind: String?
    ): Authorized {
        val planner = adapter.access ?: run {
            require(room.settings.accounts.isEmpty() && room.settings.accessPolicy.isEmpty()) { "Access planner required" }
            return Authorized(null)
        }
        val accounts = adapter.effectiveAccounts(room.settings.accounts)
        val episode = requireNotNull(observation?.episode) { "Access requires an episode" }
        if (payments != null) {
            val info = payments.observe(room, observation, paidKind)
            if (info.open) {
                payments.checkOutstanding(room, info, actionsFor(observation.accessKind, paidKind), adapter.grants)
                payments.refreshBalances(accounts, adapter.grants)
            }
        }
        val request = AccessRequest(room.channel.key, episode, accounts,
            observation.version ?: observationVersion, settingsVersion, room.settings.accessPolicy, observation.accessKind,
            payments?.planningContext(accounts, room, paidKind))
        val authorized = when (val decision = planner.plan(request)) {
            is AccessDecision.Reuse -> {
                val paid = decision.paid
                if (paid != null && payments != null) {
                    when (val adopted = payments.adoptExistingPaid(room, paid, request.accounts, adapter.grants)) {
                        is AdoptionOutcome.Accepted -> Authorized(decision.grant, adopted.activation)
                        is AdoptionOutcome.Wait -> throw ArmedWait(adopted.reason, adopted.retry)
                    }
                } else Authorized(decision.grant)
            }
            AccessDecision.JoinFree -> when (val result = adapter.grants?.joinFree(request) ?: FreeJoinResult.Denied("unsupported")) {
                is FreeJoinResult.Obtained -> Authorized(result.grant)
                is FreeJoinResult.Waiting -> throw ArmedWait(result.reason, retry = true)
                is FreeJoinResult.Denied -> throw ArmedWait(result.reason, retry = true)
            }
            is AccessDecision.Purchase -> {
                val coordinator = payments ?: throw ArmedWait("payment_disabled: no payment coordinator", retry = false)
                when (val outcome = coordinator.purchase(room, decision.quote, request.settingsVersion, request.observationVersion, request.accounts, adapter.grants)) {
                    is PurchaseOutcome.Obtained -> Authorized(outcome.grant, outcome.activation)
                    is PurchaseOutcome.Waiting -> throw ArmedWait(outcome.reason, outcome.retry)
                    is PurchaseOutcome.Denied -> throw AccessRejected(outcome.reason)
                }
            }
            is AccessDecision.Wait -> throw ArmedWait(decision.reason, decision.retry)
            is AccessDecision.Denied -> throw AccessRejected(decision.reason)
        }
        authorized.grant?.let { grant ->
            require(grant.episode == episode && (grant.account == null || grant.account in request.accounts))
        }
        return authorized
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
                    entry.qualityProbe?.cancel()
                    entry.meter?.cancel()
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
                val onlyQualityAndLimits = before.copy(
                    quality = after.quality, timeLimit = after.timeLimit, sizeLimitBytes = after.sizeLimitBytes
                ) == after
                val publicAccess = when (entry.observation?.accessKind) {
                    null, "public" -> true
                    else -> false
                }
                val qualityProbeOnly = entry.running != null && !changed && msg.room.armed && entry.room.armed &&
                    !msg.force && !limitsOnly && before.quality != after.quality && onlyQualityAndLimits &&
                    entry.control?.stopped == null && entry.activation == null && publicAccess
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
                if (qualityProbeOnly) {
                    entry.control?.limits?.value = after
                    entry.retry?.cancel()
                    entry.retry = null
                    entry.preparing?.cancel()
                    entry.preparing = null
                    entry.qualityProbe?.cancel()
                    entry.qualityProbe = null
                    startQualityProbe(entry)
                    return
                }
                if (changed || configChanged || msg.force || retryFailed) {
                    entry.consecutiveRefreshes = 0
                }
                if (!msg.room.armed) registry[entry.room.channel.key.platform]?.revokeRoom(entry.room.channel.key)
                if (changed || !msg.room.armed || before.quality != after.quality) {
                    entry.checkpoint = null
                    entry.preserveCursor = false
                }
                entry.retry?.cancel()
                entry.preparing?.cancel()
                entry.preparing = null
                entry.qualityProbe?.cancel()
                entry.qualityProbe = null
                entry.meter?.cancel()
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
                if (msg.reconfigure) {
                    if (stopping || entry == null || entry.attempt != msg.attempt || !eligible(entry)) {
                        release(msg.source)
                        return
                    }
                    entry.qualityProbe = null
                    // The old session may have ended while the quality probe was resolving.
                    // In that case Finished has already cleared `running` and scheduled the
                    // slow retry; apply the new target immediately instead of dropping this
                    // probe result and making the user wait for the retry interval.
                    if (entry.running == null) {
                        release(msg.source)
                        entry.retry?.cancel()
                        entry.retry = null
                        // The old session's checkpoint belongs to the previous rendition;
                        // resuming it on the new quality fails negotiation.
                        entry.checkpoint = null
                        entry.preserveCursor = false
                        prepare(entry)
                        return
                    }
                    if (entry.control?.stopped != null) {
                        release(msg.source)
                        return
                    }
                    val room = entry.room
                    val foreign = msg.source.timeline?.episode?.channel?.let { it != room.channel.key } == true ||
                        (entry.observation?.episode != null && msg.source.timeline != null &&
                            msg.source.timeline.episode != entry.observation?.episode)
                    val same = !foreign && sameResolvedStream(entry, msg.source)
                    release(msg.source)
                    if (same) {
                        // The requested target now maps to the rendition already being recorded.
                        // Keep the same session/file and only mark the new target as confirmed.
                        entry.activeQuality = room.settings.quality
                        state(entry, SchedulerState.Recording)
                    } else {
                        restartForQualityProbe(entry)
                    }
                    return
                }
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
                    warnPermanentFailure(entry, "foreign_timeline")
                    release(msg.source)
                    return
                }
                val result = CapabilityNegotiator.negotiate(msg.source, writer, room.settings.requirements)
                if (result is NegotiationResult.Rejected) {
                    state(entry, SchedulerState.Failed, result.missing.joinToString())
                    warnPermanentFailure(entry, "capability_negotiation_rejected")
                    release(msg.source)
                    return
                }
                val caps = (result as NegotiationResult.Accepted).capabilities
                val checkpoint = entry.checkpoint
                if (checkpoint != null && !caps.exactResume && room.settings.requirements.requireResume) {
                    state(entry, SchedulerState.Failed, "Cannot verify resume")
                    warnPermanentFailure(entry, "resume_not_verifiable")
                    release(msg.source)
                    return
                }
                val key = entry.guard.start()
                val control = SessionComponent.Control()
                entry.control = control
                entry.running = key
                entry.activation = msg.activation
                entry.activeQuality = room.settings.quality
                entry.effectiveQuality = msg.source.quality?.takeIf(String::isNotBlank)
                entry.activeTimeline = msg.source.timeline
                entry.activeResource = msg.source.resource.value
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
                    entry.qualityProbe = null
                    if (msg.reconfigure) {
                        if (entry.running != null && entry.control?.stopped == null) restartForQualityProbe(entry)
                        return
                    }
                    if (msg.armed) {
                        state(entry, SchedulerState.Armed, msg.reason)
                        if (msg.paymentRetry) schedulePaymentRetry(entry)
                    } else {
                        state(entry, SchedulerState.Failed, msg.reason)
                        if (msg.retry) scheduleRetry(entry)
                        else warnPermanentFailure(entry, msg.reason)
                    }
                }
            }
            is Retry -> {
                val entry = entries[msg.id] ?: return
                if (entry.attempt == msg.attempt && entry.running == null && !entry.removed) prepare(entry)
            }
            is PaymentRetry -> {
                val entry = entries[msg.id] ?: return
                if (entry.attempt == msg.attempt && entry.running == null && !entry.removed) prepare(entry)
            }
            is Started -> {
                val entry = entries[msg.session.room.value] ?: return
                if (!entry.guard.accepts(msg.session)) return
                if (entry.control?.stopped == null) state(entry, SchedulerState.Recording)
                eventBus.publish(RecordingStarted(entry.room.id, entry.effectiveQuality ?: entry.room.settings.quality))
                startMeter(entry, msg.session)
            }
            is Finished -> {
                val id = msg.session.room.value
                val entry = entries[id] ?: return
                if (!entry.guard.accepts(msg.session)) return
                entry.guard.invalidate(msg.session)
                entry.meter?.cancel()
                entry.meter = null
                entry.retry?.cancel()
                entry.retry = null
                entry.preparing?.cancel()
                entry.preparing = null
                // A quality probe started before the session ended must be allowed to
                // finish; Ready(reconfigure) will immediately prepare with the new target.
                entry.running = null
                entry.control = null
                entry.precision = null
                entry.activeQuality = null
                entry.effectiveQuality = null
                entry.activeTimeline = null
                entry.activeResource = null
                entry.activation = null
                val result = msg.result
                val restart = entry.restart
                val preserve = entry.preserveCursor
                entry.restart = false
                entry.preserveCursor = false
                eventBus.publish(SessionExit(id, result.checkpoint, result.reason))
                eventBus.publish(RecordingStopped(id))
                entry.checkpoint = if (entry.room.armed && (!restart || preserve)) result.checkpoint else null
                val paymentStop = entry.paymentStopReason
                entry.paymentStopReason = null
                if (!result.refreshSource || result.madeProgress) {
                    entry.consecutiveRefreshes = 0
                }
                when {
                    entry.removed -> forget(id)
                    result.reason == EndReason.WriterError -> {
                        state(entry, SchedulerState.Failed, result.failure)
                        // Disk-full and other writer failures are environmental and recoverable.
                        // Keep trying while the room is still armed and live; stop when it is not.
                        if (eligible(entry)) scheduleRetry(entry) else warnPermanentFailure(entry, result.failure ?: "writer_error")
                    }
                    paymentStop != null -> {
                        state(entry, SchedulerState.Armed, paymentStop)
                        if (paymentStop.startsWith("needs_review")) {
                            logger.warn("roomId={} platform={} scope=scheduler event=payment_needs_review reason={}", id, entry.room.channel.key.platform.value, LogSafe.reason(paymentStop))
                        }
                        if (paymentStop == "daily_budget_spent") schedulePaymentRetry(entry)
                    }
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
                        if (result.retryable) scheduleRetry(entry) else warnPermanentFailure(entry, result.failure)
                    }
                    else -> {
                        state(entry, SchedulerState.Armed)
                        if (entry.observation?.state == LiveState.LIVE) scheduleRetry(entry)
                    }
                }
            }
            is Remove -> {
                val entry = entries[msg.id] ?: return
                registry[entry.room.channel.key.platform]?.revokeRoom(entry.room.channel.key)
                entry.removed = true
                entry.attempt = ++nextAttempt
                    entry.retry?.cancel()
                    entry.preparing?.cancel()
                    entry.qualityProbe?.cancel()
                    entry.meter?.cancel()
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
                logger.warn("Driver cleanup failed: {}", e.javaClass.simpleName, e)
            }
        }
    }

    private fun scheduleRetry(entry: Entry) {
        logger.debug(
            "roomId={} platform={} scope=scheduler event=retry_scheduled retryKind=preconfig delayMs={} attempt={} reason={}",
            entry.room.id, entry.room.channel.key.platform.value, tuning.preconfigRetryInterval.inWholeMilliseconds, entry.attempt,
            LogSafe.reason(views[entry.room.id]?.error)
        )
        val retry = Retry(entry.room.id, entry.attempt)
        entry.retry?.cancel()
        entry.retry = prepScope.launch {
            delay(tuning.preconfigRetryInterval)
            tell(retry)
        }
    }

    private fun schedulePaymentRetry(entry: Entry) {
        logger.debug(
            "roomId={} platform={} scope=scheduler event=retry_scheduled retryKind=payment delayMs={} attempt={} reason={}",
            entry.room.id, entry.room.channel.key.platform.value, tuning.paymentRetryInterval.inWholeMilliseconds, entry.attempt,
            LogSafe.reason(views[entry.room.id]?.error)
        )
        val retry = PaymentRetry(entry.room.id, entry.attempt)
        entry.retry?.cancel()
        entry.retry = prepScope.launch {
            delay(tuning.paymentRetryInterval)
            tell(retry)
        }
    }

    private fun startMeter(entry: Entry, session: SessionKey) {
        val activation = entry.activation ?: return
        val coordinator = payments ?: return
        if (activation.action == PaidAction.TICKET) return
        entry.meter?.cancel()
        entry.meter = sessionScope.launch {
            while (isActive && entry.running == session && entry.control?.stopped == null) {
                delay(tuning.spendMeterInterval)
                if (entry.running != session || entry.control?.stopped != null) break
                when (coordinator.chargeMeter(activation.operationId, activation.amount)) {
                    "charged" -> Unit
                    "daily_budget_spent" -> {
                        entry.paymentStopReason = "daily_budget_spent"
                        entry.control?.stop(EndReason.StatusChanged)
                        break
                    }
                    "needs_review" -> {
                        entry.paymentStopReason = "needs_review: payment ledger is fail-closed"
                        entry.control?.stop(EndReason.StatusChanged)
                        break
                    }
                    else -> break
                }
            }
        }
    }

    private fun forget(id: Long) {
        entries[id]?.meter?.cancel()
        entries.remove(id)
        views.remove(id)
        stateTracker.clear("scheduler:$id")
        RoomStateRegistry.remove(id)
    }
}
