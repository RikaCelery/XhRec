package github.rikacelery.v3.utils

import ch.qos.logback.classic.Logger
import ch.qos.logback.core.read.ListAppender
import github.rikacelery.v3.core.EventBus
import github.rikacelery.v3.core.RequestBus
import github.rikacelery.v3.core.RequestTimeoutException
import github.rikacelery.v3.events.AddRoom
import github.rikacelery.v3.platform.PlatformId
import github.rikacelery.v3.postprocessors.ProcessorCtx
import github.rikacelery.v3.postprocessors.ShellProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoggingContractTest {
    @TempDir
    lateinit var dir: File

    private inline fun <T> capture(loggerName: String, block: (ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>) -> T): T {
        val logger = LoggerFactory.getLogger(loggerName) as Logger
        val previous = logger.level
        val app = ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().also { it.start() }
        logger.addAppender(app)
        try {
            return block(app)
        } finally {
            logger.detachAppender(app)
            app.stop()
            logger.level = previous
        }
    }

    @Test
    fun `state tracker emits first transition once, suppresses identical tuple and demotes retry cycles`() {
        val tracker = StateChangeTracker()
        val tupleA = "Armed->Preparing|reason=-|accessKind=public|episode=e1|quality=720p|armed=true"
        val transitionA = "Armed->Preparing|reason=-|accessKind=public|episode=e1"
        assertIs<LogChange.First>(tracker.next("scheduler:1", tupleA, transitionA))
        assertEquals(LogChange.None, tracker.next("scheduler:1", tupleA, transitionA))
        assertEquals(LogChange.None, tracker.next("scheduler:1", tupleA, transitionA))

        val tupleB = "Preparing->Armed|reason=payment_wait|accessKind=public|episode=e1|quality=720p|armed=true"
        assertIs<LogChange.First>(tracker.next("scheduler:1", tupleB, "Preparing->Armed|reason=payment_wait"))
        // A retry flap returns to an already-seen transition: only DEBUG-worthy Repeat is returned.
        val repeat = assertIs<LogChange.Repeat>(tracker.next("scheduler:1", tupleA, transitionA))
        assertEquals(2, repeat.count)
        assertEquals(LogChange.None, tracker.next("scheduler:1", tupleA, transitionA))

        // accessKind/episode changes produce a different tuple even with the same scheduler state.
        val tupleChanged = "Recording->Recording|reason=-|accessKind=public->private|episode=e1->e2"
        assertIs<LogChange.First>(tracker.next("scheduler:1", tupleChanged, tupleChanged))
        // entity cleanup prevents stale dedup when a room is removed and re-added.
        tracker.clear("scheduler:1")
        assertIs<LogChange.First>(tracker.next("scheduler:1", tupleA, transitionA))
    }

    @Test
    fun `mask on redacts credentials and mask off returns the original message text`() {
        val raw = "Authorization: Bearer SECRET_AUTH Cookie: sid=SECRET_COOKIE " +
            "aclAuth=SECRET_ACL pkey=SECRET_PKEY modelToken=SECRET_MODEL csrfToken=SECRET_CSRF " +
            "csrfTimestamp=SECRET_TS token=SECRET_TOKEN " +
            "https://cdn.example/hls/1001/master.m3u8?token=SECRET_QUERY&signature=SECRET_SIG&expires=SECRET_EXP"
        val secrets = listOf("SECRET_AUTH", "SECRET_COOKIE", "SECRET_ACL", "SECRET_PKEY", "SECRET_MODEL", "SECRET_CSRF", "SECRET_TS", "SECRET_TOKEN", "SECRET_QUERY", "SECRET_SIG", "SECRET_EXP")
        val previous = SensitiveStringRegistry.enabled
        try {
            SensitiveStringRegistry.enabled = true
            val masked = MaskingMessageConverter.mask(raw)
            for (secret in secrets) assertFalse(masked.contains(secret), "production mask leaked $secret: $masked")
            // Strict helper used by throwable/wire also follows the toggle, but is equally safe ON.
            val strict = MaskingMessageConverter.maskForSensitiveOutput(raw)
            for (secret in secrets) assertFalse(strict.contains(secret), "strict mask leaked $secret: $strict")

            SensitiveStringRegistry.enabled = false
            assertEquals(raw, MaskingMessageConverter.mask(raw), "mask off must return the original message untouched")
            assertEquals(raw, MaskingMessageConverter.maskForSensitiveOutput(raw), "wire/throwable helper must follow mask off")
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `safe reason drops raw URLs and credential-bearing messages`() {
        val reason = LogSafe.reason("fetch failed for https://cdn.example/private?token=SECRET_URL&signature=SECRET_SIG with Cookie: sid=SECRET_COOKIE token=SECRET_INLINE")
        assertFalse(reason.contains("SECRET_URL"))
        assertFalse(reason.contains("SECRET_SIG"))
        assertFalse(reason.contains("SECRET_COOKIE"))
        assertFalse(reason.contains("SECRET_INLINE"))
        assertFalse(reason.contains("https://"))
        assertTrue(reason.contains("<url>") || reason.contains("fetch failed"))
        assertEquals("IllegalStateException", LogSafe.errorClass(IllegalStateException("token=SECRET")))
        assertEquals("cdn.example", LogSafe.host("https://cdn.example/path?token=SECRET"))
        assertNull(LogSafe.host("not a url"))
    }

    @Test
    fun `safe reason redacts quoted JSON tokens and hyphenated auth headers`() {
        val raw = """failed {"token":"SECRET_JSON1","csrfToken":"SECRET_JSON2","modelToken":"SECRET_JSON3",""" +
            """"Authorization":"Bearer SECRET_JSON_AUTH","X-Amz-Credential":"SECRET_JSON_AWS"} """ +
            "X-Api-Key: SECRET_XAPI X-CSRF-Token=SECRET_XCSRF nextField=KEEP_REASON"
        val previous = SensitiveStringRegistry.enabled
        try {
            SensitiveStringRegistry.enabled = true
            val reason = LogSafe.reason(raw)
            for (secret in listOf("SECRET_JSON1", "SECRET_JSON2", "SECRET_JSON3", "SECRET_JSON_AUTH", "SECRET_JSON_AWS", "SECRET_XAPI", "SECRET_XCSRF")) {
                assertFalse(reason.contains(secret), "safe reason leaked $secret: $reason")
            }
            assertTrue(reason.contains("nextField=KEEP_REASON"), "the following field must survive: $reason")
        } finally {
            SensitiveStringRegistry.enabled = previous
        }
    }

    @Test
    fun `runtime root level filters debug and info while error-level logs remain controlled`() {
        val logger = LoggerFactory.getLogger("LoggingContractTest.Levels") as Logger
        val app = ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().also { it.start() }
        logger.addAppender(app)
        val previous = LogLevels.current()
        try {
            assertEquals("WARN", LogLevels.apply(" warn "))
            logger.info("HIDDEN_INFO")
            logger.debug("HIDDEN_DEBUG")
            logger.warn("VISIBLE_WARN")
            assertTrue(app.list.any { it.formattedMessage == "VISIBLE_WARN" })
            assertFalse(app.list.any { it.formattedMessage in setOf("HIDDEN_INFO", "HIDDEN_DEBUG") })

            assertEquals("DEBUG", LogLevels.apply("debug"))
            logger.debug("VISIBLE_DEBUG")
            assertTrue(app.list.any { it.formattedMessage == "VISIBLE_DEBUG" })
            val beforeInvalid = LogLevels.current()
            assertNull(LogLevels.apply("NOT_A_LEVEL"))
            assertEquals(beforeInvalid, LogLevels.current())
        } finally {
            LogLevels.apply(previous ?: LogLevels.DEFAULT)
            logger.detachAppender(app)
            app.stop()
        }
    }

    @Test
    fun `request timeout warning never includes raw command payload`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bus = EventBus()
        val requestBus = RequestBus(bus, scope, defaultTimeoutMs = 20)
        try {
            val cmd = AddRoom(PlatformId("SECRET_PLATFORM"), "SECRET_CHANNEL", armed = true)
            val events = ArrayList<String>()
            capture("v3.RequestBus") { app ->
                val failure = assertFailsWith<RequestTimeoutException> { requestBus.request<Any>(cmd, timeoutMs = 20) }
                assertFalse(failure.message.orEmpty().contains("SECRET_CHANNEL"))
                app.list.forEach { events += it.formattedMessage }
            }
            assertTrue(events.any { it.contains("cmdType=AddRoom") && it.contains("timeoutMs=20") }, "missing safe timeout summary: $events")
            assertFalse(events.any { it.contains("SECRET_CHANNEL") || it.contains("SECRET_PLATFORM") }, "raw command leaked: $events")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `shell processor never logs substituted command or stdout stderr secrets`() = runBlocking {
        val input = File(dir, "input.mp4").apply { writeText("media") }
        val processor = ShellProcessor(
            listOf("/bin/sh", "-c", "printf 'SECRET_STDOUT\\n'; printf 'SECRET_STDERR\\n' >&2; exit 0"),
            datePattern = "yyyy-MM-dd", noreturn = true
        )
        val ctx = ProcessorCtx(roomId = 7, roomName = "room", startTime = 0, endTime = 1, durationMs = 1, quality = "720p")
        val previous = LogLevels.current()
        try {
            LogLevels.apply("TRACE")
            val events = capture("github.rikacelery.v3.postprocessors.ShellProcessor") { app ->
                assertEquals(listOf(input), processor.process(input, ctx))
                app.list.map { it.formattedMessage }
            }
            assertTrue(events.any { it.contains("event=start") && it.contains("program=sh") }, "missing safe shell start: $events")
            assertFalse(events.any { it.contains("SECRET_STDOUT") || it.contains("SECRET_STDERR") || it.contains("-c") }, "command/output secret leaked: $events")
        } finally {
            LogLevels.apply(previous ?: "INFO")
        }
    }
}
