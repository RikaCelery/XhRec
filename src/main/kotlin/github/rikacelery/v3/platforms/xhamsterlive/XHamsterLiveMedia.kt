package github.rikacelery.v3.platforms.xhamsterlive

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.platforms.hls.HlsEncryptionGuard
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.CdnSelector
import github.rikacelery.v3.utils.CdnSelector.Kind
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.HttpClient
import io.ktor.client.statement.bodyAsChannel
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
    private val stablePositions: Boolean = true,
    private val cdnSelector: CdnSelector = CdnSelector("xhamsterlive"),
    private val currentHosts: () -> List<String> = { hlsHosts }
) : SegmentedDriver {
    private val playlistKey = "${clientKey}_m3u8"
    private val segmentKey = "${clientKey}_seg"
    private val playlistClientDelegate = lazy { httpClientProvider.proxied(playlistKey, expectSuccess = false) }
    private val playlistClient by playlistClientDelegate
    private val segmentClientDelegate = lazy { httpClientProvider.proxied(segmentKey, expectSuccess = false) }
    private val segmentClient by segmentClientDelegate
    private val hosts get() = currentHosts()
    private var prefetched: MediaWindow? = initialWindow

    override val positioning: Positioning? = if (stablePositions) XHamsterLivePositioning else null

    override suspend fun readWindow(after: MediaPosition?): MediaWindow {
        prefetched?.let { window ->
            prefetched = null
            return window
        }
        val (url, bytes) = cdnSelector.fetchMedia(playlistClient, Kind.PLAYLIST, variantUrl, hosts)
        val parsed = XHamsterLiveM3u8.parseMedia(bytes.decodeToString(), decryptKey, url)
        val window = toMediaWindow(parsed, timeline, stablePositions)
        return window
    }

    override suspend fun fetch(resource: ResourceRef): ByteArray {
        return cdnSelector.fetchMedia(segmentClient, Kind.SEGMENT, resource.value, hosts).second
    }

    override suspend fun close() {
        // Resolve creates a candidate driver. If it is discarded before it is opened (quality
        // probe), it holds no HTTP lease and must not evict the currently recording driver's key.
        if (playlistClientDelegate.isInitialized()) httpClientProvider.evict(playlistKey)
        if (segmentClientDelegate.isInitialized()) httpClientProvider.evict(segmentKey)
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
    }
}

private suspend fun CdnSelector.fetchMedia(
    client: HttpClient,
    kind: Kind,
    url: String,
    hosts: List<String>
): Pair<String, ByteArray> {
    val origin = Url(url).host
    val urls = (listOf(origin) + hosts).distinct().map { host ->
        if (host == origin) url else URLBuilder(url).apply { this.host = host }.buildString()
    }
    return fetchUrls(client, kind, urls)
}

private suspend fun CdnSelector.fetchUrls(
    client: HttpClient,
    kind: Kind,
    urls: List<String>
): Pair<String, ByteArray> {
    val label = kind.name.lowercase()
    val remaining = linkedMapOf<String, String>()
    urls.forEach { url -> remaining.putIfAbsent(Url(url).host, url) }
    // Attribute a missing resource or rejected master credential only after a peer serves it.
    val failedIfPeerSucceeds = mutableListOf<String>()
    var temporary: DriverError.Temporary? = null
    var missingStatus = 404
    var masterAuthError: DriverError.Expired? = null
    while (remaining.isNotEmpty()) {
        val lease = acquire(kind, remaining.keys.toList())
        try {
            val url = remaining.remove(lease.host)!!
            val status: Int
            val bytes: ByteArray
            val finalUrl: String
            try {
                val response = client.get(url)
                status = response.status.value
                finalUrl = response.call.request.url.toString()
                bytes = if (status in 200..299) {
                    response.body()
                } else {
                    response.bodyAsChannel().cancel(null)
                    ByteArray(0)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lease.failure()
                temporary = DriverError.Temporary("$label fetch failed: ${e.javaClass.simpleName}")
                continue
            }
            when {
                status in 200..299 && bytes.isEmpty() -> {
                    lease.failure()
                    temporary = DriverError.Temporary("$label HTTP $status empty body")
                }
                status in 200..299 -> {
                    lease.success(bytes.size.toLong())
                    failedIfPeerSucceeds.forEach { recordFailure(it, kind) }
                    return finalUrl to bytes
                }
                status == 401 || status == 403 -> {
                    val error = DriverError.Expired("$label HTTP $status")
                    if (kind != Kind.MASTER) throw error
                    failedIfPeerSucceeds.add(lease.host)
                    masterAuthError = error
                }
                status == 404 || (kind == Kind.SEGMENT && status == 410) -> {
                    missingStatus = status
                    if (status == 404) failedIfPeerSucceeds.add(lease.host)
                }
                else -> {
                    lease.failure()
                    temporary = DriverError.Temporary("$label HTTP $status")
                }
            }
        } finally {
            lease.close()
        }
    }
    temporary?.let { throw it }
    masterAuthError?.let { throw it }
    if (urls.isEmpty()) throw DriverError.Temporary("no $label host configured")
    if (kind == Kind.SEGMENT) throw DriverError.PermanentUnit("$label HTTP $missingStatus")
    throw DriverError.Expired("$label HTTP $missingStatus")
}

class XHamsterLiveMediaSourceResolver(
    private val config: XHamsterLiveConfig,
    private val tokenLookup: (GrantRef?) -> String?,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val cdnSelector: CdnSelector = CdnSelector("xhamsterlive"),
    private val masterUrlBuilder: (String, String, String?) -> List<String> = { modelId, pkey, token ->
        defaultMasterUrls(config.hosts, modelId, pkey, token)
    }
) : MediaSourceResolver {
    constructor(
        config: XHamsterLiveConfig,
        tokenLookup: (GrantRef?) -> String?,
        httpClientProvider: HttpClientProvider,
        masterUrlBuilder: (String, String, String?) -> List<String>
    ) : this(config, tokenLookup, httpClientProvider, CdnSelector("xhamsterlive"), masterUrlBuilder)

    override suspend fun resolve(request: SourceRequest): SourceResult {
        val modelId = request.channel.nativeId
        val token = tokenLookup(request.grant)
        val masterClient = httpClientProvider.proxied("xhlive_master_$modelId", expectSuccess = false)
        val requestedKey = (request.options["pkey"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: config.streamAuthKey
        val masterUrls = masterUrlBuilder(modelId, requestedKey, token)

        val (masterUrl, masterBytes) = try {
            cdnSelector.fetchUrls(masterClient, Kind.MASTER, masterUrls)
        } catch (e: DriverError) {
            return SourceResult.Unavailable(e.message.orEmpty())
        } finally {
            httpClientProvider.evict("xhlive_master_$modelId")
        }
        val parsedMaster = try {
            XHamsterLiveM3u8.parseMaster(masterBytes.decodeToString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriverError.PermanentUnit) {
            throw e
        } catch (e: Exception) {
            return SourceResult.Unavailable("master playlist error: ${e.javaClass.simpleName}")
        }

        val matchedEntry = parsedMaster.pschKeys.firstNotNullOfOrNull { raw ->
            val keyName = raw.substringAfter(":")
            config.decryptKeys[keyName]?.let { keyName to it }
        } ?: config.decryptKeys[requestedKey]?.let { requestedKey to it }
            ?: return SourceResult.Unavailable("no matching decrypt key")

        val (keyName, decryptKey) = matchedEntry
        val variant = XHamsterLiveM3u8.selectVariant(parsedMaster, request.quality)
            ?: return SourceResult.Unavailable("no playable variant")
        val variantUrl = buildUrl {
            takeFrom(XHamsterLiveM3u8.resolveUri(masterUrl, variant.url))
            parameters["psch"] = "v2"
            parameters["pkey"] = keyName
            token?.takeIf(String::isNotBlank)?.let { parameters["aclAuth"] = it }
        }.toString()

        val episode = request.observation?.episode
            ?: EpisodeKey(request.channel, request.grant?.episode?.occurrence ?: "live")
        val timeline = TimelineKey(episode, "${variant.name}:$keyName")

        val probeClient = httpClientProvider.proxied("xhlive_m3u8_$modelId", expectSuccess = false)
        val (probeUrl, probeBytes) = try {
            cdnSelector.fetchMedia(probeClient, Kind.PLAYLIST, variantUrl, config.hosts.hlsHosts)
        } catch (e: DriverError) {
            return SourceResult.Unavailable(e.message.orEmpty())
        } finally {
            // The driver owns xhlive_<modelId>_{m3u8,seg}; probe/master clients are scratch.
            httpClientProvider.evict("xhlive_m3u8_$modelId")
        }
        val initialParsed = try {
            XHamsterLiveM3u8.parseMedia(probeBytes.decodeToString(), decryptKey, probeUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriverError.PermanentUnit) {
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
            stablePositions = stablePositions,
            cdnSelector = cdnSelector,
            currentHosts = { config.hosts.hlsHosts }
        )
        return SourceResult.Available(
            MediaSource(
                resource = ResourceRef(probeUrl),
                driver = driver,
                capabilities = SourceCapabilities(
                    completeUnits = true,
                    stablePositions = stablePositions,
                    independentlyDecodable = true
                ),
                timeline = timeline,
                extension = "mp4",
                initializationValidator = InitializationValidator {
                    HlsEncryptionGuard.initRejectionReason(it)
                },
                quality = variant.name.ifBlank { null }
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
