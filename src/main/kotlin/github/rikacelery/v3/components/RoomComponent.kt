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
import java.util.concurrent.ConcurrentHashMap
import github.rikacelery.v3.utils.LogChange
import github.rikacelery.v3.utils.LogLevels
import github.rikacelery.v3.utils.LogSafe
import github.rikacelery.v3.utils.SensitiveStringRegistry
import github.rikacelery.v3.utils.StateChangeTracker

private data class Resolved(val request: CommandEnvelope, val ref: ChannelRef?, val error: String? = null)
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
    private val observationTracker = StateChangeTracker()
    private val pollFailures = ConcurrentHashMap<Long, Int>()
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
            logger.info(
                "scope=roomConfig event=loaded rooms={} platforms={} logLevel={} mask={} hostOverrides={}",
                catalog.rooms.size, registry.ids.joinToString(",") { it.value },
                LogLevels.currentOrDefault(), SensitiveStringRegistry.enabled, catalog.hosts.keys.sorted().joinToString(",").ifEmpty { "-" }
            )
        } catch (e: Exception) {
            logger.error("scope=roomConfig event=load_failed errorClass={}", LogSafe.errorClass(e), e)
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
                if (observation.channel == room.channel.key) {
                    pollFailures.remove(room.id)?.let { attempts ->
                        logger.info("roomId={} platform={} scope=poll event=status_read_recovered afterFailures={}", room.id, room.channel.key.platform.value, attempts)
                    }
                    tell(Observed(observation, revision, room.id))
                }
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) return@launch
                val count = pollFailures.merge(room.id, 1, Int::plus) ?: 1
                if (count == 1) {
                    logger.warn("roomId={} platform={} scope=poll event=status_read_failed attempt={} errorClass={}", room.id, room.channel.key.platform.value, count, LogSafe.errorClass(e), e)
                } else {
                    logger.debug("roomId={} platform={} scope=poll event=status_read_failed attempt={} errorClass={}", room.id, room.channel.key.platform.value, count, LogSafe.errorClass(e))
                }
            }
        }
    }

    override suspend fun handle(msg: Any) {
        when (msg) {
            is CommandEnvelope -> if (msg.active) respond(msg) { command(msg) }
            is Resolved -> if (msg.request.active) respond(msg.request) {
                require(!stopping) { "Shutting down" }
                val ref = msg.ref ?: throw IllegalArgumentException(
                    msg.error?.takeIf { it.isNotBlank() && it != "-" }
                        ?.let { "Channel resolution failed: $it" }
                        ?: "Channel resolution failed"
                )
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
                logger.info("roomId={} platform={} scope=control action=add armed={} quality={}", room.id, room.channel.key.platform.value, room.armed, room.settings.quality)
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
                val oldState = previous?.state?.name ?: "None"
                val oldAccess = previous?.accessKind ?: "-"
                val oldEpisode = previous?.episode?.occurrence ?: "-"
                val newAccess = msg.value.accessKind ?: "-"
                val newEpisode = msg.value.episode?.occurrence ?: "-"
                val transition = "$oldState->${msg.value.state.name}|accessKind=$oldAccess->$newAccess|episode=$oldEpisode->$newEpisode"
                if (previous != null) {
                    val tuple = "$transition|status=${msg.value.state.name}|accessKind=$newAccess|episode=$newEpisode"
                    when (val change = observationTracker.next("observation:${room.id}", tuple, transition)) {
                        is LogChange.First -> logger.info(
                            "roomId={} platform={} scope=observation state={}->{} accessKind={}->{} episode={}->{}",
                            room.id, room.channel.key.platform.value, oldState, msg.value.state.name, oldAccess, newAccess, oldEpisode, newEpisode
                        )
                        is LogChange.Repeat -> logger.debug(
                            "roomId={} platform={} scope=observation event=state_repeat state={}->{} accessKind={}->{} repeat={}",
                            room.id, room.channel.key.platform.value, oldState, msg.value.state.name, newAccess, change.count
                        )
                        LogChange.None -> Unit
                    }
                } else {
                    observationTracker.next("observation:${room.id}", transition, transition)
                }
                scheduler.update(room, msg.value)
                if (previous == null || previous.state != msg.value.state || previous.accessKind != msg.value.accessKind || previous.episode != msg.value.episode) {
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

    private fun changedFields(before: Room, after: Room): String {
        if (before == after) return "none"
        val fields = mutableListOf<String>()
        if (before.armed != after.armed) fields += "armed"
        if (before.settings.quality != after.settings.quality) fields += "quality"
        if (before.settings.accounts != after.settings.accounts) fields += "accounts"
        if (before.settings.accessPolicy != after.settings.accessPolicy) fields += "accessPolicy"
        if (before.settings.sourceOptions != after.settings.sourceOptions) fields += "sourceOptions"
        if (before.settings.requirements != after.settings.requirements) fields += "requirements"
        if (before.settings.timeLimit != after.settings.timeLimit) fields += "timeLimit"
        if (before.settings.sizeLimitBytes != after.settings.sizeLimitBytes) fields += "sizeLimitBytes"
        if (before.channel != after.channel) fields += "channel"
        return fields.joinToString(",").ifEmpty { "settings" }
    }

    private suspend fun change(id: Long, activate: Boolean = false, action: String, transform: (Room) -> Room): OkResponse {
        val original = room(id)
        val next = transform(original)
        validate(next)
        if (next != original) {
            persist(catalog.copy(rooms = catalog.rooms.map { if (it.id == id) next else it }))
            scheduler.update(next, observations[id])
            logger.info(
                "roomId={} platform={} scope=control action={} changed={} armed={} quality={}",
                id, next.channel.key.platform.value, action, changedFields(original, next), next.armed, next.settings.quality
            )
        } else if (activate) {
            scheduler.update(next, observations[id], reactivate = true)
            logger.info("roomId={} platform={} scope=control action={} changed=none activated=true armed={}", id, next.channel.key.platform.value, action, next.armed)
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
                    var failure: String? = null
                    val ref = try {
                        withTimeout(tuning.playlistFetchTimeout) { adapter.channels.resolve(cmd.name) }
                    } catch (e: Exception) {
                        if (e is CancellationException && !isActive) return@launch
                        failure = LogSafe.reason(e)
                        logger.warn(
                            "platform={} scope=control action=add event=resolve_failed errorClass={} reason={}",
                            cmd.platform.value, LogSafe.errorClass(e), failure, e
                        )
                        null
                    }
                    if (env.active) tell(Resolved(env, ref, failure))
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
                observationTracker.clear("observation:${old.id}")
                pollFailures.remove(old.id)
                logger.info("roomId={} platform={} scope=control action=remove", old.id, old.channel.key.platform.value)
                eventBus.publish(RoomRemoved(old.id, old.name))
                OkResponse
            }
            is ActivateRecordingCmd -> change(cmd.roomId, activate = true, action = "activate") { it.copy(armed = true) }
            is DeactivateCmd -> change(cmd.roomId, action = "deactivate") { it.copy(armed = false) }
            is SetRoomSettings -> change(cmd.roomId, action = "set_settings") { it.copy(settings = cmd.settings) }
            is SetRoomAccounts -> change(cmd.roomId, action = "set_accounts") { room ->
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
                change(cmd.roomId, action = "set_rate_cap") { room ->
                    val flags = room.settings.accessPolicy + (key to JsonPrimitive(cmd.value))
                    room.copy(settings = room.settings.copy(accessPolicy = JsonObject(flags)))
                }
            }
            is SetRoomPolicyFlag -> change(cmd.roomId, action = "set_policy_flag") { room ->
                val flags = room.settings.accessPolicy + (cmd.key to JsonPrimitive(cmd.enabled))
                room.copy(settings = room.settings.copy(accessPolicy = JsonObject(flags)))
            }
            is RestartRoom -> {
                val room = room(cmd.roomId)
                if (room.armed) {
                    logger.info("roomId={} platform={} scope=control action=restart armed=true", room.id, room.channel.key.platform.value)
                    scheduler.update(room, observations[room.id], force = true, reason = EndReason.UserStop)
                    poll(room, force = true)
                    OkResponse
                } else change(room.id, activate = true, action = "restart_activate") { it.copy(armed = true) }
            }
            is SetRoomQuality -> change(cmd.roomId, action = "set_quality") { it.copy(settings = it.settings.copy(quality = cmd.quality)) }
            is SetRoomSizeLimit -> change(cmd.roomId, action = "set_size_limit") { it.copy(settings = it.settings.copy(sizeLimitBytes = cmd.limitBytes)) }
            is SetRoomTimeLimit -> change(cmd.roomId, action = "set_time_limit") { it.copy(settings = it.settings.copy(timeLimit = cmd.limit)) }
            is BreakCmd -> {
                val room = room(cmd.roomId)
                logger.info("roomId={} platform={} scope=control action=break reason={}", room.id, room.channel.key.platform.value, cmd.reason.name)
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
                val oldMask = SensitiveStringRegistry.enabled
                val mask = !oldMask
                persist(catalog.copy(mask = mask))
                SensitiveStringRegistry.enabled = mask
                logger.info("roomId=N/A scope=config action=toggle_mask oldMask={} newMask={}", oldMask, mask)
                ConfigResponse(SensitiveStringRegistry.enabled)
            }
            GetLogLevel -> ConfigResponse(LogLevels.currentOrDefault())
            is SetLogLevel -> {
                val level = requireNotNull(LogLevels.normalize(cmd.level))
                val oldLevel = requireNotNull(LogLevels.current())
                persist(catalog.copy(logLevel = level))
                val applied = requireNotNull(LogLevels.apply(level))
                logger.info("roomId=N/A scope=config action=set_log_level oldLevel={} newLevel={} source=api", oldLevel, applied)
                ConfigResponse(applied)
            }
            is SetHosts -> {
                val tools = registry.require(cmd.platform) as PlatformTools
                val merged = JsonObject(tools.hosts() + cmd.hosts)
                tools.validateHosts(merged)
                persist(catalog.copy(hosts = catalog.hosts + (cmd.platform.value to merged)))
                tools.updateHosts(merged)
                logger.info("roomId=N/A platform={} scope=config action=set_hosts hostKeys={}", cmd.platform.value, merged.keys.sorted().joinToString(",").ifEmpty { "-" })
                OkResponse
            }
            else -> null
        }
    }
}
