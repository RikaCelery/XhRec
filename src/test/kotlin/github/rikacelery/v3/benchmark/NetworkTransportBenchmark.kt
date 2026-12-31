package github.rikacelery.v3.benchmark

import github.rikacelery.v3.utils.ClientManager
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import com.sun.management.UnixOperatingSystemMXBean
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Local-only shared-transport benchmark for t35/t37. One fresh JVM per (mode, rooms) run.
 * Uses real ClientManager leases and driver key shapes; only loopback HTTP, no credentials.
 *
 * args: mode(direct|proxied|impersonated) rooms baseUrl [burstDelaySeconds]
 */
private fun mib(v: Long): String = String.format(Locale.ROOT, "%.2f", v / 1048576.0)

private fun rssKb(pid: Long): Long? = runCatching {
    val p = ProcessBuilder("ps", "-o", "rss=", "-p", pid.toString()).redirectErrorStream(true).start()
    val text = p.inputStream.bufferedReader().readText().trim()
    p.waitFor()
    text.toLongOrNull()
}.getOrNull()

private fun tcpFds(pid: Long): Int? = runCatching {
    val p = ProcessBuilder("lsof", "-nP", "-a", "-p", pid.toString(), "-iTCP", "-Fn").redirectErrorStream(true).start()
    val text = p.inputStream.bufferedReader().readText()
    p.waitFor()
    text.lineSequence().count { it.startsWith("f") }
}.getOrNull()

private fun openFds(): Long? = runCatching {
    (ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean)?.openFileDescriptorCount
}.getOrNull()

private fun jcmdNmt(pid: Long): List<String> = runCatching {
    val p = ProcessBuilder("jcmd", pid.toString(), "VM.native_memory", "summary", "scale=MB")
        .redirectErrorStream(true).start()
    val text = p.inputStream.bufferedReader().readText()
    p.waitFor()
    text.lineSequence().filter { it.contains("Total:") || it.contains("committed=") && (it.contains("Java Heap") || it.contains("Class") || it.contains("Thread") || it.contains("Code") || it.contains("Metaspace") || it.contains("Internal") || it.contains("Arena") || it.contains("Symbol") || it.contains("Native Memory Tracking")) }.toList()
}.getOrDefault(emptyList())

fun main(args: Array<String>) = runBlocking {
    require(args.size >= 3) { "usage: NetworkTransportBenchmarkKt mode rooms baseUrl [burstDelaySeconds]" }
    val mode = args[0]
    val rooms = args[1].toInt()
    val base = args[2].trimEnd('/')
    val delay = args.getOrNull(3)?.toDoubleOrNull() ?: 0.2
    require(mode in setOf("direct", "proxied", "impersonated"))
    require(rooms in 1..2000)

    val clients = LinkedHashMap<String, HttpClient>()
    val roomKeys = ArrayList<List<String>>(rooms)
    for (i in 0 until rooms) {
        val keys: List<String> = when (mode) {
            "direct" -> listOf("dl_t35bench_${i}_${System.nanoTime()}")
            "proxied" -> listOf("xhlive_t35bench_${i}_m3u8", "xhlive_t35bench_${i}_seg")
            else -> listOf("cb_t35bench_${i}_m3u8", "cb_t35bench_${i}_seg")
        }
        for (key in keys) {
            clients[key] = when (mode) {
                "direct" -> ClientManager.getClient(key, http1 = false, expectSuccess = false)
                "proxied" -> ClientManager.getProxiedClient(key, http1 = false, expectSuccess = false)
                else -> ClientManager.getImpersonatedClient(key, expectSuccess = false, cookieJarKey = "chaturbate:anonymous")
            }
        }
        roomKeys += keys
    }
    val logical = clients.size
    val pid = ProcessHandle.current().pid()
    val peakRss = AtomicLong(0)
    val sampling = AtomicBoolean(true)
    val sampler = thread(isDaemon = true, name = "t35-rss-sampler") {
        while (sampling.get()) {
            rssKb(pid)?.let { peakRss.accumulateAndGet(it, ::maxOf) }
            Thread.sleep(50)
        }
    }
    suspend fun fetch(client: HttpClient, path: String): Boolean {
        val data = client.get("$base$path").bodyAsChannel().toByteArray()
        return data.decodeToString().contains("\"ok\":true")
    }

    // Warm every logical lease sequentially; this creates the pooled connections (one per transport).
    var warmOk = 0
    for ((key, client) in clients) if (fetch(client, "/payload?key=$key")) warmOk++

    // Concurrent burst: all logical clients at once, each hold delayed on the loopback server.
    // Shared dispatchers bound in-flight calls; queued calls wait in OkHttp and must all succeed.
    val burstStart = System.nanoTime()
    val burst = coroutineScope {
        clients.map { (key, client) ->
            async(Dispatchers.Default) { fetch(client, "/hold?delay=$delay&key=$key") }
        }.awaitAll()
    }
    val burstMs = (System.nanoTime() - burstStart) / 1_000_000
    val burstOk = burst.count { it }

    // Release half the keys; remaining sibling leases must keep shared transports alive.
    val release = roomKeys.filterIndexed { index, _ -> index % 2 == 0 }.flatten()
    release.forEach { ClientManager.removeClient(it) }
    val remaining = clients.filterKeys { it !in release.toSet() }
    var afterEvictOk = 0
    for ((key, client) in remaining) if (fetch(client, "/payload?key=$key")) afterEvictOk++

    sampling.set(false)
    sampler.join(500)
    val rssPeak = peakRss.get()
    val runtime = Runtime.getRuntime()
    val heapBeforeGc = runtime.totalMemory() - runtime.freeMemory()
    System.gc()
    System.runFinalization()
    System.gc()
    val heapAfterGc = runtime.totalMemory() - runtime.freeMemory()
    val mem = ManagementFactory.getMemoryMXBean()
    val threads = ManagementFactory.getThreadMXBean()
    val gcTime = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime.coerceAtLeast(0) }
    val gcCount = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0) }
    val diagnostics = ClientManager.diagnostics()
    println("BENCH_BEGIN mode=$mode rooms=$rooms logicalClients=$logical warmOk=$warmOk burstOk=$burstOk/$logical afterEvictOk=$afterEvictOk/${remaining.size} burstMs=$burstMs")
    val rssNow = rssKb(pid)
    println("RSS peakKb=$rssPeak peakMiB=${String.format(Locale.ROOT, "%.2f", rssPeak / 1024.0)} currentKb=$rssNow currentMiB=${rssNow?.let { String.format(Locale.ROOT, "%.2f", it / 1024.0) }}")
    println("HEAP beforeGcMiB=${mib(heapBeforeGc)} afterGcMiB=${mib(heapAfterGc)} committedMiB=${mib(runtime.totalMemory())} maxMiB=${mib(runtime.maxMemory())}")
    println("NONHEAP usedMiB=${mib(mem.nonHeapMemoryUsage.used)} committedMiB=${mib(mem.nonHeapMemoryUsage.committed)}")
    println("THREADS total=${threads.threadCount} daemon=${threads.daemonThreadCount} peak=${threads.peakThreadCount}")
    println("FD open=${openFds()} tcp=${tcpFds(pid)}")
    println("GC count=$gcCount timeMs=$gcTime")
    println("TRANSPORTS live=${diagnostics.liveTransports} leases=${diagnostics.liveLeases}")
    diagnostics.transports.filter { it.leases > 0 }.forEach {
        println("TRANSPORT kind=${it.kind} role=${it.role} leases=${it.leases} maxRequests=${it.maxRequests} maxRequestsPerHost=${it.maxRequestsPerHost} poolIdle=${it.poolMaxIdleConnections} keepAliveSec=${it.poolKeepAliveSeconds} tls=${it.tlsProfile} cookieJar=${if (it.cookieJarKey != null) "yes" else "no"}")
    }
    jcmdNmt(pid).forEach { println("NMT $it") }
    ClientManager.close()
    println("BENCH_END mode=$mode rooms=$rooms logicalClients=$logical")
}
