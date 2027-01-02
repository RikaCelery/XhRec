package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.CdnSelector
import github.rikacelery.v3.utils.CdnSelectorProvider
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HttpClientProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory

private val xHamsterHostsJson = Json { encodeDefaults = true }
private val INTEGER_TEXT = Regex("[0-9]+")

private enum class FreeAttemptState { IN_FLIGHT, ACCEPTED_PENDING_TOKEN, COMPLETED, DENIED }
private data class FreeAttempt(val account: AccountRef, var state: FreeAttemptState, var freeToken: String? = null)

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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val balanceRefreshTtlMs: Long = 60_000
) : PlatformAdapter, CdnSelectorProvider, PlatformTools {
    constructor() : this(XHamsterLiveConfig.fromEnvOrFile())

    override val id: PlatformId = XHAMSTERLIVE_PLATFORM_ID
    private val apiClient = XHamsterLiveApiClient(config.hosts, httpClientProvider, baseUrlBuilder, thumbUrlBuilder)
    private val episodeTracker = EpisodeTracker()
    private val versionGen = AtomicLong(0L)
    private val accountsByRef: Map<AccountRef, XHamsterLiveAccount> = config.accounts.associateBy { it.ref() }
    private val tokensByGrant = ConcurrentHashMap<GrantRef, String>()
    private val freeAttempts = ConcurrentHashMap<Pair<EpisodeKey, AccountRef>, FreeAttempt>()
    private val freeChoices = ConcurrentHashMap<EpisodeKey, AccountRef>()
    private val pendingQuotes = ConcurrentHashMap<OperationId, Quote>()
    private val logger = LoggerFactory.getLogger(XHamsterLiveAdapter::class.java)
    private val balanceRefreshLock = Mutex()
    private val balanceRefreshedAt = ConcurrentHashMap<String, Long>()
    @Volatile private var accountSnapshots: List<XHamsterLiveAccount> = config.accounts

    override fun validateSourceOptions(options: JsonObject) {
        require(options.keys.all { it == "pkey" }) { "Unknown xhamsterlive source option" }
        options["pkey"]?.let {
            require(it is JsonPrimitive && it.isString && it.content.isNotBlank()) { "pkey must be a non-empty string" }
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

    override suspend fun paidShowKind(channel: ChannelKey): String? {
        val cam = readCam(channel.nativeId, config.accounts.firstOrNull()?.cookie.orEmpty()) ?: return null
        return PaidShowKind.fromWire(paidKindWire(cam))?.wire ?: "ticket"
    }

    override val access: AccessPlanner = AccessPlanner { request ->
        val policy = XHamsterLiveAccessPolicy.fromJson(request.policy)
        val kind = request.accessKind ?: broadcasts.read(request.channel).accessKind
        pruneLeases(request)
        when {
            kind == XHamsterLiveStatus.PUBLIC -> {
                if (policy.recordPublic) AccessDecision.Reuse(GrantRef(request.episode, null))
                else AccessDecision.Denied("public recording disabled")
            }
            kind != null && XHamsterLiveStatus.isP2p(kind) ->
                AccessDecision.Wait("p2p_show_unsupported", retry = true)
            kind == XHamsterLiveStatus.GROUP_SHOW -> planGroup(request, policy)
            kind != null && XHamsterLiveStatus.isPrivate(kind) -> planPrivate(request, policy)
            else -> AccessDecision.Wait("channel not live", retry = true)
        }
    }

    private fun listed(request: AccessRequest): List<XHamsterLiveAccount> =
        config.accounts.filter { it.ref() in request.accounts }

    private fun pruneLeases(request: AccessRequest) {
        for (grant in tokensByGrant.keys.toList()) {
            if (grant.episode.channel == request.channel &&
                (grant.episode != request.episode || (grant.account != null && grant.account !in request.accounts))) {
                tokensByGrant.remove(grant)
            }
        }
        for (key in freeAttempts.keys.toList()) {
            if (key.first.channel == request.channel && (key.first != request.episode || key.second !in request.accounts)) freeAttempts.remove(key)
        }
        for (key in freeChoices.keys.toList()) {
            val chosen = freeChoices[key]
            if (key.channel == request.channel && (key != request.episode || chosen == null || chosen !in request.accounts)) freeChoices.remove(key)
        }
    }

    private fun rememberToken(episode: EpisodeKey, account: XHamsterLiveAccount, token: String): GrantRef {
        val grant = GrantRef(episode, account.ref())
        tokensByGrant[grant] = token
        return grant
    }

    private fun freeOrigin(request: AccessRequest, account: XHamsterLiveAccount, token: String, verdict: FreeSpyVerdict): Boolean {
        if (verdict.granted) return true
        val attempt = freeAttempts[request.episode to account.ref()] ?: return false
        return when (attempt.state) {
            FreeAttemptState.IN_FLIGHT, FreeAttemptState.ACCEPTED_PENDING_TOKEN -> true
            FreeAttemptState.COMPLETED -> attempt.freeToken != null && attempt.freeToken == token
            FreeAttemptState.DENIED -> false
        }
    }

    private fun covered(request: AccessRequest, action: PaidAction): Boolean =
        request.payment?.coveredActions?.contains(action) == true

    private fun available(request: AccessRequest, account: XHamsterLiveAccount): Long? {
        val context = request.payment
        if (context != null) return context.availableByAccount[account.ref()] ?: 0L
        return null
    }

    private suspend fun directAvailable(account: XHamsterLiveAccount): Long? =
        try { apiClient.fetchAccountTokens(account.cookie) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun fits(request: AccessRequest, amount: Long): Boolean {
        val context = request.payment ?: return true
        val cap = context.dailyTokenCap
        if (cap == 0L) return true
        val used = context.budgetUsed
        return used < cap && amount > 0 && amount <= cap - used
    }

    private fun quote(request: AccessRequest, action: PaidAction, account: XHamsterLiveAccount, amount: Long): Quote =
        Quote(
            id = "quote-" + java.util.UUID.randomUUID(), episode = request.episode, action = action,
            account = account.ref(), amount = amount,
            unit = if (action == PaidAction.TICKET) BillingUnit.ONE_TIME else BillingUnit.PER_MINUTE,
            validUntil = Instant.ofEpochMilli(System.currentTimeMillis() + 60_000),
            settingsVersion = request.settingsVersion, observationVersion = request.observationVersion,
        )

    private fun rateAboveCap(price: Long, cap: Long): String = "rate_above_cap: price=$price cap=$cap"

    private suspend fun planGroup(request: AccessRequest, policy: XHamsterLiveAccessPolicy): AccessDecision {
        val accounts = listed(request)
        if (accounts.isEmpty()) return AccessDecision.Wait("no_account", retry = false)
        val cams = LinkedHashMap<XHamsterLiveAccount, JsonObject?>()
        for (account in accounts) cams[account] = readCam(request.channel.nativeId, account.cookie)
        val usable = cams.values.filterNotNull()
        if (usable.isEmpty()) return AccessDecision.Wait("insufficient_balance: account cam unavailable", retry = true)
        val kindCam = usable.firstOrNull { paidKindWire(it) != null } ?: usable.first()
        val kind = PaidShowKind.fromWire(paidKindWire(kindCam)) ?: PaidShowKind.TICKET
        val action = if (kind == PaidShowKind.PER_MINUTE) PaidAction.GROUP_MINUTE else PaidAction.TICKET
        val tokenAccount = accounts.firstOrNull { apiClient.camModelToken(cams[it] ?: JsonObject(emptyMap())) != null }

        // Existing authorization takes precedence over every auto-pay switch, except that
        // a disabled switch for the kind still forbids recording that kind of show.
        if (tokenAccount != null) {
            if (kind == PaidShowKind.TICKET) {
                if (!policy.autoPayTicket) {
                    revokeEpisodeTokens(request.episode)
                    return AccessDecision.Wait("payment_disabled: autoPayTicket is off", retry = false)
                }
                rememberToken(request.episode, tokenAccount, apiClient.camModelToken(cams[tokenAccount]!!)!!)
                return AccessDecision.Reuse(GrantRef(request.episode, tokenAccount.ref()))
            }
            if (!policy.autoPayGroup) {
                revokeEpisodeTokens(request.episode)
                return AccessDecision.Wait("payment_disabled: autoPayGroup is off", retry = false)
            }
            val cam = cams[tokenAccount]!!
            val price = groupRate(cam) ?: return AccessDecision.Wait("price_unavailable: groupRate", retry = true)
            if (policy.maxGroupRate > 0 && price > policy.maxGroupRate) {
                return AccessDecision.Wait(rateAboveCap(price, policy.maxGroupRate), retry = false)
            }
            if (request.payment?.ledgerHealthy == false) return AccessDecision.Wait("needs_review: payment ledger is fail-closed", retry = true)
            if (!covered(request, action)) {
                val avail = contextAvailable(request, tokenAccount, cams) ?: return AccessDecision.Wait("insufficient_balance: balance unavailable", retry = true)
                if (avail < price) return AccessDecision.Wait("insufficient_available: price=$price available=$avail", retry = true)
                if (!fits(request, price)) return AccessDecision.Wait("daily_budget_spent: price=$price", retry = true)
            }
            rememberToken(request.episode, tokenAccount, apiClient.camModelToken(cam)!!)
            return AccessDecision.Reuse(GrantRef(request.episode, tokenAccount.ref()), quote(request, action, tokenAccount, price))
        }

        if (kind == PaidShowKind.TICKET && !policy.autoPayTicket) return AccessDecision.Wait("payment_disabled: autoPayTicket is off", retry = false)
        if (kind == PaidShowKind.PER_MINUTE && !policy.autoPayGroup) {
            revokeEpisodeTokens(request.episode)
            return AccessDecision.Wait("payment_disabled: autoPayGroup is off", retry = false)
        }
        if (request.payment?.ledgerHealthy == false) return AccessDecision.Wait("needs_review: payment ledger is fail-closed", retry = true)
        if (request.payment?.blockedActions?.contains(action) == true) return AccessDecision.Wait("same_episode_purchase_blocked", retry = true)
        val price = if (kind == PaidShowKind.PER_MINUTE) groupRate(kindCam) else ticketRate(kindCam)
        if (price == null) {
            val field = if (kind == PaidShowKind.PER_MINUTE) "groupRate" else "ticketRate"
            return AccessDecision.Wait("price_unavailable: $field", retry = true)
        }
        val cap = if (kind == PaidShowKind.PER_MINUTE) policy.maxGroupRate else policy.maxTicketRate
        if (cap > 0 && price > cap) return AccessDecision.Wait(rateAboveCap(price, cap), retry = false)
        if (!fits(request, price)) {
            val remaining = request.payment?.let { if (it.dailyTokenCap == 0L) Long.MAX_VALUE else (it.dailyTokenCap - it.budgetUsed).coerceAtLeast(0) }
            return AccessDecision.Wait("daily_budget_spent: price=$price remaining=${remaining ?: 0}", retry = true)
        }
        val payer = selectPayer(request, accounts, cams, price) ?: run {
            val eligible = accounts.any { cams[it] != null && request.payment?.exhaustedAccounts?.contains(it.ref()) != true }
            return AccessDecision.Wait(insufficientReason(request, accounts, cams, price), retry = eligible)
        }
        return AccessDecision.Purchase(quote(request, action, payer, price))
    }

    private suspend fun planPrivate(request: AccessRequest, policy: XHamsterLiveAccessPolicy): AccessDecision {
        if (!policy.recordFreeSpy && !policy.autoPaySpy) return AccessDecision.Denied("private recording disabled")
        val accounts = listed(request)
        if (accounts.isEmpty()) return AccessDecision.Wait("no_account", retry = false)
        val cams = LinkedHashMap<XHamsterLiveAccount, JsonObject?>()
        val verdicts = LinkedHashMap<XHamsterLiveAccount, FreeSpyVerdict>()
        for (account in accounts) {
            val cam = readCam(request.channel.nativeId, account.cookie)
            cams[account] = cam
            if (cam != null) verdicts[account] = apiClient.freeSpyVerdict(cam)
        }
        val usable = cams.values.filterNotNull()
        if (usable.isEmpty()) return AccessDecision.Wait("insufficient_balance: account cam unavailable", retry = true)
        val tokenAccount = accounts.firstOrNull { apiClient.camModelToken(cams[it] ?: JsonObject(emptyMap())) != null }
        if (tokenAccount != null) {
            val cam = cams[tokenAccount]!!
            val token = apiClient.camModelToken(cam)!!
            val free = freeOrigin(request, tokenAccount, token, verdicts[tokenAccount] ?: apiClient.freeSpyVerdict(cam))
            if (free) {
                freeAttempts[request.episode to tokenAccount.ref()]?.let { attempt ->
                    if (attempt.state == FreeAttemptState.IN_FLIGHT || attempt.state == FreeAttemptState.ACCEPTED_PENDING_TOKEN) {
                        attempt.state = FreeAttemptState.COMPLETED
                        attempt.freeToken = token
                    } else if (attempt.state == FreeAttemptState.COMPLETED && attempt.freeToken == null) {
                        attempt.freeToken = token
                    }
                }
                rememberToken(request.episode, tokenAccount, token)
                return AccessDecision.Reuse(GrantRef(request.episode, tokenAccount.ref()))
            }
            if (!policy.autoPaySpy) {
                // A previously metered paid session must stop when its switch is turned off;
                // an external token with no paid obligation can still be reused for free.
                if (request.payment?.coveredActions?.contains(PaidAction.SPY_MINUTE) == true) {
                    revokeEpisodeTokens(request.episode)
                    return AccessDecision.Wait("payment_disabled: autoPaySpy is off", retry = false)
                }
                rememberToken(request.episode, tokenAccount, token)
                return AccessDecision.Reuse(GrantRef(request.episode, tokenAccount.ref()))
            }
            if (request.payment?.ledgerHealthy == false) return AccessDecision.Wait("needs_review: payment ledger is fail-closed", retry = true)
            val price = spyRate(cam) ?: return AccessDecision.Wait("price_unavailable: spyRate", retry = true)
            if (!covered(request, PaidAction.SPY_MINUTE)) {
                val avail = contextAvailable(request, tokenAccount, cams) ?: return AccessDecision.Wait("insufficient_balance: balance unavailable", retry = true)
                if (avail < price) return AccessDecision.Wait("insufficient_available: price=$price available=$avail", retry = true)
                if (!fits(request, price)) return AccessDecision.Wait("daily_budget_spent: price=$price", retry = true)
            }
            rememberToken(request.episode, tokenAccount, token)
            return AccessDecision.Reuse(GrantRef(request.episode, tokenAccount.ref()), quote(request, PaidAction.SPY_MINUTE, tokenAccount, price))
        }

        // Any unresolved free attempt blocks a paid fallback, even if the verdict vanishes.
        val attempts = freeAttempts.filterKeys { it.first == request.episode && it.second in request.accounts }
        if (attempts.values.any { it.state == FreeAttemptState.IN_FLIGHT || it.state == FreeAttemptState.ACCEPTED_PENDING_TOKEN }) {
            return AccessDecision.Wait("free_join_pending", retry = true)
        }
        if (attempts.values.any { it.state == FreeAttemptState.COMPLETED }) {
            // A completed free attempt stays the only obligation for this episode until a new
            // observable boundary clears it: no second PUT and no automatic paid fallback.
            return AccessDecision.Wait("free_token_waiting", retry = true)
        }
        val deniedWithVerdict = accounts.any { account ->
            verdicts[account]?.granted == true && freeAttempts[request.episode to account.ref()]?.state == FreeAttemptState.DENIED
        }
        if (deniedWithVerdict) return AccessDecision.Wait("free_join_denied", retry = true)
        val candidate = accounts.firstOrNull { account ->
            verdicts[account]?.granted == true && freeAttempts[request.episode to account.ref()] == null
        }
        if (candidate != null) {
            freeChoices[request.episode] = candidate.ref()
            return AccessDecision.JoinFree
        }
        if (!policy.autoPaySpy) {
            val text = accounts.joinToString(", ") { "${it.id}=${verdicts[it]?.wire ?: "cam-unavailable"}" }
            return AccessDecision.Denied("no free spy access: $text")
        }
        if (request.payment?.ledgerHealthy == false) return AccessDecision.Wait("needs_review: payment ledger is fail-closed", retry = true)
        if (request.payment?.blockedActions?.contains(PaidAction.SPY_MINUTE) == true) {
            return AccessDecision.Wait("same_episode_purchase_blocked", retry = true)
        }
        val priceCam = usable.firstNotNullOfOrNull { cam -> spyRate(cam)?.let { cam to it } }
        val price = priceCam?.second ?: return AccessDecision.Wait("price_unavailable: spyRate", retry = true)
        if (!fits(request, price)) {
            val remaining = request.payment?.let { if (it.dailyTokenCap == 0L) Long.MAX_VALUE else (it.dailyTokenCap - it.budgetUsed).coerceAtLeast(0) }
            return AccessDecision.Wait("daily_budget_spent: price=$price remaining=${remaining ?: 0}", retry = true)
        }
        val payer = selectPayer(request, accounts, cams, price) ?: run {
            val eligible = accounts.any { cams[it] != null && request.payment?.exhaustedAccounts?.contains(it.ref()) != true }
            return AccessDecision.Wait(insufficientReason(request, accounts, cams, price), retry = eligible)
        }
        return AccessDecision.Purchase(quote(request, PaidAction.SPY_MINUTE, payer, price))
    }

    private suspend fun contextAvailable(
        request: AccessRequest,
        account: XHamsterLiveAccount,
        cams: Map<XHamsterLiveAccount, JsonObject?>,
    ): Long? {
        val context = request.payment
        if (context != null) return context.availableByAccount[account.ref()] ?: 0L
        return directAvailable(account)
    }

    private suspend fun selectPayer(
        request: AccessRequest,
        accounts: List<XHamsterLiveAccount>,
        cams: Map<XHamsterLiveAccount, JsonObject?>,
        price: Long,
    ): XHamsterLiveAccount? {
        for (account in accounts) {
            if (cams[account] == null) continue
            if (request.payment?.exhaustedAccounts?.contains(account.ref()) == true) continue
            val available = contextAvailable(request, account, cams) ?: continue
            if (available >= price) return account
        }
        return null
    }

    private suspend fun insufficientReason(
        request: AccessRequest,
        accounts: List<XHamsterLiveAccount>,
        cams: Map<XHamsterLiveAccount, JsonObject?>,
        price: Long,
    ): String {
        val candidates = accounts.filter { cams[it] != null && request.payment?.exhaustedAccounts?.contains(it.ref()) != true }
        if (candidates.isEmpty()) return "credentials_invalid: no eligible account"
        val best = candidates.maxOfOrNull { account -> contextAvailable(request, account, cams) ?: 0L } ?: 0L
        return "insufficient_balance: price=$price available=$best"
    }

    override val grants: GrantExecutor = object : TwoPhaseGrantExecutor, BalanceReader {
        override suspend fun tokens(account: AccountRef): Long? {
            val configured = accountsByRef[account] ?: return null
            return apiClient.fetchAccountTokens(configured.cookie)
        }

        override suspend fun joinFree(request: AccessRequest): FreeJoinResult {
            val episode = request.episode
            val attempts = freeAttempts.filterKeys { it.first == episode && it.second in request.accounts }
            val pending = attempts.entries.firstOrNull { it.value.state == FreeAttemptState.IN_FLIGHT || it.value.state == FreeAttemptState.ACCEPTED_PENDING_TOKEN }
            if (pending != null) {
                val account = accountsByRef[pending.key.second] ?: return FreeJoinResult.Waiting("free_join_pending")
                val cam = readCam(request.channel.nativeId, account.cookie)
                val token = cam?.let(apiClient::camModelToken)
                if (token != null && pending.value.state != FreeAttemptState.DENIED) {
                    if (pending.value.state in setOf(FreeAttemptState.IN_FLIGHT, FreeAttemptState.ACCEPTED_PENDING_TOKEN)) {
                        pending.value.state = FreeAttemptState.COMPLETED
                        pending.value.freeToken = token
                    }
                    return FreeJoinResult.Obtained(rememberToken(episode, account, token))
                }
                return FreeJoinResult.Waiting("free_token_waiting")
            }
            val chosenRef = freeChoices.remove(episode)?.takeIf { it in request.accounts }
            val chosen = chosenRef?.let(accountsByRef::get) ?: run {
                for (account in listed(request)) {
                    val cam = readCam(request.channel.nativeId, account.cookie) ?: continue
                    if (apiClient.camModelToken(cam) != null) {
                        return FreeJoinResult.Obtained(rememberToken(episode, account, apiClient.camModelToken(cam)!!))
                    }
                    if (apiClient.freeSpyVerdict(cam).granted && freeAttempts[episode to account.ref()] == null) return@run account
                }
                null
            } ?: return FreeJoinResult.Denied("free_join_unavailable")
            if (chosen.ref() !in request.accounts) return FreeJoinResult.Denied("free_join_account_unselected")
            val key = episode to chosen.ref()
            val existing = freeAttempts[key]
            if (existing != null) return FreeJoinResult.Waiting("free_join_pending")
            val attempt = FreeAttempt(chosen.ref(), FreeAttemptState.IN_FLIGHT)
            freeAttempts[key] = attempt
            val outcome = apiClient.paidSpyShow(request.channel.nativeId, chosen)
            return when (outcome) {
                PaidCallOutcome.Accepted -> {
                    attempt.state = FreeAttemptState.ACCEPTED_PENDING_TOKEN
                    val token = pollSpyToken(request.channel.nativeId, chosen)
                    if (token != null) {
                        attempt.state = FreeAttemptState.COMPLETED
                        attempt.freeToken = token
                        FreeJoinResult.Obtained(rememberToken(episode, chosen, token))
                    } else FreeJoinResult.Waiting("free_token_waiting")
                }
                is PaidCallOutcome.Rejected -> {
                    attempt.state = FreeAttemptState.DENIED
                    FreeJoinResult.Denied("free_join_denied: ${outcome.code}")
                }
                is PaidCallOutcome.NotSent -> {
                    attempt.state = FreeAttemptState.DENIED
                    FreeJoinResult.Denied("free_join_not_sent: ${outcome.code}")
                }
                is PaidCallOutcome.Retryable, is PaidCallOutcome.Unknown -> {
                    // The request may have reached the platform; keep the free obligation open.
                    attempt.state = FreeAttemptState.ACCEPTED_PENDING_TOKEN
                    FreeJoinResult.Waiting("free_join_pending: ${(outcome as? PaidCallOutcome.Retryable)?.code ?: (outcome as? PaidCallOutcome.Unknown)?.code}")
                }
            }
        }

        override suspend fun preparePurchase(permit: PurchasePermit): PurchasePreparation {
            val quote = permit.quote
            val account = accountsByRef[quote.account]
                ?: return PurchasePreparation.Failed(GrantResult.Denied("not_sent:account_unavailable"))
            pendingQuotes[permit.operationId] = quote
            val prepared = when (quote.action) {
                PaidAction.TICKET, PaidAction.GROUP_MINUTE -> apiClient.prepareGroupShow(quote.episode.channel.nativeId, account)
                PaidAction.SPY_MINUTE -> apiClient.prepareSpyShow(quote.episode.channel.nativeId, account)
            }
            return when (prepared) {
                is PaidPreparation.Failed -> {
                    pendingQuotes.remove(permit.operationId)
                    PurchasePreparation.Failed(GrantResult.Denied("not_sent:${prepared.code}"))
                }
                is PaidPreparation.Ready -> PurchasePreparation.Ready(prepared.call)
            }
        }

        override suspend fun sendPurchase(permit: PurchasePermit, ready: PurchasePreparation.Ready): GrantResult {
            val quote = permit.quote
            val account = accountsByRef[quote.account]
                ?: return GrantResult.Unknown(permit.operationId, "payment_unknown_account_unavailable")
            val call = ready.handle as? PreparedPaidCall
                ?: return GrantResult.Denied("not_sent:missing_preparation")
            val outcome = apiClient.sendPrepared(call)
            return when (outcome) {
                PaidCallOutcome.Accepted -> {
                    val token = pollSpyToken(quote.episode.channel.nativeId, account)
                    if (token != null) {
                        pendingQuotes.remove(permit.operationId)
                        GrantResult.Obtained(rememberToken(quote.episode, account, token))
                    } else GrantResult.Waiting(permit.operationId, "paid_token_waiting")
                }
                is PaidCallOutcome.Rejected -> {
                    if (outcome.code == "credentials_invalid") GrantResult.Denied("credentials_invalid: ${outcome.code}")
                    else GrantResult.Denied("payment_denied: ${outcome.code}")
                }
                is PaidCallOutcome.Retryable -> GrantResult.Denied("payment_retryable: ${outcome.code}")
                is PaidCallOutcome.NotSent -> GrantResult.Denied("not_sent: ${outcome.code}")
                is PaidCallOutcome.Unknown -> GrantResult.Unknown(permit.operationId, outcome.code)
            }
        }

        override suspend fun purchase(permit: PurchasePermit): GrantResult =
            when (val prepared = preparePurchase(permit)) {
                is PurchasePreparation.Failed -> prepared.result
                is PurchasePreparation.Ready -> sendPurchase(permit, prepared)
            }

        override suspend fun check(operation: OperationId): GrantResult {
            val descriptor = OperationCodec.decode(operation) ?: return GrantResult.Waiting(operation, "paid_token_waiting")
            if (descriptor.platform != XHAMSTERLIVE_PLATFORM_ID) return GrantResult.Waiting(operation, "paid_token_waiting")
            val account = config.accounts.firstOrNull { it.id == descriptor.accountId } ?: return GrantResult.Denied("credentials_invalid: account unavailable")
            val cam = readCam(descriptor.nativeId, account.cookie) ?: return GrantResult.Waiting(operation, "paid_token_waiting")
            val token = apiClient.camModelToken(cam) ?: return GrantResult.Waiting(operation, "paid_token_waiting")
            val episode = pendingQuotes[operation]?.episode
                ?: EpisodeKey(ChannelKey(XHAMSTERLIVE_PLATFORM_ID, descriptor.nativeId), "checked")
            return GrantResult.Obtained(rememberToken(episode, account, token))
        }
    }

    private suspend fun readCam(modelId: String, cookie: String): JsonObject? =
        try { apiClient.fetchCamInfo(modelId, cookie) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun revokeEpisodeTokens(episode: EpisodeKey) {
        for (grant in tokensByGrant.keys.toList()) if (grant.episode == episode) tokensByGrant.remove(grant)
    }

    private suspend fun pollSpyToken(modelId: String, account: XHamsterLiveAccount): String? {
        readCam(modelId, account.cookie)?.let(apiClient::camModelToken)?.let { return it }
        val attempts = config.spyTokenPollAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            delay(if (attempt == 1) config.spyTokenPollDelay else config.spyTokenPollRetryDelay)
            val cam = readCam(modelId, account.cookie) ?: continue
            apiClient.camModelToken(cam)?.let { return it }
        }
        return null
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

    override val avatars: AvatarProvider = AvatarProvider { channel ->
        apiClient.fetchAvatar(channel.nativeId)
    }

    override val events = XHamsterLiveEventSource(
        hosts = config.hosts, apiClient = apiClient, episodeTracker = episodeTracker, versionGen = versionGen,
        httpClientProvider = httpClientProvider, wsUrlBuilder = wsUrlBuilder, ioDispatcher = ioDispatcher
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

    private fun publicAccounts(accounts: List<XHamsterLiveAccount>): List<PublicAccount> {
        val defaults = XHamsterLiveConfig.defaultAccountRefs(config.accounts)
        return accounts.map { PublicAccount(it.id, it.userId, it.username, it.coins, it.ref() in defaults) }
    }

    override fun users() = publicAccounts(accountSnapshots)

    override fun defaultAccounts(): Set<AccountRef> = XHamsterLiveConfig.defaultAccountRefs(config.accounts)

    override val backgroundAccountRefresh: Boolean
        get() = config.configPath != null && config.accounts.isNotEmpty()

    /**
     * Refreshes display-only coins from the website using each account cookie. The config file
     * update is atomic and re-reads the file so unrelated edits are preserved. Payment decisions
     * continue to read live tokens independently.
     */
    override suspend fun refreshUsers(): List<PublicAccount> {
        val accounts = config.accounts
        if (accounts.isEmpty()) return emptyList()
        suspend fun refreshExpired(now: Long): List<PublicAccount> = balanceRefreshLock.withLock {
            var next = accountSnapshots
            var changed = false
            for (account in accounts) {
                val last = balanceRefreshedAt[account.id]
                if (last != null && now >= last && now - last < balanceRefreshTtlMs) continue
                val tokens = try {
                    apiClient.fetchAccountTokens(account.cookie)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (tokens != null) {
                    balanceRefreshedAt[account.id] = now
                    if (next.any { it.id == account.id && it.coins != tokens }) {
                        next = next.map { if (it.id == account.id) it.copy(coins = tokens) else it }
                        changed = true
                    }
                }
            }
            if (changed) {
                accountSnapshots = next
                val path = config.configPath
                if (path != null) {
                    try {
                        withContext(ioDispatcher) {
                            persistXHamsterLiveAccountCoins(path, next.associate { it.id to it.coins })
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("Failed to persist XHammerLive account coins: {}", e.javaClass.simpleName, e)
                    }
                }
            }
            publicAccounts(accountSnapshots)
        }
        val now = clockMs()
        if (accounts.all { account ->
                val last = balanceRefreshedAt[account.id]
                last != null && now >= last && now - last < balanceRefreshTtlMs
            }) return users()
        return refreshExpired(now)
    }

    override suspend fun favoriteIds(users: List<Long>) = config.accounts
        .filter { it.userId in users && it.cookie.isNotBlank() }
        .flatMap { account ->
            try { apiClient.favoriteIds(account) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
        }.distinct()

    override suspend fun favoriteName(id: Long): String? =
        apiClient.fetchCamInfo(id.toString())["user"]?.jsonObject?.get("user")?.jsonObject
            ?.get("username")?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

    override fun revokeRoom(channel: ChannelKey) {
        for (grant in tokensByGrant.keys.toList()) if (grant.episode.channel == channel) tokensByGrant.remove(grant)
        for (key in freeAttempts.keys.toList()) if (key.first.channel == channel) freeAttempts.remove(key)
        for (key in freeChoices.keys.toList()) if (key.channel == channel) freeChoices.remove(key)
        for (key in pendingQuotes.keys.toList()) if (OperationCodec.decode(key)?.nativeId == channel.nativeId) pendingQuotes.remove(key)
    }

    override suspend fun heartbeatActiveSessions(activeChannels: Set<ChannelKey>) {
        val targets = linkedMapOf<Pair<String, AccountRef>, XHamsterLiveAccount>()
        for (grant in tokensByGrant.keys) {
            val accountRef = grant.account ?: continue
            if (grant.episode.channel !in activeChannels || !grant.episode.occurrence.startsWith("private-")) continue
            val account = accountsByRef[accountRef] ?: continue
            targets.putIfAbsent(grant.episode.channel.nativeId to accountRef, account)
        }
        for ((target, account) in targets) {
            try {
                apiClient.heartbeatSpyShow(target.first, account)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep the recording alive; the next interval retries the keep-alive.
            }
        }
    }

    override suspend fun close() {
        tokensByGrant.clear()
        freeAttempts.clear()
        freeChoices.clear()
        pendingQuotes.clear()
        apiClient.close()
    }
}

private fun field(root: JsonObject, vararg keys: String): JsonElement? {
    if (keys.isEmpty()) return root
    var current: JsonObject? = root
    for (i in 0 until keys.size - 1) current = current?.get(keys[i]) as? JsonObject
    return current?.get(keys.last())
}
private fun positiveLong(element: JsonElement?): Long? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.booleanOrNull != null) return null
    val text = primitive.content.trim()
    if (!INTEGER_TEXT.matches(text)) return null
    val value = text.toLongOrNull() ?: return null
    return value.takeIf { it > 0 }
}
private fun ticketRate(cam: JsonObject): Long? =
    positiveLong(field(cam, "user", "user", "ticketRate"))
        ?: positiveLong(field(cam, "cam", "show", "details", "rates", "ticketRate"))
private fun groupRate(cam: JsonObject): Long? =
    positiveLong(field(cam, "user", "user", "groupRate"))
        ?: positiveLong(field(cam, "cam", "show", "details", "rates", "groupRate"))
private fun spyRate(cam: JsonObject): Long? = positiveLong(field(cam, "user", "user", "spyRate"))
private fun paidKindWire(cam: JsonObject): String? =
    (field(cam, "cam", "show", "details", "groupShow", "type") as? JsonPrimitive)?.contentOrNull
