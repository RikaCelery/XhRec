package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HttpClientProvider
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class ChaturbateAdapter(
    private val config: ChaturbateConfig,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    baseUrlBuilder: (String) -> String = { host -> "https://$host" },
    thumbUrlBuilder: (String, String) -> String = { host, slug -> "https://$host/ri/$slug.jpg" },
    clockMs: () -> Long = System::currentTimeMillis
) : PlatformAdapter {
    constructor() : this(ChaturbateConfig.fromEnvOrFile())

    override val id: PlatformId = CHATURBATE_PLATFORM_ID

    private val apiClient = ChaturbateApiClient(
        hosts = config.hosts,
        httpClientProvider = httpClientProvider,
        baseUrlBuilder = baseUrlBuilder,
        thumbUrlBuilder = thumbUrlBuilder,
        bulkCacheTtlMs = config.bulkCacheTtlMs,
        rateLimitCooldownMs = config.rateLimitCooldownMs,
        affiliateWm = config.affiliateWm,
        clockMs = clockMs
    )
    private val episodeTracker = ChaturbateEpisodeTracker()
    private val versionGen = AtomicLong(0L)
    private val accountsByRef: Map<AccountRef, ChaturbateAccount> =
        config.accounts.associateBy { it.ref() }
    private val statusByChannel = ConcurrentHashMap<ChannelKey, ChaturbateRoomContext>()
    private val unusedContexts = ConcurrentHashMap<ChannelKey, ChaturbateRoomContext>()
    private val grantedContexts = ConcurrentHashMap<GrantRef, Pair<String, ChaturbateRoomContext>>()

    override fun defaultAccounts(): Set<AccountRef> = ChaturbateConfig.defaultAccountRefs(config.accounts)

    private val eventSource = ChaturbateEventSource(apiClient, httpClientProvider)
    override val events: PlatformEventSource? = eventSource
    override val grants: GrantExecutor? = null

    override fun validatePolicy(policy: JsonObject) = ChaturbateAccessPolicy.validate(policy)

    override val channels: ChannelResolver = ChannelResolver { input ->
        val slug = normalizeSlug(input)
        // Resolve from the room context directly. The bulk onlinerooms endpoint is just a poll
        // cache and can be Cloudflare/rate-limit blocked independently of chatvideocontext; using
        // it here used to make "add room" fail before the authoritative context fallback ran.
        val ctx = apiClient.fetchRoomContext(slug)
        val displayName = ctx.broadcasterUsername ?: slug
        ChannelRef(ChannelKey(id, slug), displayName)
    }

    override val broadcasts: BroadcastMonitor = BroadcastMonitor { channel ->
        if (config.bulkUpdate) {
            val snapshot = apiClient.fetchOnlineRoomsSnapshot()
            if (snapshot != null) {
                val entry = snapshot[channel.nativeId]
                val status = when {
                    entry == null -> {
                        statusByChannel.remove(channel)
                        unusedContexts.remove(channel)
                        ChaturbateStatus.OFFLINE
                    }
                    ChaturbateStatus.isPublic(entry.currentShow) -> {
                        val existing = statusByChannel[channel]
                        if (existing == null || !ChaturbateStatus.isPublic(existing.roomStatus)) {
                            val ctx = apiClient.fetchRoomContext(channel.nativeId)
                            statusByChannel[channel] = ctx
                            unusedContexts[channel] = ctx
                            ctx.roomStatus
                        } else {
                            existing.roomStatus
                        }
                    }
                    else -> {
                        statusByChannel.remove(channel)
                        unusedContexts.remove(channel)
                        entry.currentShow
                    }
                }
                return@BroadcastMonitor episodeTracker.observe(
                    channel,
                    status,
                    version = versionGen.incrementAndGet()
                )
            }
        }
        val ctx = apiClient.fetchRoomContext(channel.nativeId)
        statusByChannel[channel] = ctx
        unusedContexts[channel] = ctx
        episodeTracker.observe(channel, ctx.roomStatus, version = versionGen.incrementAndGet())
    }

    override val access: AccessPlanner = AccessPlanner { request ->
        val policy = ChaturbateAccessPolicy.fromJson(request.policy)
        val kind = request.accessKind ?: broadcasts.read(request.channel).accessKind
        when (kind) {
            ChaturbateStatus.PUBLIC -> {
                val existing = statusByChannel[request.channel]
                if (!policy.recordPublic) AccessDecision.Denied("public recording disabled")
                else if (existing?.restricted == true) AccessDecision.Denied("channel restricted (possible geo-block)")
                else {
                    val grant = GrantRef(request.episode, null)
                    // Master URLs can be single-use; consume once so later resolves fetch a fresh token.
                    unusedContexts.remove(request.channel)?.let { grantedContexts[grant] = "" to it }
                    AccessDecision.Reuse(grant)
                }
            }
            ChaturbateStatus.PRIVATE -> {
                if (!policy.recordPrivate) AccessDecision.Denied("private recording disabled")
                else resolveAuthorizedAccount(request) ?: AccessDecision.Denied("no authorized account for private show")
            }
            ChaturbateStatus.GROUP -> {
                if (!policy.recordGroup) AccessDecision.Denied("group recording disabled")
                else resolveAuthorizedAccount(request) ?: AccessDecision.Denied("no authorized account for group show")
            }
            ChaturbateStatus.OFFLINE -> AccessDecision.Wait("channel offline")
            else -> AccessDecision.Wait("channel not live")
        }
    }

    override val media: MediaSourceResolver = ChaturbateMediaSourceResolver(
        apiClient = apiClient,
        contextLookup = { grant ->
            grant?.let { grantedContexts.remove(it) }
        },
        httpClientProvider = httpClientProvider
    )

    override val previews: PreviewProvider = PreviewProvider { channel ->
        val status = statusByChannel[channel]?.roomStatus
            ?: runCatching { apiClient.fetchRoomContext(channel.nativeId).roomStatus }.getOrNull()
            ?: return@PreviewProvider null
        if (!ChaturbateStatus.isPublic(status)) return@PreviewProvider null
        apiClient.fetchThumbnail(channel.nativeId)
    }

    /**
     * Chaturbate's room image endpoint is also the practical offline fallback: it does not
     * require a live HLS context. If the room has no servable image the request simply yields
     * null and the WebUI keeps its placeholder.
     */
    override val avatars: AvatarProvider = AvatarProvider { channel ->
        apiClient.fetchThumbnail(channel.nativeId)
    }

    override suspend fun close() {
        statusByChannel.clear()
        unusedContexts.clear()
        grantedContexts.clear()
        apiClient.close()
    }

    private suspend fun resolveAuthorizedAccount(request: AccessRequest): AccessDecision.Reuse? {
        for (ref in request.accounts) {
            val account = accountsByRef[ref] ?: continue
            val ctx = runCatching {
                apiClient.fetchRoomContext(
                    request.channel.nativeId,
                    account.cookie,
                    chaturbateCookieJarKey(ref)
                )
            }.getOrNull() ?: continue
            if (ctx.hlsSource.isNotBlank()) {
                val grant = GrantRef(request.episode, ref)
                grantedContexts[grant] = account.cookie to ctx
                return AccessDecision.Reuse(grant)
            }
        }
        return null
    }

    companion object {
        internal fun normalizeSlug(input: String): String {
            val withoutQuery = input.trim().substringBefore('?').substringBefore('#').trimEnd('/')
            require(withoutQuery.isNotEmpty()) { "Channel input must not be blank" }
            val slug = (if ('/' in withoutQuery) withoutQuery.substringAfterLast('/') else withoutQuery)
                .trim().lowercase()
            require(slug.isNotEmpty()) { "Channel slug must not be blank" }
            return slug
        }
    }
}
