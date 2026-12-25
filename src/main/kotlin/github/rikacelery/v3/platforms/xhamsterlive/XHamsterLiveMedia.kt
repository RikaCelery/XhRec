package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HostFailover
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.buildUrl
import io.ktor.http.encodedPath
import io.ktor.http.takeFrom
import kotlinx.coroutines.CancellationException

object XHamsterLivePositioning : Positioning {
    override fun compare(a: MediaPosition, b: MediaPosition): PositionOrder {
        if (a.timeline != b.timeline) return PositionOrder.INCOMPARABLE
        val left = a.value.toLongOrNull() ?: return PositionOrder.INCOMPARABLE
        val right = b.value.toLongOrNull() ?: return PositionOrder.INCOMPARABLE
        return when {
            left < right -> PositionOrder.BEFORE
            left == right -> PositionOrder.EQUAL
            else -> PositionOrder.AFTER
        }
    }

    override fun align(previous: MediaPosition, next: MediaWindow): Alignment {
        val prevId = previous.value.toLongOrNull() ?: return Alignment.Unknown
        val successor = next.units.firstOrNull { unit ->
            val pos = unit.position ?: return@firstOrNull false
            if (pos.timeline != previous.timeline) return@firstOrNull false
            val id = pos.value.toLongOrNull() ?: return@firstOrNull false
            id > prevId
        } ?: return Alignment.Unknown
        val nextId = successor.position!!.value.toLong()
        return if (nextId == prevId + 1L) Alignment.Successor(successor.position)
        else Alignment.Gap("skipped ${nextId - prevId - 1L} segments")
    }
}

class XHamsterLiveSegmentedDriver(
    private val variantUrl: String,
    hlsHosts: List<String>,
    private val decryptKey: String,
    private val timeline: TimelineKey,
    initialWindow: MediaWindow? = null,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val clientKey: String = "xhlive_${timeline.episode.channel.nativeId}",
    private val stablePositions: Boolean = true
) : SegmentedDriver {
    private val playlistKey = "${clientKey}_m3u8"
    private val segmentKey = "${clientKey}_seg"
    private val playlistClient by lazy { httpClientProvider.proxied(playlistKey, expectSuccess = false) }
    private val segmentClient by lazy { httpClientProvider.proxied(segmentKey, expectSuccess = false) }
    private val candidates: List<String> = buildList {
        runCatching { Url(variantUrl).host }.getOrNull()?.takeIf(String::isNotBlank)?.let(::add)
        addAll(hlsHosts)
    }.distinct()
    private val failover = HostFailover(candidates)
    private var prefetched: MediaWindow? = initialWindow

    override val positioning: Positioning? = if (stablePositions) XHamsterLivePositioning else null

    override suspend fun readWindow(after: MediaPosition?): MediaWindow {
        prefetched?.let {
            prefetched = null
            return it
        }
        val (url, text) = fetchPlaylistText()
        val parsed = XHamsterLiveM3u8.parseMedia(text, decryptKey, url)
        return toMediaWindow(parsed, timeline, stablePositions)
    }

    override suspend fun fetch(resource: ResourceRef): ByteArray {
        val response = try {
            segmentClient.get(resource.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw DriverError.Temporary("segment fetch failed: ${e.javaClass.simpleName}")
        }
        return when (val status = response.status.value) {
            in 200..299 -> response.body<ByteArray>()
            401, 403 -> throw DriverError.Expired("segment HTTP $status")
            404, 410 -> throw DriverError.PermanentUnit("segment HTTP $status")
            else -> throw DriverError.Temporary("segment HTTP $status")
        }
    }

    private suspend fun fetchPlaylistText(): Pair<String, String> {
        var lastError: DriverError? = null
        var saw404 = false
        val tried = HashSet<String>()
        repeat(failover.hosts.size.coerceAtLeast(1)) {
            val host = failover.currentHost() ?: throw DriverError.Temporary("no HLS host configured")
            if (!tried.add(host)) return@repeat
            val url = replaceHost(variantUrl, host)
            val response = try {
                playlistClient.get(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failover.markFailure(host)
                lastError = DriverError.Temporary("playlist fetch failed: ${e.javaClass.simpleName}")
                return@repeat
            }
            when (val status = response.status.value) {
                in 200..299 -> {
                    failover.markSuccess(host)
                    return url to response.bodyAsText()
                }
                401, 403 -> throw DriverError.Expired("playlist HTTP $status")
                404 -> {
                    saw404 = true
                    failover.markFailure(host)
                    lastError = DriverError.Expired("playlist HTTP 404")
                }
                else -> {
                    failover.markFailure(host)
                    lastError = DriverError.Temporary("playlist HTTP $status")
                }
            }
        }
        throw if (saw404 && lastError is DriverError.Expired) lastError
        else lastError ?: DriverError.Temporary("playlist unavailable")
    }

    override suspend fun close() {
        httpClientProvider.evict(playlistKey)
        httpClientProvider.evict(segmentKey)
    }

    companion object {
        internal fun toMediaWindow(
            parsed: ParsedMediaPlaylist,
            timeline: TimelineKey,
            stablePositions: Boolean
        ): MediaWindow {
            val initRef = parsed.initUrl?.let(::ResourceRef)
            val units = parsed.segments.map { seg ->
                val pos = if (stablePositions && seg.id != null) MediaPosition(timeline, seg.id.toString()) else null
                val stableId = seg.id?.toString() ?: seg.url.substringAfterLast("/").substringBefore("?")
                MediaUnit(
                    resource = ResourceRef(seg.url),
                    position = pos,
                    stableId = stableId,
                    initialization = initRef
                )
            }
            return MediaWindow(units, ended = parsed.ended)
        }

        private fun replaceHost(url: String, host: String): String =
            URLBuilder(url).apply { this.host = host }.buildString()
    }
}

class XHamsterLiveMediaSourceResolver(
    private val config: XHamsterLiveConfig,
    private val tokenLookup: (GrantRef?) -> String?,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val masterUrlBuilder: (String, String, String?) -> List<String> = { modelId, pkey, token ->
        defaultMasterUrls(config.hosts, modelId, pkey, token)
    }
) : MediaSourceResolver {
    override suspend fun resolve(request: SourceRequest): SourceResult {
        val modelId = request.channel.nativeId
        val token = tokenLookup(request.grant)
        val masterClient = httpClientProvider.proxied("xhlive_master_$modelId", expectSuccess = false)
        val masterUrls = masterUrlBuilder(modelId, config.streamAuthKey, token)

        var master: MasterPlaylist? = null
        var lastReason = "master playlist unavailable"
        for (url in masterUrls) {
            try {
                val response = masterClient.get(url)
                val status = response.status.value
                if (status in 200..299) {
                    master = XHamsterLiveM3u8.parseMaster(response.bodyAsText())
                    break
                }
                lastReason = "master playlist HTTP $status"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastReason = "master playlist error: ${e.javaClass.simpleName}"
            }
        }
        val parsedMaster = master ?: return SourceResult.Unavailable(lastReason)

        val matchedEntry = parsedMaster.pschKeys.firstNotNullOfOrNull { raw ->
            val keyName = raw.substringAfter(":")
            config.decryptKeys[keyName]?.let { keyName to it }
        } ?: config.decryptKeys[config.streamAuthKey]?.let { config.streamAuthKey to it }
            ?: return SourceResult.Unavailable("no matching decrypt key")

        val (keyName, decryptKey) = matchedEntry
        val variant = XHamsterLiveM3u8.selectVariant(parsedMaster, request.quality)
            ?: return SourceResult.Unavailable("no playable variant")
        val variantUrl = buildUrl {
            takeFrom(variant.url)
            parameters["psch"] = "v2"
            parameters["pkey"] = keyName
            token?.takeIf(String::isNotBlank)?.let { parameters["aclAuth"] = it }
        }.toString()

        val episode = request.observation?.episode
            ?: EpisodeKey(request.channel, request.grant?.episode?.occurrence ?: "live")
        val timeline = TimelineKey(episode, "${variant.name}:$keyName")

        val probeClient = httpClientProvider.proxied("xhlive_m3u8_$modelId", expectSuccess = false)
        val initialParsed = try {
            val res = probeClient.get(variantUrl)
            if (res.status.value !in 200..299) {
                return SourceResult.Unavailable("playlist probe HTTP ${res.status.value}")
            }
            XHamsterLiveM3u8.parseMedia(res.bodyAsText(), decryptKey, variantUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SourceResult.Unavailable("playlist probe failed: ${e.javaClass.simpleName}")
        }

        val stablePositions = initialParsed.segments.isNotEmpty() && initialParsed.segments.all { it.id != null }
        val initialWindow = XHamsterLiveSegmentedDriver.toMediaWindow(initialParsed, timeline, stablePositions)
        val driver = XHamsterLiveSegmentedDriver(
            variantUrl = variantUrl,
            hlsHosts = config.hosts.hlsHosts,
            decryptKey = decryptKey,
            timeline = timeline,
            initialWindow = initialWindow,
            httpClientProvider = httpClientProvider,
            clientKey = "xhlive_$modelId",
            stablePositions = stablePositions
        )
        return SourceResult.Available(
            MediaSource(
                resource = ResourceRef(variantUrl),
                driver = driver,
                capabilities = SourceCapabilities(
                    completeUnits = true,
                    stablePositions = stablePositions,
                    independentlyDecodable = true
                ),
                timeline = timeline,
                extension = "mp4"
            )
        )
    }

    companion object {
        fun defaultMasterUrls(
            hosts: XHamsterLiveHosts,
            modelId: String,
            pkey: String,
            token: String?
        ): List<String> = (listOf(hosts.hlsMasterHost) + hosts.hlsHosts).distinct().map { host ->
            buildUrl {
                protocol = URLProtocol.HTTPS
                this.host = host
                encodedPath = "/hls/$modelId/master/${modelId}_auto.m3u8"
                parameters["psch"] = "v2"
                parameters["pkey"] = pkey
                token?.takeIf(String::isNotBlank)?.let { parameters["aclAuth"] = it }
            }.toString()
        }
    }
}
