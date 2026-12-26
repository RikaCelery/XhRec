package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.CdnSelector
import github.rikacelery.v3.utils.CdnSelectorProvider
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HttpClientProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val xHamsterHostsJson = Json { encodeDefaults = true }

class XHamsterLiveAdapter(
    private val config: XHamsterLiveConfig,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    baseUrlBuilder: (String) -> String = { host -> "https://$host" },
    wsUrlBuilder: (String) -> String = { host -> "wss://$host/connection/websocket" },
    masterUrlBuilder: (String, String, String?) -> List<String> = { modelId, pkey, token ->
        XHamsterLiveMediaSourceResolver.defaultMasterUrls(config.hosts, modelId, pkey, token)
    },
    thumbUrlBuilder: (String, Long, String) -> String = { host, ts, id ->
        "https://$host/thumbs/$ts/$id"
    },
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : PlatformAdapter, CdnSelectorProvider, PlatformTools {
    constructor() : this(XHamsterLiveConfig.fromEnvOrFile())

    override val id: PlatformId = XHAMSTERLIVE_PLATFORM_ID

    private val apiClient = XHamsterLiveApiClient(
        hosts = config.hosts,
        httpClientProvider = httpClientProvider,
        baseUrlBuilder = baseUrlBuilder,
        thumbUrlBuilder = thumbUrlBuilder
    )
    private val episodeTracker = EpisodeTracker()
    private val versionGen = AtomicLong(0L)
    private val accountsByRef: Map<AccountRef, XHamsterLiveAccount> =
        config.accounts.associateBy { it.ref() }
    private val tokensByGrant = ConcurrentHashMap<GrantRef, String>()
    private val freeSpyCandidates = ConcurrentHashMap<EpisodeKey, XHamsterLiveAccount>()

    override fun validateSourceOptions(options: JsonObject) {
        require(options.keys.all { it == "pkey" }) { "Unknown xhamsterlive source option" }
        options["pkey"]?.let {
            require(it is kotlinx.serialization.json.JsonPrimitive && it.isString && it.content.isNotBlank()) {
                "pkey must be a non-empty string"
            }
        }
    }

    override fun validatePolicy(policy: JsonObject) = XHamsterLiveAccessPolicy.validate(policy)

    override val channels: ChannelResolver = ChannelResolver { input ->
        val trimmed = input.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "Channel input must not be blank" }
        val slug = if ('/' in trimmed) trimmed.substringAfterLast('/').substringBefore('?') else trimmed
        if (slug.all(Char::isDigit)) {
            val cam = runCatching { apiClient.fetchCamInfo(slug) }.getOrNull()
            val name = cam?.get("user")?.jsonObject?.get("user")?.jsonObject
                ?.get("username")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: slug
            ChannelRef(ChannelKey(id, slug), name)
        } else {
            val modelId = apiClient.fetchRoomIdBySlug(slug).toString()
            val info = runCatching { apiClient.fetchBroadcastInfo(modelId) }.getOrNull()
            val name = info?.get("item")?.jsonObject?.get("username")?.jsonPrimitive?.contentOrNull
                ?.takeIf(String::isNotBlank) ?: slug
            ChannelRef(ChannelKey(id, modelId), name)
        }
    }

    override val broadcasts: BroadcastMonitor = BroadcastMonitor { channel ->
        val info = apiClient.fetchBroadcastInfo(channel.nativeId)
        val rawStatus = info["item"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull.orEmpty()
        episodeTracker.observe(channel, rawStatus, version = versionGen.incrementAndGet())
    }

    override val access: AccessPlanner = AccessPlanner { request ->
        val policy = XHamsterLiveAccessPolicy.fromJson(request.policy)
        val kind = request.accessKind ?: broadcasts.read(request.channel).accessKind
        when {
            kind == XHamsterLiveStatus.PUBLIC -> {
                if (policy.recordPublic) AccessDecision.Reuse(GrantRef(request.episode, null))
                else AccessDecision.Denied("public recording disabled")
            }
            kind == XHamsterLiveStatus.GROUP_SHOW -> {
                val matched = resolveExistingToken(request)
                if (matched != null) AccessDecision.Reuse(matched)
                else AccessDecision.Denied("group show requires existing grant")
            }
            kind != null && XHamsterLiveStatus.isPrivate(kind) -> {
                if (!policy.recordFreeSpy) return@AccessPlanner AccessDecision.Denied("private recording disabled")
                val accounts = request.accounts.mapNotNull { accountsByRef[it] }
                if (accounts.isEmpty()) return@AccessPlanner AccessDecision.Denied("no configured accounts")
                val verdicts = mutableListOf<String>()
                var freeCandidate: XHamsterLiveAccount? = null
                for (account in accounts) {
                    val cam = apiClient.fetchCamInfo(request.channel.nativeId, account.cookie)
                    apiClient.camModelToken(cam)?.let { token ->
                        val grant = GrantRef(request.episode, account.ref())
                        tokensByGrant[grant] = token
                        return@AccessPlanner AccessDecision.Reuse(grant)
                    }
                    val verdict = apiClient.freeSpyVerdict(cam)
                    verdicts.add("${account.id}=${verdict.wire}")
                    if (verdict.granted && freeCandidate == null) freeCandidate = account
                }
                if (freeCandidate != null) {
                    freeSpyCandidates[request.episode] = freeCandidate
                    AccessDecision.JoinFree
                } else {
                    AccessDecision.Denied("no free spy access: ${verdicts.joinToString(", ")}")
                }
            }
            else -> AccessDecision.Wait("channel not live")
        }
    }

    override val grants: GrantExecutor = object : GrantExecutor {
        override suspend fun joinFree(request: AccessRequest): GrantRef? {
            val candidate = freeSpyCandidates.remove(request.episode)
                ?.takeIf { it.ref() in request.accounts }
                ?: return null
            val modelId = request.channel.nativeId
            if (!apiClient.requestSpyShow(modelId, candidate)) return null
            for (attempt in 1..config.spyTokenPollAttempts.coerceAtLeast(1)) {
                delay(if (attempt == 1) config.spyTokenPollDelay else config.spyTokenPollRetryDelay)
                val cam = apiClient.fetchCamInfo(modelId, candidate.cookie)
                apiClient.camModelToken(cam)?.let { token ->
                    val grant = GrantRef(request.episode, candidate.ref())
                    tokensByGrant[grant] = token
                    return grant
                }
            }
            return null
        }
    }

    override val cdnSelector = CdnSelector("xhamsterlive")

    override val media: MediaSourceResolver = XHamsterLiveMediaSourceResolver(
        config = config,
        tokenLookup = { grant -> grant?.let(tokensByGrant::get) },
        httpClientProvider = httpClientProvider,
        masterUrlBuilder = masterUrlBuilder,
        cdnSelector = cdnSelector
    )

    override val previews: PreviewProvider = PreviewProvider { channel ->
        val info = runCatching { apiClient.fetchBroadcastInfo(channel.nativeId) }.getOrNull() ?: return@PreviewProvider null
        val item = info["item"]?.jsonObject ?: return@PreviewProvider null
        val status = item["status"]?.jsonPrimitive?.contentOrNull ?: return@PreviewProvider null
        if (!XHamsterLiveStatus.isPublic(status)) return@PreviewProvider null
        val snapshotTs = item["snapshotTimestamp"]?.jsonPrimitive?.longOrNull ?: return@PreviewProvider null
        val modelId = item["modelId"]?.jsonPrimitive?.contentOrNull ?: channel.nativeId
        apiClient.fetchThumbnail(snapshotTs, modelId)
    }

    override val events = XHamsterLiveEventSource(
        hosts = config.hosts,
        apiClient = apiClient,
        episodeTracker = episodeTracker,
        versionGen = versionGen,
        httpClientProvider = httpClientProvider,
        wsUrlBuilder = wsUrlBuilder,
        ioDispatcher = ioDispatcher
    )

    override fun hosts() = xHamsterHostsJson.encodeToJsonElement(config.hosts).jsonObject

    override fun validateHosts(value: JsonObject) {
        val next = xHamsterHostsJson.decodeFromJsonElement<XHamsterLiveHosts>(value)
        val hosts = next.platformHosts + next.webSocketHosts + next.hlsHosts +
            listOf(next.webHost, next.previewHost, next.thumbHost, next.hlsMasterHost)
        require(hosts.all { it.matches(Regex("[a-zA-Z0-9.-]+(:[0-9]{1,5})?")) })
    }

    override fun updateHosts(value: JsonObject) {
        validateHosts(value)
        val next = xHamsterHostsJson.decodeFromJsonElement<XHamsterLiveHosts>(value)
        config.hosts = next
        apiClient.updateHosts(next)
        events.updateHosts(next)
    }

    override fun users() = config.accounts.map { PublicAccount(it.userId, it.username, it.coins) }

    override suspend fun favoriteIds(users: List<Long>) = config.accounts
        .filter { it.userId in users && it.cookie.isNotBlank() }
        .flatMap { account ->
            try {
                apiClient.favoriteIds(account)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }.distinct()

    override suspend fun favoriteName(id: Long): String? =
        apiClient.fetchCamInfo(id.toString())["user"]?.jsonObject?.get("user")?.jsonObject
            ?.get("username")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

    override suspend fun close() {
        tokensByGrant.clear()
        freeSpyCandidates.clear()
        apiClient.close()
    }

    private suspend fun resolveExistingToken(request: AccessRequest): GrantRef? {
        for (ref in request.accounts) {
            val account = accountsByRef[ref] ?: continue
            val cam = apiClient.fetchCamInfo(request.channel.nativeId, account.cookie)
            apiClient.camModelToken(cam)?.let { token ->
                val grant = GrantRef(request.episode, ref)
                tokensByGrant[grant] = token
                return grant
            }
        }
        return null
    }
}
