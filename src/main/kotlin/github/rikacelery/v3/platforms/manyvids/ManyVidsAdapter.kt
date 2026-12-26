package github.rikacelery.v3.platforms.manyvids

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HttpClientProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.*
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

data class ManyVidsAccessPolicy(
    val recordPublic: Boolean = true
) {
    companion object {
        private val ALLOWED_KEYS = setOf("recordPublic")

        fun validate(policy: JsonObject) {
            for ((key, value) in policy) {
                require(key in ALLOWED_KEYS) { "Unsupported manyvids access policy key: $key" }
                val primitive = value as? JsonPrimitive
                require(primitive != null && !primitive.isString && primitive.booleanOrNull != null) {
                    "manyvids access policy '$key' must be a boolean"
                }
            }
        }

        fun fromJson(policy: JsonObject): ManyVidsAccessPolicy {
            validate(policy)
            val recordPublic = (policy["recordPublic"] as? JsonPrimitive)?.booleanOrNull ?: true
            return ManyVidsAccessPolicy(recordPublic = recordPublic)
        }
    }
}

class ManyVidsAdapter(
    private val config: ManyVidsConfig,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    baseUrlBuilder: (String) -> String = { host -> "https://$host" },
    private val rtcLauncher: ManyVidsRtcStreamLauncher = HttpProxyManyVidsRtcStreamLauncher(config),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis
) : PlatformAdapter {
    constructor() : this(ManyVidsConfig.fromEnvOrFile())

    override val id: PlatformId = MANYVIDS_PLATFORM_ID

    private val apiClient = ManyVidsApiClient(
        hosts = config.platformHosts,
        httpClientProvider = httpClientProvider,
        baseUrlBuilder = baseUrlBuilder,
        cacheTtlMs = config.cacheTtlMs,
        clockMs = clockMs
    )
    private val episodeTracker = ManyVidsEpisodeTracker()
    private val versionGen = AtomicLong(0L)

    override val channels: ChannelResolver = ChannelResolver { input ->
        val slug = normalizeManyVidsHandle(input)
        val room = apiClient.fetchRoom(slug)
        ChannelRef(ChannelKey(id, slug), room.displayName)
    }

    override val broadcasts: BroadcastMonitor = BroadcastMonitor { channel ->
        val room = apiClient.fetchRoom(channel.nativeId)
        episodeTracker.observe(
            channel = channel,
            room = room,
            observedAt = Instant.now(),
            version = versionGen.incrementAndGet()
        )
    }

    override fun validatePolicy(policy: JsonObject) = ManyVidsAccessPolicy.validate(policy)

    override val access: AccessPlanner = AccessPlanner { request ->
        val policy = ManyVidsAccessPolicy.fromJson(request.policy)
        val kind = request.accessKind ?: broadcasts.read(request.channel).accessKind
        when {
            kind == null -> AccessDecision.Wait("channel offline or has no public stream")
            kind == ManyVidsStatusKind.PUBLIC -> {
                if (policy.recordPublic) AccessDecision.Reuse(GrantRef(request.episode, null))
                else AccessDecision.Denied("public recording disabled")
            }
            else -> AccessDecision.Denied(
                "manyvids guest RTC only records public rooms (current streamingState=$kind)"
            )
        }
    }

    override val media: MediaSourceResolver = MediaSourceResolver { request ->
        val room = try {
            apiClient.fetchRoom(request.channel.nativeId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@MediaSourceResolver SourceResult.Unavailable(
                e.message?.take(200) ?: e.javaClass.simpleName
            )
        }
        when {
            !room.live -> SourceResult.Unavailable("channel offline")
            room.accessKind != ManyVidsStatusKind.PUBLIC ->
                SourceResult.Unavailable("guest RTC recorder only supports public rooms")
            else -> {
                val driver = ManyVidsRtcDriver(
                    room = room,
                    launcher = rtcLauncher,
                    ioDispatcher = ioDispatcher,
                    bufferSize = config.streamBufferBytes
                )
                SourceResult.Available(
                    MediaSource(
                        resource = ResourceRef("manyvids:${room.slug}"),
                        driver = driver,
                        capabilities = SourceCapabilities(
                            completeUnits = false,
                            stablePositions = false,
                            independentlyDecodable = false
                        ),
                        timeline = null,
                        extension = "ts",
                        quality = "source"
                    )
                )
            }
        }
    }

    override suspend fun close() {
        apiClient.close()
    }

    companion object {
        internal fun normalizeManyVidsHandle(input: String): String {
            val trimmed = input.trim()
            require(trimmed.isNotEmpty()) { "ManyVids handle must not be blank" }
            val withoutSuffix = trimmed.substringBefore('#').substringBefore('?').trimEnd('/')
            val candidate = if (withoutSuffix.contains("/live/cam/", ignoreCase = true)) {
                withoutSuffix.substringAfter("/live/cam/").substringBefore('/')
            } else {
                withoutSuffix.substringAfterLast('/')
            }.trim().lowercase()
            require(candidate.matches(Regex("[a-z0-9_.-]+"))) {
                "Invalid ManyVids handle or live-room URL: $input"
            }
            return candidate
        }
    }
}

internal object ManyVidsStatusKind {
    const val PUBLIC = "public"
}
