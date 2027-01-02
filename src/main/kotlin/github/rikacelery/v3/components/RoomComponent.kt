package github.rikacelery.v3.components

import github.rikacelery.v3.core.*
import github.rikacelery.v3.data.*
import github.rikacelery.v3.events.*
import github.rikacelery.v3.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.channels.SendChannel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import github.rikacelery.v3.utils.LogLevels
import github.rikacelery.v3.utils.SensitiveStringRegistry

private data class Resolved(val request: CommandEnvelope, val ref: ChannelRef?)
private data class Observed(val value: BroadcastObservation, val pollRevision: Long?, val roomId: Long? = null)
private data object PollAll

class RoomComponent(
    private val registry: PlatformRegistry,
    private val config: ConfigComponent,
    private val scheduler: SchedulerComponent,
    private val tuning: RuntimeTuning,
    events: EventBus,
    parent: CoroutineScope,
    private val attachments: SendChannel<RecordingAttachment>? = null,
) : Actor<Any>("RoomComponent", events, parent) {
    private var catalog = RoomCatalog()
    private val initialized = CompletableDeferred<Unit>()
    private val observations = mutableMapOf<Long, BroadcastObservation>()
    private val revisions = mutableMapOf<Long, Long>()
    private val workJob = SupervisorJob(scope.coroutineContext[Job])
    private val workScope = CoroutineScope(scope.coroutineContext + workJob)
    private val pollGate = Semaphore(tuning.roomStatusPollConcurrency.coerceAtLeast(1))
    private val polls = mutableMapOf<Long, Job>()
    private val live = LiveEventSource(registry, workScope, tuning, events) { tell(Observed(it, null)) }
    @Volatile private var stopping = false

    suspend fun awaitInitialized() = initialized.await()

    suspend fun close() {
        stopping = true
        cancelSubscriptions()
        workJob.cancelAndJoin()
        closeAndJoinMailbox()
        stop()
    }

    override suspend fun onStart(scope: CoroutineScope) {
        try {
            catalog = config.load()
            for (id in registry.ids) {
                val tools = registry[id] as? PlatformTools ?: continue
                catalog.hosts[id.value]?.let(tools::updateHosts)
            }
            catalog.mask?.let { SensitiveStringRegistry.enabled = it }
            catalog.logLevel?.let { requireNotNull(LogLevels.apply(it)) }
            catalog.rooms.filter { it.channel.key.platform in registry.ids }.forEach(::validate)
        } catch (e: Exception) {
            initialized.completeExceptionally(e)
            return
        }
        subscribe(CommandEnvelope::class)
        live.update(catalog.rooms)
        if (attachments != null) {
            workScope.launch {
                live.generate(attachments) {
                    scheduler.snapshot()
                        .filter { it.state == SchedulerState.Recording }
                        .map { it.roomId }
                        .toSet()
                }
            }
        }
        for (room in catalog.rooms) {
            SensitiveStringRegistry.maskRoom(room.id, room.name)
            if (room.channel.key.platform in registry.ids) {
                scheduler.update(room, null)
                poll(room)
            }
        }
        initialized.complete(Unit)
        workScope.launch {
            while (isActive) {
                delay(tuning.roomPollInterval)
                tell(PollAll)
            }
        }
    }

    override suspend fun wrapEvent(event: Any): Any? = event as? CommandEnvelope

    private fun validate(room: Room) {
        val adapter = registry.require(room.channel.key.platform)
        require(room.settings.accounts.all { it.platform == adapter.id })
        adapter.validatePolicy(room.settings.accessPolicy)
        adapter.validateSourceOptions(room.settings.sourceOptions)
    }

    private suspend fun persist(next: RoomCatalog) {
        config.save(next)
        catalog = next
        live.update(catalog.rooms)
    }

    private fun poll(room: Room, force: Boolean = false) {
        val monitor = registry[room.channel.key.platform]?.broadcasts ?: return
        if (polls[room.id]?.isActive == true && !force) return
        polls.remove(room.id)?.cancel()
        val revision = revisions[room.id] ?: 0L
        polls[room.id] = workScope.launch {
            try {
                // Queue before starting the per-request timeout. The old per-room burst queued
                // behind the HTTP dispatcher and timed out while it had not even been sent.
                val observation = pollGate.withPermit {
                    withTimeout(tuning.playlistFetchTimeout) { monitor.read(room.channel.key) }
                }
                if (observation.channel == room.channel.key) tell(Observed(observation, revision, room.id))
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) return@launch
                logger.warn("roomId={} status read failed: {}", room.id, e.javaClass.simpleName)
            }
        }
    }

    override suspend fun handle(msg: Any) {
        when (msg) {
            is CommandEnvelope -> if (msg.active) respond(msg) { command(msg) }
            is Resolved -> if (msg.request.active) respond(msg.request) {
                require(!stopping) { "Shutting down" }
                val ref = requireNotNull(msg.ref) { "Channel resolution failed" }
                val cmd = msg.request.command as AddRoom
                require(ref.key.platform == cmd.platform)
                if (cmd.favorite != null) {
                    catalog.rooms.find { it.channel.key == ref.key }?.let {
                        return@respond RoomAddedResponse(it.id, added = false)
                    }
                }
                require(catalog.rooms.none { it.channel.key == ref.key }) { "Duplicate channel" }
                val room = Room(catalog.nextId, ref, cmd.settings, armed = cmd.armed)
                validate(room)
                val previous = catalog
                val existed = config.exists()
                val next = catalog.copy(nextId = Math.addExact(room.id, 1), rooms = catalog.rooms + room)
                config.save(next)
                if (!msg.request.active) {
                    if (existed) config.save(previous) else config.delete()
                    return@respond null
                }
                catalog = next
                live.update(catalog.rooms)
                SensitiveStringRegistry.maskRoom(room.id, room.name)
                scheduler.update(room, null)
                poll(room)
                eventBus.publish(RoomAdded(room.id, room.name))
                RoomAddedResponse(room.id, name = room.name)
            }
            is Observed -> {
                if (stopping) return
                val room = catalog.rooms.firstOrNull { it.channel.key == msg.value.channel } ?: return
                if (msg.roomId != null && msg.roomId != room.id) return
                val revision = revisions[room.id] ?: 0L
                if (msg.pollRevision != null && revision != msg.pollRevision) return
                val previous = observations[room.id]
                val version = msg.value.version
                if (version != null && previous?.version != null && version < previous.version) return
                if (msg.value.episode?.channel?.let { it != room.channel.key } == true) return
                revisions[room.id] = revision + 1
                observations[room.id] = msg.value
                scheduler.update(room, msg.value)
                if (previous?.state != msg.value.state) {
                    eventBus.publish(RoomStatusChanged(room.id, previous?.state?.name.orEmpty(), msg.value.state.name))
                }
            }
            PollAll -> if (!stopping) catalog.rooms.forEach { poll(it) }
        }
    }

    private suspend fun respond(envelope: CommandEnvelope, work: suspend () -> Any?) {
        val result = try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorResponse(if (e is IllegalArgumentException) e.message ?: "Invalid request" else e.javaClass.simpleName)
        }
        if (result != null) eventBus.publish(CommandAck(envelope.id, result))
    }

    private fun room(id: Long): Room = requireNotNull(catalog.rooms.find { it.id == id }) { "Unknown room" }

    private suspend fun change(id: Long, activate: Boolean = false, transform: (Room) -> Room): OkResponse {
        val original = room(id)
        val next = transform(original)
        validate(next)
        if (next != original) {
            persist(catalog.copy(rooms = catalog.rooms.map { if (it.id == id) next else it }))
            scheduler.update(next, observations[id])
        } else if (activate) {
            scheduler.update(next, observations[id], reactivate = true)
        }
        if (next.armed && activate) poll(next, true)
        return OkResponse
    }

    private suspend fun command(env: CommandEnvelope): Any? {
        val cmd = env.command
        if (stopping && cmd !is GetSessions && cmd !is GetRooms) return ErrorResponse("Shutting down")
        return when (cmd) {
            is AddRoom -> {
                val adapter = registry.require(cmd.platform)
                if (cmd.favorite != null) {
                    tell(Resolved(env, cmd.favorite))
                    return null
                }
                val job = workScope.launch {
                    val ref = try {
                        withTimeout(tuning.playlistFetchTimeout) { adapter.channels.resolve(cmd.name) }
                    } catch (e: Exception) {
                        if (e is CancellationException && !isActive) return@launch
                        null
                    }
                    if (env.active) tell(Resolved(env, ref))
                }
                env.pending?.invokeOnCompletion { job.cancel() }
                null
            }
            is RemoveRoom -> {
                val old = room(cmd.roomId)
                persist(catalog.copy(rooms = catalog.rooms - old))
                polls.remove(old.id)?.cancel()
                observations.remove(old.id)
                revisions.remove(old.id)
                scheduler.remove(old.id)
                eventBus.publish(RoomRemoved(old.id, old.name))
                OkResponse
            }
            is ActivateRecordingCmd -> change(cmd.roomId, activate = true) { it.copy(armed = true) }
            is DeactivateCmd -> change(cmd.roomId) { it.copy(armed = false) }
            is SetRoomSettings -> change(cmd.roomId) { it.copy(settings = cmd.settings) }
            is SetRoomAccounts -> change(cmd.roomId) { room ->
                val platform = room.channel.key.platform
                room.copy(settings = room.settings.copy(accounts = cmd.accountIds.map { github.rikacelery.v3.platform.AccountRef(platform, it) }.toSet()))
            }
            is SetRoomRateCap -> {
                require(cmd.value >= 0) { "Rate cap must be non-negative" }
                val key = when (cmd.kind) {
                    "ticket" -> "maxTicketRate"
                    "group" -> "maxGroupRate"
                    else -> throw IllegalArgumentException("kind must be ticket or group")
                }
                change(cmd.roomId) { room ->
                    val flags = room.settings.accessPolicy + (key to JsonPrimitive(cmd.value))
                    room.copy(settings = room.settings.copy(accessPolicy = JsonObject(flags)))
                }
            }
            is SetRoomPolicyFlag -> change(cmd.roomId) { room ->
                val flags = room.settings.accessPolicy + (cmd.key to JsonPrimitive(cmd.enabled))
                room.copy(settings = room.settings.copy(accessPolicy = JsonObject(flags)))
            }
            is RestartRoom -> {
                val room = room(cmd.roomId)
                if (room.armed) {
                    scheduler.update(room, observations[room.id], force = true, reason = EndReason.UserStop)
                    poll(room, force = true)
                    OkResponse
                } else change(room.id, activate = true) { it.copy(armed = true) }
            }
            is SetRoomQuality -> change(cmd.roomId) { it.copy(settings = it.settings.copy(quality = cmd.quality)) }
            is SetRoomSizeLimit -> change(cmd.roomId) { it.copy(settings = it.settings.copy(sizeLimitBytes = cmd.limitBytes)) }
            is SetRoomTimeLimit -> change(cmd.roomId) { it.copy(settings = it.settings.copy(timeLimit = cmd.limit)) }
            is BreakCmd -> {
                val room = room(cmd.roomId)
                scheduler.update(room, observations[room.id], force = true, reason = cmd.reason)
                OkResponse
            }
            is RefreshRoomCmd -> {
                val room = room(cmd.roomId)
                val adapter = registry.require(room.channel.key.platform)
                if (adapter.broadcasts != null) poll(room, true)
                else scheduler.update(room, observations[room.id], force = true)
                OkResponse
            }
            is GetRoomName -> RoomNameResponse(room(cmd.roomId).name)
            is GetRoomConfig -> RoomConfigResponse(room(cmd.roomId).settings)
            GetRooms -> catalog.rooms
            GetSessions -> scheduler.snapshot()
            GetArmedRoomIds -> catalog.rooms.filter { it.armed }.map { it.id }
            GetPreconfiguringRoomIds -> scheduler.snapshot().filter { it.state == SchedulerState.Preparing }.map { it.roomId }
            GetMaskStatus -> ConfigResponse(SensitiveStringRegistry.enabled)
            ToggleMask -> {
                val mask = !SensitiveStringRegistry.enabled
                persist(catalog.copy(mask = mask))
                SensitiveStringRegistry.enabled = mask
                ConfigResponse(SensitiveStringRegistry.enabled)
            }
            GetLogLevel -> ConfigResponse(LogLevels.currentOrDefault())
            is SetLogLevel -> {
                val level = requireNotNull(LogLevels.normalize(cmd.level))
                requireNotNull(LogLevels.current())
                persist(catalog.copy(logLevel = level))
                ConfigResponse(requireNotNull(LogLevels.apply(level)))
            }
            is SetHosts -> {
                val tools = registry.require(cmd.platform) as PlatformTools
                val merged = JsonObject(tools.hosts() + cmd.hosts)
                tools.validateHosts(merged)
                persist(catalog.copy(hosts = catalog.hosts + (cmd.platform.value to merged)))
                tools.updateHosts(merged)
                OkResponse
            }
            else -> null
        }
    }
}
