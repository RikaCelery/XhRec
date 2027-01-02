package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.data.Room
import github.rikacelery.v3.data.RoomSettings
import github.rikacelery.v3.data.SystemConfig
import github.rikacelery.v3.payments.*
import github.rikacelery.v3.platform.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import kotlin.test.*

class PaymentRoutesTest {
    @TempDir lateinit var dir: File
    private val token = "test"

    private fun HttpRequestBuilder.auth() { header(HttpHeaders.Authorization, "Bearer $token") }
    private suspend fun io.ktor.client.HttpClient.postForm(path: String, body: String) = post(path) {
        auth(); contentType(ContentType.Application.FormUrlEncoded); setBody(body)
    }

    private fun runtime(scope: CoroutineScope): RecorderRuntime {
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, token)
        return RecorderRuntime(PlatformRegistry(emptyList()), config, scope)
    }

    @Test
    fun `spend and cap endpoints are available on root and v2 and persist valid Long values`() = testApplication {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = runtime(scope)
        runtime.start()
        try {
            application { HttpServerComponent(SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, token), runtime).installApplication(this) }
            assertEquals(HttpStatusCode.OK, client.postForm("/api/v2/spend/cap", "cap=50").status)
            assertEquals(50, runtime.payments.ledger.cap())
            val persisted = Json.parseToJsonElement(File(dir, "payments.json").readText()).jsonObject
            assertEquals(50, persisted["dailyTokenCap"]?.jsonPrimitive?.long)
            for (path in listOf("/spend", "/api/v2/spend")) {
                val body = client.get(path) { auth() }.bodyAsText()
                val json = Json.parseToJsonElement(body).jsonObject
                assertEquals(0, json["spent24h"]?.jsonPrimitive?.long)
                assertEquals(50, json["cap"]?.jsonPrimitive?.long)
                for (kind in listOf("ticket", "group", "private")) {
                    assertEquals(0, json["kinds"]?.jsonObject?.get(kind)?.jsonPrimitive?.long)
                }
            }
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/spend/cap", "cap=-1").status)
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/spend/cap", "cap=1.5").status)
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/api/v2/spend/cap", "cap=abc").status)
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/api/v2/spend/cap", "").status)
            assertEquals(50, runtime.payments.ledger.cap())
            val dashboard = Json.parseToJsonElement(client.get("/dashboard") { auth() }.bodyAsText()).jsonObject
            assertEquals(50, dashboard["spend"]?.jsonObject?.get("cap")?.jsonPrimitive?.long)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v2/spend/cap") {
                contentType(ContentType.Application.FormUrlEncoded); setBody("cap=10")
            }.status)
        } finally {
            runtime.stop(); scope.cancel()
        }
    }

    @Test
    fun `manual payment endpoints enforce state codes and preserve budget accounting`() = testApplication {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val runtime = runtime(scope)
        runtime.start()
        try {
            application { HttpServerComponent(SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, token), runtime).installApplication(this) }
            val platform = PlatformId("xhamsterlive")
            val accounts = setOf(AccountRef(platform, "a"))
            fun room(id: Long): Room {
                val ch = ChannelKey(platform, "model-$id")
                return Room(id, ChannelRef(ch, "room-$id"), RoomSettings(accounts = accounts), armed = true)
            }
            suspend fun observe(id: Long, status: LiveState = LiveState.LIVE): EpisodeKey {
                val ch = room(id).channel.key
                val ep = EpisodeKey(ch, "occ-$id")
                runtime.payments.observe(room(id), BroadcastObservation(ch, status, Instant.now(), 1, ep, if (status == LiveState.LIVE) "groupShow" else null), "ticket")
                return ep
            }
            fun ticket(id: Long, ep: EpisodeKey) = Quote("q-$id", ep, PaidAction.TICKET, AccountRef(platform, "a"), 20, BillingUnit.ONE_TIME, null, 1, 1)
            val unknownResult = object : GrantExecutor, BalanceReader {
                override suspend fun tokens(account: AccountRef) = 100L
                override suspend fun purchase(permit: PurchasePermit) = GrantResult.Unknown(permit.operationId, "payment_unknown_503")
                override suspend fun check(operation: OperationId) = GrantResult.Waiting(operation, "paid_token_waiting")
            }
            observe(1)
            val unknown = assertIs<PurchaseOutcome.Waiting>(runtime.payments.purchase(room(1), ticket(1, EpisodeKey(room(1).channel.key, "occ-1")), 1, 1, accounts, unknownResult))
            val op1 = runtime.payments.snapshot().operations.single()
            assertEquals("unknown", op1.state)
            // Missing fields and unknown IDs are 400/404.
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/payments/clear", "operationId=${op1.operationId}").status)
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/api/v2/payments/clear", "operationId=${op1.operationId}&reason=%20%20").status)
            assertEquals(HttpStatusCode.NotFound, client.postForm("/api/v2/payments/clear", "operationId=missing&reason=x").status)
            // Clear unknown via v2: conservative charge retained, operation unsettled released.
            val clearedResponse = client.postForm("/api/v2/payments/clear", "operationId=${op1.operationId}&reason=lost+response&operator=alice")
            assertEquals(HttpStatusCode.OK, clearedResponse.status)
            val cleared = Json.parseToJsonElement(clearedResponse.bodyAsText()).jsonObject
            assertEquals("cleared", cleared["state"]?.jsonPrimitive?.content)
            assertEquals("alice", cleared["clearedBy"]?.jsonPrimitive?.content)
            assertEquals(20, runtime.payments.snapshot().charges.sumOf { it.amount })
            assertEquals(0, runtime.payments.snapshot().operations.single().unsettledAmount)
            assertEquals(HttpStatusCode.Conflict, client.postForm("/payments/clear", "operationId=${op1.operationId}&reason=again").status)
            assertEquals(HttpStatusCode.Conflict, client.postForm("/api/v2/payments/write-off", "operationId=${op1.operationId}&reason=x").status)
            assertEquals(HttpStatusCode.Conflict, client.postForm("/api/v2/payments/reconcile", "operationId=${op1.operationId}&reason=x").status)

            // A waiting (accepted, first minute charged) operation cannot be cleared; reconcile/write-off are allowed.
            observe(2)
            val waitingResult = object : GrantExecutor, BalanceReader {
                override suspend fun tokens(account: AccountRef) = 100L
                override suspend fun purchase(permit: PurchasePermit) = GrantResult.Waiting(permit.operationId, "paid_token_waiting")
                override suspend fun check(operation: OperationId) = GrantResult.Waiting(operation, "paid_token_waiting")
            }
            runtime.payments.purchase(room(2), ticket(2, EpisodeKey(room(2).channel.key, "occ-2")), 1, 1, accounts, waitingResult)
            val op2 = runtime.payments.snapshot().operations.last()
            assertEquals("waiting", op2.state)
            assertEquals(HttpStatusCode.Conflict, client.postForm("/api/v2/payments/clear", "operationId=${op2.operationId}&reason=x").status)
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/api/v2/payments/reconcile", "operationId=${op2.operationId}&reason=x&remainingUnsettled=21").status)
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/api/v2/payments/reconcile", "operationId=${op2.operationId}&reason=x&remainingUnsettled=-1").status)
            assertEquals(HttpStatusCode.BadRequest, client.postForm("/api/v2/payments/reconcile", "operationId=${op2.operationId}&reason=&remainingUnsettled=0").status)
            val reconciledResponse = client.postForm("/api/v2/payments/reconcile", "operationId=${op2.operationId}&reason=balance+verified&operator=alice&remainingUnsettled=5")
            assertEquals(HttpStatusCode.OK, reconciledResponse.status)
            assertEquals(5, runtime.payments.snapshot().operations.last().unsettledAmount)
            assertEquals("waiting", runtime.payments.snapshot().operations.last().state)
            assertEquals(40, runtime.payments.spentSnapshot().spent24h)
            val writeResponse = client.postForm("/payments/write-off", "operationId=${op2.operationId}&reason=accepted+stuck&operator=bob")
            assertEquals(HttpStatusCode.OK, writeResponse.status)
            assertEquals("written_off", runtime.payments.snapshot().operations.last().state)
            assertEquals(5, runtime.payments.snapshot().operations.last().unsettledAmount, "write-off does not release unsettled")
            assertEquals(40, runtime.payments.spentSnapshot().spent24h, "write-off/reconcile never refund charges")
            assertEquals(HttpStatusCode.Conflict, client.postForm("/payments/write-off", "operationId=${op2.operationId}&reason=again").status)
        } finally {
            runtime.stop(); scope.cancel()
        }
    }

    @Test
    fun `add filter autogroup and ratecap persist paid room settings without changing group alias`() = testApplication {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val platformId = PlatformId("paidroute")
        val adapter = object : PlatformAdapter {
            override val id = platformId
            override val channels = ChannelResolver { ChannelRef(ChannelKey(platformId, it), it) }
            override val media = MediaSourceResolver { error("must not resolve") }
            override fun validatePolicy(policy: JsonObject) {}
        }
        val config = SystemConfig(dir, dir, 0, false, File(dir, "rooms.json").path, token)
        val runtime = RecorderRuntime(PlatformRegistry(listOf(adapter)), config, scope)
        runtime.start()
        try {
            application { HttpServerComponent(config, runtime).installApplication(this) }
            val add = client.get("/api/v2/add?name=paid-room&platform=paidroute&autopayTicket=true&autoPaySpy=true&autoPayGroup=true&maxTicketRate=30&maxGroupRate=20") { auth() }
            assertEquals(HttpStatusCode.OK, add.status, add.bodyAsText())
            val room = runtime.requests.request<List<Room>>(github.rikacelery.v3.events.GetRooms).single()
            assertEquals(true, room.settings.accessPolicy["autoPayGroup"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, room.settings.accessPolicy["autoPayTicket"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, room.settings.accessPolicy["autoPaySpy"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(30L, room.settings.accessPolicy["maxTicketRate"]?.jsonPrimitive?.long)
            assertEquals(20L, room.settings.accessPolicy["maxGroupRate"]?.jsonPrimitive?.long)
            assertEquals(HttpStatusCode.BadRequest, client.get("/add?name=bad&platform=paidroute&maxTicketRate=-1") { auth() }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v2/add?name=bad&platform=paidroute&maxGroupRate=abc") { auth() }.status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/add?name=bad&platform=paidroute&autoPayGroup=yes") { auth() }.status)

            assertEquals(HttpStatusCode.OK, client.get("/filter?id=${room.id}&kind=autogroup&v=false") { auth() }.status)
            assertEquals(false, runtime.requests.request<List<Room>>(github.rikacelery.v3.events.GetRooms).first().settings.accessPolicy["autoPayGroup"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/filter?id=${room.id}&kind=group&v=true") { auth() }.status)
            val afterGroup = runtime.requests.request<List<Room>>(github.rikacelery.v3.events.GetRooms).first()
            assertEquals(false, afterGroup.settings.accessPolicy["autoPayGroup"]?.jsonPrimitive?.booleanOrNull, "kind=group must not rewrite autoPayGroup")
            assertEquals(true, afterGroup.settings.accessPolicy["recordGroup"]?.jsonPrimitive?.booleanOrNull)

            assertEquals(HttpStatusCode.OK, client.get("/ratecap?id=${room.id}&kind=ticket&v=15") { auth() }.status)
            assertEquals(15L, runtime.requests.request<List<Room>>(github.rikacelery.v3.events.GetRooms).first().settings.accessPolicy["maxTicketRate"]?.jsonPrimitive?.long)
            assertEquals(HttpStatusCode.OK, client.get("/api/v2/ratecap?id=${room.id}&kind=group&v=0") { auth() }.status)
            assertEquals(0L, runtime.requests.request<List<Room>>(github.rikacelery.v3.events.GetRooms).first().settings.accessPolicy["maxGroupRate"]?.jsonPrimitive?.long)
            for (bad in listOf("v=-1", "v=abc", "v=1.5", "kind=private&v=2", "kind=ticket")) {
                val query = if (bad.startsWith("kind=")) bad else "kind=ticket&$bad"
                assertEquals(HttpStatusCode.BadRequest, client.get("/ratecap?id=${room.id}&$query") { auth() }.status, bad)
                assertEquals(HttpStatusCode.BadRequest, client.get("/api/v2/ratecap?id=${room.id}&$query") { auth() }.status, bad)
            }
        } finally {
            runtime.stop(); scope.cancel()
        }
    }
}
