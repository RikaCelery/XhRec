package github.rikacelery.v3.utils

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The masking that matters is the one the *production* configuration applies, not the converter on
 * its own: the pattern decides whether an exception's stack trace is printed, and logback appends a
 * throwable converter of its own when the pattern names none — a converter the message masking never
 * reaches, which is how a signed url, the room id inside its path and a `Cookie:` header used to
 * reach the log through a Ktor failure. So this renders events through the real patterns of the
 * configuration the jar carries and checks that nothing sensitive survives.
 */
class MaskingProductionPatternTest {

    private val roomId = 7654321L
    private val roomName = "masking-pattern-model"
    private val cookie = "PHPSESSID=deadbeefdeadbeefdeadbeef"
    private val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiItMTA4MSJ9.IXF36-UfCEmOPGvhl2a19rgLsh2rDCdXNJ3su9LkA9Y"
    private val streamKey = "pkey-secret-value"
    private val streamToken = "aclAuth-secret-value"
    private val proxy = "http://proxy-user:proxy-pass@proxy.internal:8080"

    private val playlistUrl =
        "https://cdn.test/hls/$roomId/media/${roomId}_720p.m3u8?psch=v2&pkey=$streamKey&aclAuth=$streamToken"

    /** Every literal that must not survive a trip through the log pipeline. */
    private fun secrets(): Map<String, String> = linkedMapOf(
        "room id" to roomId.toString(),
        "model name" to roomName,
        "cookie value" to cookie,
        "jwt" to jwt,
        "pkey value" to streamKey,
        "aclAuth value" to streamToken,
        "proxy credentials" to "proxy-user:proxy-pass"
    )

    /**
     * The layouts of one configuration, loaded as a context of its own (the running test loggers stay
     * untouched) with its file appender pointed at a temporary directory: a test must not open the
     * real `logs/xhrec.log`.
     */
    private fun layoutsOf(rawConfig: String): List<PatternLayout> {
        val tempDir = java.nio.file.Files.createTempDirectory("xhrec-masking")
        val config = rawConfig
            .replace("scan=\"true\"", "scan=\"false\"")
            .replace("logs/xhrec", tempDir.resolve("xhrec").toString())
        val context = LoggerContext()
        JoranConfigurator().apply { this.context = context }.doConfigure(config.byteInputStream())
        val layouts = context.getLogger(Logger.ROOT_LOGGER_NAME).iteratorForAppenders().asSequence()
            .filterIsInstance<OutputStreamAppender<ILoggingEvent>>()
            .mapNotNull { it.encoder as? PatternLayoutEncoder }
            .map { it.layout as PatternLayout }
            .toList()
        assertTrue(layouts.size >= 2, "a configuration must define the console and file patterns")
        return layouts
    }

    /**
     * The configuration the jar itself carries — the one every deployment starts from, and the only
     * one under version control. A container may mount a config of its own; that file is not part of
     * the repository, so it is not part of this check.
     */
    private fun deploymentLayouts(): List<PatternLayout> {
        val packaged = javaClass.getResourceAsStream("/logback.xml")?.readBytes()?.decodeToString()
            ?: error("the packaged logback.xml is not on the test classpath")
        return layoutsOf(packaged)
    }

    private fun render(message: String, throwable: Throwable? = null): String {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        return deploymentLayouts().joinToString("\n") { layout ->
            layout.doLayout(
                LoggingEvent("fqcn", context.getLogger("masking-pattern-test"), Level.WARN, message, throwable, null)
            )
        }
    }

    private fun assertMasked(rendered: String, what: String) {
        secrets().forEach { (label, value) ->
            assertFalse(rendered.contains(value), "$label ($what) leaked into the log line: $rendered")
        }
    }

    @Test
    fun `a recorded room, its url and its credentials are masked`() {
        val previous = SensitiveStringRegistry.enabled
        SensitiveStringRegistry.enabled = true
        try {
            val mask = SensitiveStringRegistry.maskRoom(roomId, roomName)
            val rendered = render("roomId=$roomId status public -> private, fetching $playlistUrl")
            assertMasked(rendered, "message")
            // the room id and its name share one mask, so a line that mentions both stays correlatable
            assertTrue(rendered.contains(mask), "the mask must be what is left: $rendered")
            assertFalse(rendered.contains("/hls/$roomId/"), "the id inside the url path must be masked too: $rendered")
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `cookies, tokens and proxy credentials are masked`() {
        val previous = SensitiveStringRegistry.enabled
        SensitiveStringRegistry.enabled = true
        try {
            val rendered = render("Cookie: $cookie auth=$jwt proxy=$proxy")
            assertMasked(rendered, "message")
            assertTrue(rendered.contains("Cookie: ***"), rendered)
            assertTrue(rendered.contains("***jwt***"), rendered)
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    /**
     * The case the message converter cannot reach on its own: an exception whose text carries the
     * signed url — Ktor builds exactly that for a failed request — printed as the stack trace the
     * pattern appends.
     */
    @Test
    fun `an exception that carries a signed url is masked in the stack trace`() {
        val previous = SensitiveStringRegistry.enabled
        SensitiveStringRegistry.enabled = true
        try {
            SensitiveStringRegistry.maskRoom(roomId, roomName)
            val failure = IllegalStateException(
                "Client request(GET $playlistUrl) invalid: 403 Forbidden, Cookie: $cookie"
            )
            val rendered = render("preconfig failed roomId=$roomId", failure)
            assertMasked(rendered, "throwable")
            // masked, not dropped: an operator still needs to know what failed and where
            assertTrue(rendered.contains("java.lang.IllegalStateException"), "the trace must survive: $rendered")
            assertTrue(
                rendered.contains("MaskingProductionPatternTest"),
                "the trace must still name the frame it came from: $rendered"
            )
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `masking off leaves the line as written`() {
        val previous = SensitiveStringRegistry.enabled
        SensitiveStringRegistry.enabled = false
        try {
            val rendered = render("roomId=$roomId fetching $playlistUrl")
            assertTrue(rendered.contains("roomId=$roomId"), "mask off must keep room identifiers raw: $rendered")
            assertTrue(rendered.contains(streamToken), "mask off must keep aclAuth raw: $rendered")
            assertTrue(rendered.contains(streamKey), "mask off must keep pkey raw: $rendered")
            assertTrue(rendered.contains(playlistUrl), "mask off must keep the original URL intact: $rendered")
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `production pattern masks every cookie pair with mask on and preserves the raw header with mask off`() {
        val previous = SensitiveStringRegistry.enabled
        val message = "request failed Cookie: sid=SECRET_C1; other=SECRET_C2; csrftoken=SECRET_CSRF " +
            "nextField=KEEP_ME cookie=\"sid=SECRET_C3; other=SECRET_C4\"; tail=KEEP_TAIL"
        val secrets = listOf("SECRET_C1", "SECRET_C2", "SECRET_CSRF", "SECRET_C3", "SECRET_C4")
        try {
            SensitiveStringRegistry.enabled = true
            val masked = render(message)
            for (secret in secrets) assertFalse(masked.contains(secret), "cookie value leaked with mask=true: $masked")
            assertTrue(masked.contains("Cookie: ***"), masked)
            assertTrue(masked.contains("nextField=KEEP_ME"), "the field after the Cookie header must survive: $masked")
            assertTrue(masked.contains("tail=KEEP_TAIL"), "the field after the quoted cookie must survive: $masked")

            SensitiveStringRegistry.enabled = false
            val raw = render(message)
            for (secret in secrets) assertTrue(raw.contains(secret), "mask off must preserve raw cookie value $secret: $raw")
            assertTrue(raw.contains("Cookie: sid=SECRET_C1; other=SECRET_C2; csrftoken=SECRET_CSRF"), raw)
            assertTrue(raw.contains("nextField=KEEP_ME"), raw)
            assertFalse(raw.contains("Cookie: ***"), raw)
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `production pattern masks AWS Google and CDN signed URLs with mask on and preserves raw with mask off`() {
        val previous = SensitiveStringRegistry.enabled
        val aws = "https://bucket.s3.amazonaws.com/key?X-Amz-Algorithm=AWS4-HMAC-SHA256&" +
            "X-Amz-Credential=SECRET_AMZ_CRED&X-Amz-Security-Token=SECRET_AMZ_SESSION&X-Amz-Signature=SECRET_AMZ_SIG"
        val google = "https://storage.googleapis.com/obj?X-Goog-Credential=SECRET_GOOG_CRED&" +
            "X-Goog-Signature=SECRET_GOOG_SIG&X-Goog-Security-Token=SECRET_GOOG_SESSION&GoogleAccessId=SECRET_GACCESS"
        val cdn = "https://cdn.example/path?Key-Pair-Id=SECRET_KPI&Policy=SECRET_POLICY&Signature=SECRET_SIG&Credential=SECRET_CRED"
        val message = "fetch $aws $google $cdn Authorization: Bearer SECRET_AUTH Set-Cookie: sid=SECRET_SET " +
            "csrfToken=SECRET_CSRF csrfTimestamp=SECRET_TS modelToken=SECRET_MODEL"
        val secrets = listOf(
            "SECRET_AMZ_CRED", "SECRET_AMZ_SESSION", "SECRET_AMZ_SIG",
            "SECRET_GOOG_CRED", "SECRET_GOOG_SIG", "SECRET_GOOG_SESSION", "SECRET_GACCESS",
            "SECRET_KPI", "SECRET_POLICY", "SECRET_SIG", "SECRET_CRED",
            "SECRET_AUTH", "SECRET_SET", "SECRET_CSRF", "SECRET_TS", "SECRET_MODEL"
        )
        try {
            SensitiveStringRegistry.enabled = true
            val masked = render(message)
            for (secret in secrets) assertFalse(masked.contains(secret), "credential $secret leaked with mask=true: $masked")
            assertTrue(masked.contains("Authorization: ***"), masked)
            assertTrue(masked.contains("Set-Cookie: ***"), masked)

            SensitiveStringRegistry.enabled = false
            val raw = render(message)
            for (secret in secrets) assertTrue(raw.contains(secret), "mask off must preserve raw credential $secret: $raw")
            assertTrue(raw.contains(aws) && raw.contains(google) && raw.contains(cdn), "mask off must preserve complete raw URLs: $raw")
            assertTrue(raw.contains("Authorization: Bearer SECRET_AUTH"), raw)
            assertFalse(raw.contains("Authorization: ***"), raw)
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `mask on redacts Actor and Writer throwable stacks while mask off preserves raw exception text and frames`() {
        val previous = SensitiveStringRegistry.enabled
        val account = "SECRET_REGISTERED_ACCOUNT_${System.nanoTime()}"
        SensitiveStringRegistry.mask(account)
        val aws = "https://bucket.s3.amazonaws.com/key?X-Amz-Credential=SECRET_AMZ_CRED&X-Amz-Signature=SECRET_AMZ_SIG"
        val failure = IllegalStateException(
            "GET $aws account=$account roomId=$roomId token=SECRET_TOKEN modelToken=SECRET_MODEL " +
                "csrfToken=SECRET_CSRF2 csrfTimestamp=SECRET_TS Authorization: Bearer SECRET_AUTH " +
                "Cookie: sid=SECRET_C1; other=SECRET_C2; csrftoken=SECRET_CSRF Set-Cookie: sid=SECRET_SET"
        )
        val secrets = listOf(
            "SECRET_AMZ_CRED", "SECRET_AMZ_SIG", "SECRET_AUTH", "SECRET_SET",
            "SECRET_C1", "SECRET_C2", "SECRET_CSRF", "SECRET_TOKEN", "SECRET_MODEL",
            "SECRET_CSRF2", "SECRET_TS", account
        )
        try {
            SensitiveStringRegistry.enabled = true
            val maskedActor = render(
                "actor=LoggingActor scope=actor event=unhandled_error msgType=AddRoom errorClass=IllegalStateException",
                failure
            )
            val maskedWriter = render(
                "roomId=$roomId platform=- scope=writer event=file_open_failed fileKey=1/0 errorClass=IllegalStateException",
                failure
            )
            for (rendered in listOf(maskedActor, maskedWriter)) {
                for (secret in secrets + roomId.toString()) {
                    assertFalse(rendered.contains(secret), "mask=true throwable leaked $secret: $rendered")
                }
                assertTrue(rendered.contains("java.lang.IllegalStateException"), "exception class must survive mask on: $rendered")
                assertTrue(rendered.contains("MaskingProductionPatternTest"), "project stack frame must survive mask on: $rendered")
            }

            SensitiveStringRegistry.enabled = false
            val rawActor = render(
                "actor=LoggingActor scope=actor event=unhandled_error msgType=AddRoom errorClass=IllegalStateException",
                failure
            )
            val rawWriter = render(
                "roomId=$roomId platform=- scope=writer event=file_open_failed fileKey=1/0 errorClass=IllegalStateException",
                failure
            )
            for (rendered in listOf(rawActor, rawWriter)) {
                for (secret in secrets + roomId.toString()) {
                    assertTrue(rendered.contains(secret), "mask=false must preserve raw throwable value $secret: $rendered")
                }
                assertTrue(rendered.contains("GET $aws"), "mask=false must keep raw AWS URL in exception: $rendered")
                assertTrue(rendered.contains("Authorization: Bearer SECRET_AUTH"), rendered)
                assertTrue(rendered.contains("Cookie: sid=SECRET_C1; other=SECRET_C2; csrftoken=SECRET_CSRF"), rendered)
                assertTrue(rendered.contains("java.lang.IllegalStateException"), rendered)
                assertTrue(rendered.contains("MaskingProductionPatternTest"), rendered)
            }
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `mask on redacts quoted JSON keys and values while preserving following keys and plain fields`() {
        val previous = SensitiveStringRegistry.enabled
        val json = """{"token":"SECRET_JSON1","csrfToken":"SECRET_JSON2","modelToken":"SECRET_JSON3",""" +
            """"Authorization":"Bearer SECRET_JSON_AUTH","X-Amz-Credential":"SECRET_JSON_AWS","X-Goog-Signature":"SECRET_JSON_GOOG"}""" +
            " nextField=KEEP_JSON"
        val plain = "token=SECRET_PLAIN1 csrfToken=SECRET_PLAIN2 modelToken=\"SECRET_PLAIN3\" nextField=KEEP_PLAIN"
        val secrets = listOf(
            "SECRET_JSON1", "SECRET_JSON2", "SECRET_JSON3", "SECRET_JSON_AUTH", "SECRET_JSON_AWS", "SECRET_JSON_GOOG",
            "SECRET_PLAIN1", "SECRET_PLAIN2", "SECRET_PLAIN3"
        )
        try {
            SensitiveStringRegistry.enabled = true
            val maskedJson = render(json)
            for (secret in secrets.take(6)) {
                assertFalse(maskedJson.contains(secret), "quoted JSON key/value leaked $secret: $maskedJson")
            }
            assertTrue(maskedJson.contains("\"token\":***"), maskedJson)
            assertTrue(maskedJson.contains("\"nextField\":") || maskedJson.contains("nextField=KEEP_JSON"), maskedJson)
            assertTrue(maskedJson.contains("nextField=KEEP_JSON"), "field after JSON must survive: $maskedJson")

            val maskedPlain = render(plain)
            for (secret in secrets.drop(6)) {
                assertFalse(maskedPlain.contains(secret), "plain key/value leaked $secret: $maskedPlain")
            }
            assertTrue(maskedPlain.contains("nextField=KEEP_PLAIN"), maskedPlain)

            val throwable = render(
                "actor=LoggingActor scope=actor event=unhandled_error msgType=AddRoom errorClass=IllegalStateException",
                IllegalStateException(json)
            )
            for (secret in secrets.take(6)) {
                assertFalse(throwable.contains(secret), "JSON secrets leaked in throwable with mask on: $throwable")
            }
            assertTrue(throwable.contains("java.lang.IllegalStateException"), throwable)
            assertTrue(throwable.contains("MaskingProductionPatternTest"), throwable)
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `mask on redacts quoted Authorization and hyphenated auth headers while preserving next fields`() {
        val previous = SensitiveStringRegistry.enabled
        val message = "Authorization=\"Bearer SECRET_QUOTED_AUTH\" nextField=A_SAFE " +
            "Proxy-Authorization=\"Basic SECRET_PROXY_AUTH\" nextField=B_SAFE " +
            "X-Api-Key: \"SECRET_XAPI\" nextField=C_SAFE X-Auth-Token=SECRET_XAUTH nextField=D_SAFE " +
            "x-csrf-token: SECRET_XCSRF nextField=E_SAFE X-Session-Token=\"SECRET_XSESSION\" nextField=F_SAFE " +
            "X-Access-Token: SECRET_XACCESS nextField=G_SAFE " +
            "Cookie: \"sid=SECRET_QCOOKIE; other=SECRET_QCOOKIE2\" nextField=H_SAFE"
        val secrets = listOf(
            "SECRET_QUOTED_AUTH", "SECRET_PROXY_AUTH", "SECRET_XAPI", "SECRET_XAUTH",
            "SECRET_XCSRF", "SECRET_XSESSION", "SECRET_XACCESS", "SECRET_QCOOKIE", "SECRET_QCOOKIE2"
        )
        val nextFields = listOf("nextField=A_SAFE", "nextField=B_SAFE", "nextField=C_SAFE", "nextField=D_SAFE",
            "nextField=E_SAFE", "nextField=F_SAFE", "nextField=G_SAFE", "nextField=H_SAFE")
        try {
            SensitiveStringRegistry.enabled = true
            val rendered = render(message)
            for (secret in secrets) assertFalse(rendered.contains(secret), "header secret $secret leaked: $rendered")
            for (field in nextFields) assertTrue(rendered.contains(field), "next field $field was consumed: $rendered")
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `mask on fail-closed masks raw Cookie values without an equals pair while keeping nextField`() {
        val previous = SensitiveStringRegistry.enabled
        try {
            SensitiveStringRegistry.enabled = true
            val withNext = render("request failed Cookie: rawsecretvalue nextField=KEEP_RAW")
            assertFalse(withNext.contains("rawsecretvalue"), "raw cookie value leaked: $withNext")
            assertTrue(withNext.contains("Cookie: ***"), withNext)
            assertTrue(withNext.contains("nextField=KEEP_RAW"), "field after raw Cookie must survive: $withNext")

            val toEnd = render("request failed Cookie: another-raw-token-without-equals")
            assertFalse(toEnd.contains("another-raw-token-without-equals"), "raw cookie at line end leaked: $toEnd")
            assertTrue(toEnd.contains("Cookie: ***"), toEnd)

            val delimiter = render("Cookie: raw-delimited-secret | nextField=KEEP_PIPE")
            assertFalse(delimiter.contains("raw-delimited-secret"), delimiter)
            assertTrue(delimiter.contains("nextField=KEEP_PIPE"), delimiter)
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }
}
