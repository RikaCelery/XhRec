package github.rikacelery.v3.components

import github.rikacelery.v3.RecorderRuntime
import github.rikacelery.v3.core.RequestErrorException
import github.rikacelery.v3.events.OkResponse
import github.rikacelery.v3.events.SetRoomRateCap
import github.rikacelery.v3.payments.PaymentAdminException
import github.rikacelery.v3.payments.PaymentLedger
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*

internal fun spendJson(runtime: RecorderRuntime): JsonObject {
    val spent = runtime.payments.spentSnapshot()
    val data = runtime.payments.snapshot()
    return buildJsonObject {
        put("spent24h", spent.spent24h)
        put("cap", spent.cap)
        put("kinds", buildJsonObject { for ((k, v) in spent.kinds) put(k, v) })
        put("reserved", data.operations.sumOf { it.claimAmount })
        put("unsettled", data.operations.sumOf { it.unsettledAmount })
    }
}

private suspend fun ApplicationCall.formParams(): Parameters {
    val form = try { receiveParameters() } catch (_: Exception) { Parameters.build { } }
    val merged = ParametersBuilder()
    for ((k, values) in form.entries()) for (v in values) merged.append(k, v)
    for ((k, values) in request.queryParameters.entries()) for (v in values) merged.append(k, v)
    return merged.build()
}

private suspend fun ApplicationCall.paymentAction(block: suspend (Parameters) -> JsonObject) {
    try {
        val params = formParams()
        val body = block(params)
        respond(body)
    } catch (e: PaymentAdminException) {
        respond(HttpStatusCode.fromValue(e.status), buildJsonObject { put("error", e.message.orEmpty()) })
    } catch (e: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message.orEmpty()) })
    } catch (e: RequestErrorException) {
        respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message.orEmpty()) })
    }
}

fun Route.paymentRoutes(runtime: RecorderRuntime) {
    val payments = runtime.payments
    get("/ratecap") {
        try {
            val id = requireNotNull(call.request.queryParameters["id"]?.toLongOrNull()) { "Missing or invalid id" }
            val kind = requireNotNull(call.request.queryParameters["kind"]?.takeIf { it == "ticket" || it == "group" }) {
                "kind must be ticket or group"
            }
            val raw = requireNotNull(call.request.queryParameters["v"]) { "Missing v" }
            val value = PaymentLedger.parseNonNegativeLong(raw.trim())
            runtime.requests.request<OkResponse>(SetRoomRateCap(id, kind, value))
            call.respondText("OK")
        } catch (e: RequestErrorException) {
            call.respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
        } catch (e: IllegalArgumentException) {
            call.respondText(e.message.orEmpty(), status = HttpStatusCode.BadRequest)
        }
    }
    get("/spend") { call.respond(spendJson(runtime)) }
    post("/spend/cap") {
        call.paymentAction { params ->
            val raw = requireNotNull(params["cap"]?.takeIf(String::isNotBlank)) { "Missing cap" }
            payments.setDailyCap(PaymentLedger.parseNonNegativeLong(raw.trim()))
            spendJson(runtime)
        }
    }
    post("/payments/clear") {
        call.paymentAction { params ->
            payments.clear(
                requireNotNull(params["operationId"]) { "Missing operationId" },
                requireNotNull(params["reason"]) { "Missing reason" },
                params["operator"] ?: "api"
            )
        }
    }
    post("/payments/write-off") {
        call.paymentAction { params ->
            payments.writeOff(
                requireNotNull(params["operationId"]) { "Missing operationId" },
                requireNotNull(params["reason"]) { "Missing reason" },
                params["operator"] ?: "api"
            )
        }
    }
    post("/payments/reconcile") {
        call.paymentAction { params ->
            val remaining = params["remainingUnsettled"]?.takeIf(String::isNotBlank)?.let {
                PaymentLedger.parseNonNegativeLong(it.trim())
            }
            payments.reconcile(
                requireNotNull(params["operationId"]) { "Missing operationId" },
                requireNotNull(params["reason"]) { "Missing reason" },
                params["operator"] ?: "api",
                remaining
            )
        }
    }
}
