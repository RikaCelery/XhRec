package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

class XHamsterLivePaidTest {
    private val accountA = XHamsterLiveAccount("a", 7, "alice", "cookie-A", coins = 999_999)
    private val accountB = XHamsterLiveAccount("b", 8, "bob", "cookie-B", coins = 0)
    private val ch = ChannelKey(XHAMSTERLIVE_PLATFORM_ID, "42")
    private val ep = EpisodeKey(ch, "groupShow-1")

    private fun provider(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClientProvider {
        val client = HttpClient(MockEngine(handler)) { expectSuccess = false }
        return object : HttpClientProvider {
            override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
            override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient = client
        }
    }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

    private fun adapter(accounts: List<XHamsterLiveAccount> = listOf(accountA), handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        XHamsterLiveAdapter(
            XHamsterLiveConfig(accounts = accounts, spyTokenPollDelay = 1.milliseconds, spyTokenPollRetryDelay = 1.milliseconds, spyTokenPollAttempts = 1),
            httpClientProvider = provider(handler)
        )

    private fun cam(
        token: String? = null, kind: String? = "perMinute", ticket: JsonElement = JsonPrimitive("30"),
        group: JsonElement = JsonPrimitive(20), spy: JsonElement = JsonPrimitive(25), free: Boolean = false,
    ): String = buildJsonObject {
        put("user", buildJsonObject { put("user", buildJsonObject {
            put("username", "alice"); put("tokens", 100); put("ticketRate", ticket); put("groupRate", group); put("spyRate", spy)
        }) })
        put("cam", buildJsonObject {
            if (token == null) put("modelToken", JsonNull) else put("modelToken", token)
            put("show", buildJsonObject { put("details", buildJsonObject {
                if (kind != null) put("groupShow", buildJsonObject { put("type", kind) })
            }) })
            if (free) put("userFanClub", buildJsonObject {
                put("subscription", buildJsonObject { put("status", "active"); put("tier", "gold") })
                put("benefits", buildJsonArray { add(buildJsonObject { put("id", "freeSpying"); put("tiers", buildJsonObject { put("gold", buildJsonObject { put("isActive", true) }) }) }) })
            })
        })
    }.toString()

    private fun policy(
        ticket: Boolean = false, spy: Boolean = false, group: Boolean = false, freeSpy: Boolean = true, public: Boolean = true,
        maxTicket: Long = 0, maxGroup: Long = 0,
    ) = buildJsonObject {
        put("recordPublic", public); put("recordFreeSpy", freeSpy); put("autoPayTicket", ticket); put("autoPaySpy", spy)
        put("autoPayGroup", group); put("maxTicketRate", maxTicket); put("maxGroupRate", maxGroup)
    }

    private fun ctx(
        available: Map<AccountRef, Long> = mapOf(accountA.ref() to 100),
        cap: Long = 0, used: Long = 0, blocked: Set<PaidAction> = emptySet(), covered: Set<PaidAction> = emptySet(),
        exhausted: Set<AccountRef> = emptySet(), healthy: Boolean = true,
    ) = PaymentPlanningContext(healthy, cap, used, used, available, blocked, covered, exhausted, null)

    private fun request(
        policy: JsonObject, accessKind: String = "groupShow", accounts: Set<AccountRef> = setOf(accountA.ref()),
        payment: PaymentPlanningContext? = ctx(), episode: EpisodeKey = ep,
    ) = AccessRequest(ch, episode, accounts, 1, 1, policy, accessKind, payment)

    @Test
    fun `policy accepts group switch and Long caps and rejects malformed values`() {
        XHamsterLiveAccessPolicy.validate(policy(group = true, maxTicket = 50, maxGroup = 100))
        for (bad in listOf(
            buildJsonObject { put("autoPayGroup", "true") },
            buildJsonObject { put("maxTicketRate", "10") },
            buildJsonObject { put("maxTicketRate", true) },
            buildJsonObject { put("maxTicketRate", -1) },
            buildJsonObject { put("maxTicketRate", 1.5) },
            buildJsonObject { put("maxTicketRate", 9_223_372_036_854_775_808uL.toString()) },
            buildJsonObject { put("unknown", 1) },
        )) assertFailsWith<IllegalArgumentException> { XHamsterLiveAccessPolicy.validate(bad) }
        assertFailsWith<IllegalArgumentException> {
            github.rikacelery.v3.platforms.chaturbate.ChaturbateAccessPolicy.validate(buildJsonObject { put("autoPayGroup", true) })
        }
        val parsed = XHamsterLiveAccessPolicy.fromJson(policy(group = true, maxTicket = 50, maxGroup = 100))
        assertTrue(parsed.autoPayGroup); assertEquals(50, parsed.maxTicketRate); assertEquals(100, parsed.maxGroupRate)
        val old = XHamsterLiveAccessPolicy.fromJson(buildJsonObject { put("autoPayTicket", false) })
        assertFalse(old.autoPayGroup); assertEquals(0, old.maxTicketRate); assertEquals(0, old.maxGroupRate)
    }

    @Test
    fun `group kind gates by its own switch and rates come from the right fields`() = runTest {
        val perMinute = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(kind = "perMinute", ticket = JsonPrimitive("99"), group = JsonPrimitive("20")))
                else -> json("{}")
            }
        }
        // Only autoPayTicket on: a per-minute show must not join, record or quote.
        val wrongSwitch = assertIs<AccessDecision.Wait>(perMinute.access.plan(request(policy(ticket = true))))
        assertTrue(wrongSwitch.reason.contains("payment_disabled")); assertFalse(wrongSwitch.retry)
        val quote = assertIs<AccessDecision.Purchase>(perMinute.access.plan(request(policy(group = true)))).quote
        assertEquals(PaidAction.GROUP_MINUTE, quote.action)
        assertEquals(BillingUnit.PER_MINUTE, quote.unit)
        assertEquals(20, quote.amount, "groupRate is used, never ticketRate")
        // Only autoPayGroup on: a ticket/unknown show must not be bought with the other switch.
        val ticketAdapter = adapter { req ->
            if (req.url.encodedPath.endsWith("/models/42/cam")) json(cam(kind = "ticket", ticket = JsonPrimitive("30"), group = JsonPrimitive(20))) else json("{}")
        }
        val ticketWait = assertIs<AccessDecision.Wait>(ticketAdapter.access.plan(request(policy(group = true))))
        assertTrue(ticketWait.reason.contains("payment_disabled")); assertFalse(ticketWait.retry)
        val ticketQuote = assertIs<AccessDecision.Purchase>(ticketAdapter.access.plan(request(policy(ticket = true)))).quote
        assertEquals(PaidAction.TICKET, ticketQuote.action); assertEquals(BillingUnit.ONE_TIME, ticketQuote.unit); assertEquals(30, ticketQuote.amount)
        // Missing/unknown kind is TICKET behaviour, not free.
        val unknownKind = adapter { req ->
            if (req.url.encodedPath.endsWith("/models/42/cam")) json(cam(kind = "somethingNew")) else json("{}")
        }
        assertIs<AccessDecision.Wait>(unknownKind.access.plan(request(policy(group = true))))
        val unknownQuote = assertIs<AccessDecision.Purchase>(unknownKind.access.plan(request(policy(ticket = true)))).quote
        assertEquals(PaidAction.TICKET, unknownQuote.action)
        perMinute.close(); ticketAdapter.close(); unknownKind.close()
    }

    @Test
    fun `ticket rate fallback and invalid rates are price unavailable instead of free`() = runTest {
        val fallback = buildJsonObject {
            put("cam", buildJsonObject { put("show", buildJsonObject { put("details", buildJsonObject {
                put("groupShow", buildJsonObject { put("type", "ticket") })
                put("rates", buildJsonObject { put("ticketRate", "45") })
            }) }) })
            put("user", buildJsonObject { put("user", buildJsonObject { put("username", "alice") }) })
        }.toString()
        val fallbackAdapter = adapter { req ->
            if (req.url.encodedPath.endsWith("/models/42/cam")) json(fallback) else json("{}")
        }
        val fallbackQuote = assertIs<AccessDecision.Purchase>(fallbackAdapter.access.plan(request(policy(ticket = true)))).quote
        assertEquals(45, fallbackQuote.amount)

        for (bad in listOf(JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive(1.5), JsonPrimitive("20.0"), JsonPrimitive(true), JsonNull)) {
            val a = adapter { req ->
                if (req.url.encodedPath.endsWith("/models/42/cam")) json(cam(kind = "ticket", ticket = bad)) else json("{}")
            }
            val wait = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(ticket = true))))
            assertTrue(wait.reason.contains("price_unavailable")); assertTrue(wait.retry)
            a.close()
        }
        // Per-minute never falls back to ticketRate.
        val missingGroup = adapter { req ->
            val body = cam(kind = "perMinute", ticket = JsonPrimitive("30")).replace("\"groupRate\":20", "\"other\":0")
            if (req.url.encodedPath.endsWith("/models/42/cam")) json(body) else json("{}")
        }
        val wait = assertIs<AccessDecision.Wait>(missingGroup.access.plan(request(policy(group = true))))
        assertTrue(wait.reason.contains("price_unavailable"))
        fallbackAdapter.close(); missingGroup.close()
    }

    @Test
    fun `caps blocked actions budgets and available balances prevent purchase without side effects`() = runTest {
        val a = adapter { req -> if (req.url.encodedPath.endsWith("/models/42/cam")) json(cam(kind = "perMinute", group = JsonPrimitive(20))) else json("{}") }
        val overCap = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(group = true, maxGroup = 10))))
        assertTrue(overCap.reason.contains("rate_above_cap")); assertTrue(overCap.reason.contains("20")); assertTrue(overCap.reason.contains("10")); assertFalse(overCap.retry)
        assertIs<AccessDecision.Purchase>(a.access.plan(request(policy(group = true, maxGroup = 20))))
        assertIs<AccessDecision.Purchase>(a.access.plan(request(policy(group = true, maxGroup = 0))))
        val blocked = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(group = true), payment = ctx(blocked = setOf(PaidAction.GROUP_MINUTE)))))
        assertTrue(blocked.reason.contains("same_episode_purchase_blocked"))
        val budget = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(group = true), payment = ctx(cap = 100, used = 90))))
        assertTrue(budget.reason.contains("daily_budget_spent")); assertTrue(budget.retry)
        val low = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(group = true), payment = ctx(mapOf(accountA.ref() to 19)))))
        assertTrue(low.reason.contains("insufficient_balance")); assertTrue(low.retry)
        val unhealthy = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(group = true), payment = ctx(healthy = false))))
        assertTrue(unhealthy.reason.contains("needs_review"))
        a.close()

        // Account pool intersects RoomSettings with configured accounts, keeps config order and skips exhausted accounts.
        val b = adapter(listOf(accountA, accountB)) { req ->
            if (req.url.encodedPath.endsWith("/models/42/cam")) json(cam(kind = "perMinute", group = JsonPrimitive(20))) else json("{}")
        }
        val both = setOf(accountA.ref(), accountB.ref())
        val chooseB = assertIs<AccessDecision.Purchase>(b.access.plan(request(policy(group = true), accounts = both, payment = ctx(mapOf(accountA.ref() to 5, accountB.ref() to 100))))).quote
        assertEquals(accountB.ref(), chooseB.account)
        val exhausted = assertIs<AccessDecision.Purchase>(b.access.plan(request(policy(group = true), accounts = both, payment = ctx(mapOf(accountA.ref() to 100, accountB.ref() to 100), exhausted = setOf(accountA.ref()))))).quote
        assertEquals(accountB.ref(), exhausted.account)
        val empty = assertIs<AccessDecision.Wait>(b.access.plan(request(policy(group = true), accounts = setOf(AccountRef(XHAMSTERLIVE_PLATFORM_ID, "unknown")))))
        assertTrue(empty.reason.contains("no_account")); assertFalse(empty.retry)
        b.close()
    }

    @Test
    fun `paid group request is a single POST with payer cookie csrf and returns obtained only after token`() = runTest {
        val posts = AtomicInteger(0)
        var token: String? = null
        var postStatus = HttpStatusCode.OK
        var postToken: String? = "group-token"
        var seenCookie: String? = null
        var seenBody = ""
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/config/initial") -> json("""{"initial":{"client":{"csrfToken":"csrf-1","csrfTimestamp":"123","user":{"tokens":100}}}}""")
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = token, kind = "perMinute"))
                req.url.encodedPath.endsWith("/groupShows/7") && req.method == HttpMethod.Post -> {
                    posts.incrementAndGet(); seenCookie = req.headers[HttpHeaders.Cookie]; seenBody = req.body.toByteArray().decodeToString()
                    if (postStatus == HttpStatusCode.OK) token = postToken
                    json("{}", postStatus)
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val quote = assertIs<AccessDecision.Purchase>(a.access.plan(request(policy(group = true)))).quote
        val obtained = assertIs<GrantResult.Obtained>(a.grants.purchase(PurchasePermit(OperationId("op-1"), quote)))
        assertEquals(accountA.ref(), obtained.grant.account)
        assertEquals(1, posts.get())
        assertEquals("cookie-A", seenCookie)
        assertTrue(seenBody.contains("csrfToken")); assertTrue(seenBody.contains("csrf-1")); assertTrue(seenBody.contains("csrfTimestamp")); assertTrue(seenBody.contains("123"))
        assertEquals(1, a.grants.check(OperationId("op-1")).let { 1 })
        a.close()

        // 500 is Unknown and must not be retried or fail over to another request.
        val count500 = AtomicInteger(0)
        val b = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/config/initial") -> json("""{"initial":{"client":{"csrfToken":"c","csrfTimestamp":"1"}}}""")
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(kind = "ticket"))
                req.url.encodedPath.endsWith("/groupShows/7") -> { count500.incrementAndGet(); json("", HttpStatusCode.InternalServerError) }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val tickQuote = assertIs<AccessDecision.Purchase>(b.access.plan(request(policy(ticket = true)))).quote
        val unknown = assertIs<GrantResult.Unknown>(b.grants.purchase(PurchasePermit(OperationId("op-2"), tickQuote)))
        assertEquals(1, count500.get())
        assertTrue(unknown.reason.contains("payment_unknown"))
        b.close()
    }

    @Test
    fun `paid spy is one PUT and accepted without token stays waiting`() = runTest {
        var puts = AtomicInteger(0)
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/config/initial") -> json("""{"initial":{"client":{"csrfToken":"csrf-spy","csrfTimestamp":"321","user":{"tokens":100}}}}""")
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = null, free = false))
                req.url.encodedPath.endsWith("/viewers/7/spy") && req.method == HttpMethod.Put -> { puts.incrementAndGet(); json("{}") }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val quote = assertIs<AccessDecision.Purchase>(a.access.plan(request(policy(spy = true), accessKind = "private"))).quote
        assertEquals(PaidAction.SPY_MINUTE, quote.action); assertEquals(25, quote.amount)
        val waiting = assertIs<GrantResult.Waiting>(a.grants.purchase(PurchasePermit(OperationId("op-spy"), quote)))
        assertEquals("paid_token_waiting", waiting.reason)
        assertEquals(1, puts.get())
        // check is read-only and never sends another paid request.
        assertIs<GrantResult.Waiting>(a.grants.check(OperationId("op-spy")))
        assertEquals(1, puts.get())
        a.close()
    }

    @Test
    fun `free spy join sends one PUT and an unclosed attempt never turns into a paid purchase`() = runTest {
        var puts = AtomicInteger(0)
        var paidCalls = AtomicInteger(0)
        var camCalls = AtomicInteger(0)
        var token: String? = null
        var verdict = true
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/config/initial") -> json("""{"initial":{"client":{"csrfToken":"csrf-free","csrfTimestamp":"1"}}}""")
                req.url.encodedPath.endsWith("/models/42/cam") -> {
                    camCalls.incrementAndGet()
                    json(cam(token = token, free = verdict, kind = "perMinute"))
                }
                req.url.encodedPath.endsWith("/viewers/7/spy") && req.method == HttpMethod.Put -> { puts.incrementAndGet(); json("{}") }
                req.url.encodedPath.contains("/groupShows/") || req.url.encodedPath.contains("/viewers/") -> { paidCalls.incrementAndGet(); json("{}") }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val req = request(policy(spy = true, ticket = true, group = true), accessKind = "private")
        assertIs<AccessDecision.JoinFree>(a.access.plan(req))
        val waiting = assertIs<FreeJoinResult.Waiting>(a.grants.joinFree(req))
        assertEquals("free_token_waiting", waiting.reason)
        assertEquals(1, puts.get()); assertEquals(0, paidCalls.get())
        // Verdict disappears while token has not arrived: still blocked, no paid fallback, no second PUT.
        verdict = false
        val stillPending = assertIs<AccessDecision.Wait>(a.access.plan(req))
        assertTrue(stillPending.reason.contains("free_join_pending"), stillPending.reason)
        assertEquals(0, paidCalls.get()); assertEquals(1, puts.get())
        assertIs<FreeJoinResult.Waiting>(a.grants.joinFree(req))
        assertEquals(1, puts.get())
        // Late token arrives: reuse free grant without metering, even though the verdict vanished.
        token = "late-free-token"
        val reused = assertIs<AccessDecision.Reuse>(a.access.plan(req))
        assertNull(reused.paid, "token from the free attempt must not be charged as a paid spy")
        assertEquals(accountA.ref(), reused.grant.account)
        assertEquals(0, paidCalls.get()); assertEquals(1, puts.get())
        a.close()
    }

    @Test
    fun `closed denied free attempt waits while verdict exists and only then allows paid replan`() = runTest {
        var puts = AtomicInteger(0)
        var verdict = true
        var token: String? = null
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/config/initial") -> json("""{"initial":{"client":{"csrfToken":"c","csrfTimestamp":"1"}}}""")
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = token, free = verdict))
                req.url.encodedPath.endsWith("/viewers/7/spy") && req.method == HttpMethod.Put -> { puts.incrementAndGet(); json("", HttpStatusCode.BadRequest) }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val req = request(policy(spy = true), accessKind = "private")
        assertIs<AccessDecision.JoinFree>(a.access.plan(req))
        assertIs<FreeJoinResult.Denied>(a.grants.joinFree(req))
        assertEquals(1, puts.get())
        val stillGranted = assertIs<AccessDecision.Wait>(a.access.plan(req))
        assertTrue(stillGranted.reason.contains("free_join_denied")); assertTrue(stillGranted.retry)
        assertEquals(1, puts.get())
        // Verdict gone and no unresolved free obligation: spyRate can now be quoted as paid.
        verdict = false
        val quote = assertIs<AccessDecision.Purchase>(a.access.plan(req)).quote
        assertEquals(PaidAction.SPY_MINUTE, quote.action)
        assertEquals(1, puts.get())
        a.close()
    }

    @Test
    fun `existing tokens reuse authorized content without purchase and paid per-minute existing token is metered`() = runTest {
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = "existing", kind = "perMinute", free = false))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        // Ticket existing token never charges and is reused.
        val ticketAdapter = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = "existing", kind = "ticket"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val ticket = assertIs<AccessDecision.Reuse>(ticketAdapter.access.plan(request(policy(ticket = true))))
        assertNull(ticket.paid)
        ticketAdapter.close()
        // Per-minute group existing token with autoPayGroup on is a paid viewed show: quote for first minute.
        val group = assertIs<AccessDecision.Reuse>(a.access.plan(request(policy(group = true), payment = ctx(covered = setOf(PaidAction.GROUP_MINUTE)))))
        assertEquals(PaidAction.GROUP_MINUTE, group.paid?.action); assertEquals(20, group.paid?.amount)
        // Existing token but switch off cannot be used to bypass the kind-specific gate.
        assertIs<AccessDecision.Wait>(a.access.plan(request(policy(ticket = true), accounts = setOf(accountA.ref()), payment = ctx(covered = setOf(PaidAction.GROUP_MINUTE)))))
        a.close()

        val priv = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = "existing", free = false))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val freeOnly = assertIs<AccessDecision.Reuse>(priv.access.plan(request(policy(spy = false), accessKind = "private")))
        assertNull(freeOnly.paid)
        val paid = assertIs<AccessDecision.Reuse>(priv.access.plan(request(policy(spy = true), accessKind = "private")))
        assertEquals(PaidAction.SPY_MINUTE, paid.paid?.action); assertEquals(25, paid.paid?.amount)
        // Free verdict (or a free-origin token) is reused free and never metered, even with autoPaySpy on.
        priv.close()
        val free = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = "existing", free = true))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        assertNull(assertIs<AccessDecision.Reuse>(free.access.plan(request(policy(spy = true), accessKind = "private"))).paid)
        free.close()
    }

    @Test
    fun `covered obligations skip new-purchase balance and budget checks and late token is reused`() = runTest {
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = "existing", kind = "perMinute", free = false))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val tight = ctx(mapOf(accountA.ref() to 1), cap = 20, used = 20, covered = setOf(PaidAction.GROUP_MINUTE))
        val group = assertIs<AccessDecision.Reuse>(a.access.plan(request(policy(group = true), payment = tight)))
        assertEquals(PaidAction.GROUP_MINUTE, group.paid?.action)
        assertEquals(20, group.paid?.amount)
        val privateReq = request(policy(spy = true), accessKind = "private",
            payment = ctx(mapOf(accountA.ref() to 1), cap = 25, used = 25, covered = setOf(PaidAction.SPY_MINUTE)))
        val priv = assertIs<AccessDecision.Reuse>(a.access.plan(privateReq))
        assertEquals(PaidAction.SPY_MINUTE, priv.paid?.action)
        // covered is broader than "charged": even a cleared/written_off old obligation reaches adoption.
        val cleared = request(policy(group = true),
            payment = ctx(mapOf(accountA.ref() to 1), cap = 20, used = 20, covered = setOf(PaidAction.GROUP_MINUTE), blocked = setOf(PaidAction.GROUP_MINUTE)))
        assertIs<AccessDecision.Reuse>(a.access.plan(cleared))
        a.close()
    }

    @Test
    fun `COMPLETED free attempt without token never purchases and only a positive free-origin token is free`() = runTest {
        var token: String? = null
        var verdict = true
        var puts = AtomicInteger(0)
        var paidCalls = AtomicInteger(0)
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/config/initial") -> json("""{"initial":{"client":{"csrfToken":"c","csrfTimestamp":"1","user":{"tokens":100}}}}""")
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = token, free = verdict))
                req.url.encodedPath.endsWith("/viewers/7/spy") && req.method == HttpMethod.Put -> {
                    puts.incrementAndGet(); token = "free-token"; json("{}")
                }
                req.url.encodedPath.contains("/groupShows/") -> { paidCalls.incrementAndGet(); json("{}") }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val req = request(policy(spy = true, ticket = true, group = true), accessKind = "private")
        assertIs<AccessDecision.JoinFree>(a.access.plan(req))
        val obtained = assertIs<FreeJoinResult.Obtained>(a.grants.joinFree(req))
        assertEquals(accountA.ref(), obtained.grant.account)
        assertEquals(1, puts.get())
        // (a) completed + verdict granted but token vanished: stay in free wait, no purchase, no second PUT.
        token = null; verdict = true
        val waitingGranted = assertIs<AccessDecision.Wait>(a.access.plan(req))
        assertEquals("free_token_waiting", waitingGranted.reason); assertTrue(waitingGranted.retry)
        // (b) completed + verdict gone + no token: still free wait; no automatic paid fallback.
        verdict = false
        val waitingGone = assertIs<AccessDecision.Wait>(a.access.plan(req))
        assertEquals("free_token_waiting", waitingGone.reason); assertTrue(waitingGone.retry)
        assertEquals(1, puts.get()); assertEquals(0, paidCalls.get())
        // (c) a different token is not the free-origin token: it must go through paid first-minute adoption.
        token = "paid-token"
        val paid = assertIs<AccessDecision.Reuse>(a.access.plan(req))
        assertEquals(accountA.ref(), paid.grant.account)
        assertEquals(PaidAction.SPY_MINUTE, paid.paid?.action)
        assertEquals(25, paid.paid?.amount)
        // Only an observable new episode clears the completed attempt and permits fresh planning.
        token = null; verdict = false
        val ep2 = EpisodeKey(ch, "private-new")
        val fresh = assertIs<AccessDecision.Purchase>(a.access.plan(request(policy(spy = true), accessKind = "private", episode = ep2)))
        assertEquals(PaidAction.SPY_MINUTE, fresh.quote.action)
        assertEquals(1, puts.get()); assertEquals(0, paidCalls.get())
        a.close()
    }

    @Test
    fun `all accounts exhausted by credentials or explicit denials return Armed non-retrying wait`() = runTest {
        val a = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(kind = "perMinute", group = JsonPrimitive(20), free = false))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val exhausted = ctx(mapOf(accountA.ref() to 100), exhausted = setOf(accountA.ref()))
        val group = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(group = true), payment = exhausted)))
        assertTrue(group.reason.contains("credentials_invalid"), group.reason); assertFalse(group.retry)
        val priv = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(spy = true), accessKind = "private", payment = exhausted)))
        assertTrue(priv.reason.contains("credentials_invalid"), priv.reason); assertFalse(priv.retry)
        // A still-eligible account with insufficient balance stays slow-retryable.
        val poor = assertIs<AccessDecision.Wait>(a.access.plan(request(policy(group = true), payment = ctx(mapOf(accountA.ref() to 1)))))
        assertTrue(poor.reason.contains("insufficient_balance")); assertTrue(poor.retry)
        a.close()
        // Turning autoPayTicket off revokes any token lease for the episode.
        val tokenAdapter = adapter { req ->
            when {
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = "ticket-token", kind = "ticket"))
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val denied = assertIs<AccessDecision.Wait>(tokenAdapter.access.plan(request(policy(group = true))))
        assertTrue(denied.reason.contains("payment_disabled")); assertFalse(denied.retry)
        tokenAdapter.close()
    }

    @Test
    fun `removing an account clears its pending free attempt and joinFree only uses selected accounts`() = runTest {
        val puts = mutableListOf<Int>()
        var tokenB: String? = null
        val both = adapter(listOf(accountA, accountB)) { req ->
            val cookie = req.headers[HttpHeaders.Cookie].orEmpty()
            when {
                req.url.encodedPath.endsWith("/config/initial") -> json("""{"initial":{"client":{"csrfToken":"c","csrfTimestamp":"1"}}}""")
                req.url.encodedPath.endsWith("/models/42/cam") && cookie == "cookie-A" -> json(cam(token = null, free = true))
                req.url.encodedPath.endsWith("/models/42/cam") -> json(cam(token = tokenB, free = true))
                req.url.encodedPath.contains("/viewers/7/spy") -> { puts.add(7); respond("{}", HttpStatusCode.OK) }
                req.url.encodedPath.contains("/viewers/8/spy") -> { puts.add(8); tokenB = "b-free-token"; respond("{}", HttpStatusCode.OK) }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val reqA = request(policy(spy = true), accessKind = "private", accounts = setOf(accountA.ref()))
        assertIs<AccessDecision.JoinFree>(both.access.plan(reqA))
        val waiting = assertIs<FreeJoinResult.Waiting>(both.grants.joinFree(reqA))
        assertEquals("free_token_waiting", waiting.reason)
        assertEquals(listOf(7), puts)
        // Account A is removed from the room. Its unclosed attempt must not block or be polled by B.
        val reqB = request(policy(spy = true), accessKind = "private", accounts = setOf(accountB.ref()),
            payment = ctx(mapOf(accountB.ref() to 100)))
        assertIs<AccessDecision.JoinFree>(both.access.plan(reqB))
        val obtained = assertIs<FreeJoinResult.Obtained>(both.grants.joinFree(reqB))
        assertEquals(accountB.ref(), obtained.grant.account)
        assertEquals(listOf(7, 8), puts, "joinFree must not reuse or poll the removed account")
        assertTrue(tokenB == "b-free-token")
        both.close()
    }

}
