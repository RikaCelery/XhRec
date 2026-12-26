package github.rikacelery.v3.utils

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.*

class HostFailoverTest {

    private val failover = HostFailover()

    @BeforeEach
    fun setUp() {
        failover.updateHosts(emptyList())
    }

    @Test
    fun updateHosts_sanitizes_and_dedupes() {
        failover.updateHosts(listOf(" a.com ", "a.com", "", " b.com/", "b.com"))
        assertEquals(listOf("a.com", "b.com"), failover.hosts)
    }

    @Test
    fun currentHost_returns_first_available_host() {
        failover.updateHosts(listOf("a.com", "b.com", "c.com"))
        assertEquals("a.com", failover.currentHost())
    }

    @Test
    fun markFailure_advances_to_next_available_host() {
        failover.updateHosts(listOf("a.com", "b.com", "c.com"))
        failover.markFailure("a.com", now = 0)
        assertEquals("b.com", failover.currentHost(now = 1_000))
        failover.markFailure("b.com", now = 1_000)
        assertEquals("c.com", failover.currentHost(now = 2_000))
    }

    @Test
    fun host_returns_to_rotation_after_cooldown_expires() {
        failover.updateHosts(listOf("a.com", "b.com"))
        failover.markFailure("a.com", now = 0)
        assertEquals("b.com", failover.currentHost(now = 4_000))
        assertEquals("a.com", failover.currentHost(now = 6_000))
    }

    @Test
    fun markSuccess_resets_failure_state() {
        failover.updateHosts(listOf("a.com", "b.com"))
        failover.markFailure("a.com", now = 0)
        failover.markSuccess("a.com")
        assertEquals("a.com", failover.currentHost(now = 1_000))
    }
}
