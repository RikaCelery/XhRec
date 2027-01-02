package github.rikacelery.v3.platforms.chaturbate

import github.rikacelery.v3.platform.*
import github.rikacelery.v3.platforms.hls.HlsEncryptionGuard
import github.rikacelery.v3.utils.DefaultHttpClientProvider
import github.rikacelery.v3.utils.HttpClientProvider
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.toByteArray
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException

object ChaturbatePositioning : Positioning {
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
        val prevSeq = previous.value.toLongOrNull() ?: return Alignment.Unknown
        val successor = next.units.firstOrNull { unit ->
            val pos = unit.position ?: return@firstOrNull false
            if (pos.timeline != previous.timeline) return@firstOrNull false
            val seq = pos.value.toLongOrNull() ?: return@firstOrNull false
            seq > prevSeq
        } ?: return Alignment.Unknown
        val nextSeq = successor.position!!.value.toLong()
        return if (nextSeq == prevSeq + 1L) Alignment.Successor(successor.position)
        else Alignment.Gap("skipped ${nextSeq - prevSeq - 1L} segments")
    }
}

class ChaturbateSegmentedDriver(
    private val variantUrl: String,
    private val timeline: TimelineKey,
    initialWindow: MediaWindow? = null,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider,
    private val clientKey: String = "cb_${timeline.episode.channel.nativeId}",
    private val referer: String? = null,
    private val origin: String? = null,
    private val cookieJarKey: String = CHATURBATE_ANONYMOUS_COOKIE_JAR
) : SegmentedDriver {
    private val playlistKey = "${clientKey}_m3u8"
    private val segmentKey = "${clientKey}_seg"
    private val playlistClientDelegate = lazy {
        httpClientProvider.impersonated(playlistKey, expectSuccess = false, cookieJarKey = cookieJarKey)
    }
    private val playlistClient by playlistClientDelegate
    private val segmentClientDelegate = lazy {
        httpClientProvider.impersonated(segmentKey, expectSuccess = false, cookieJarKey = cookieJarKey)
    }
    private val segmentClient by segmentClientDelegate
    private var prefetched: MediaWindow? = initialWindow
    private var lastMaxSeq: Long? = initialWindow?.units?.mapNotNull { it.position?.value?.toLongOrNull() }?.maxOrNull()

    override val positioning: Positioning = ChaturbatePositioning

    override suspend fun readWindow(after: MediaPosition?): MediaWindow {
        prefetched?.let { window ->
            prefetched = null
            return window
        }
        val response = try {
            playlistClient.get(variantUrl) {
                header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
                referer?.let { header(HttpHeaders.Referrer, it) }
                origin?.let { header(HttpHeaders.Origin, it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw DriverError.Temporary("playlist fetch failed: ${e.javaClass.simpleName}")
        }
        val text = when (val status = response.status.value) {
            in 200..299 -> response.bodyAsChannel().toByteArray().decodeToString()
            401, 403, 404, 410 -> throw DriverError.Expired("playlist HTTP $status")
            else -> throw DriverError.Temporary("playlist HTTP $status")
        }
        val parsed = ChaturbateHls.parseMedia(text, variantUrl)
        val maxSeq = parsed.segments.lastOrNull()?.sequence
        val previousMax = lastMaxSeq
        if (maxSeq != null && previousMax != null && maxSeq < previousMax) {
            throw DriverError.Expired("HLS media sequence reset")
        }
        if (maxSeq != null) lastMaxSeq = maxSeq
        val window = toMediaWindow(parsed, timeline)
        return window
    }

    override suspend fun fetch(resource: ResourceRef): ByteArray {
        val response = try {
            segmentClient.get(resource.value) {
                header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
                referer?.let { header(HttpHeaders.Referrer, it) }
                origin?.let { header(HttpHeaders.Origin, it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw DriverError.Temporary("segment fetch failed: ${e.javaClass.simpleName}")
        }
        return when (val status = response.status.value) {
            in 200..299 -> response.bodyAsChannel().toByteArray()
            401, 403 -> throw DriverError.Expired("segment HTTP $status")
            404, 410 -> throw DriverError.PermanentUnit("segment HTTP $status")
            else -> throw DriverError.Temporary("segment HTTP $status")
        }
    }

    override suspend fun close() {
        // A resolved-but-never-opened driver (e.g. a quality-change probe) holds no client
        // lease. Evicting its shared key would drop the lease of the session still recording.
        if (playlistClientDelegate.isInitialized()) httpClientProvider.evict(playlistKey)
        if (segmentClientDelegate.isInitialized()) httpClientProvider.evict(segmentKey)
    }

    companion object {
        internal fun toMediaWindow(parsed: ChaturbateMediaPlaylist, timeline: TimelineKey): MediaWindow {
            val units = parsed.segments.map { seg ->
                MediaUnit(
                    resource = ResourceRef(seg.url),
                    position = MediaPosition(timeline, seg.sequence.toString()),
                    stableId = seg.sequence.toString(),
                    initialization = seg.initUrl?.let(::ResourceRef)
                )
            }
            return MediaWindow(units, ended = parsed.ended)
        }
    }
}

class ChaturbateMediaSourceResolver(
    private val apiClient: ChaturbateApiClient,
    private val contextLookup: (GrantRef?) -> Pair<String, ChaturbateRoomContext>?,
    private val httpClientProvider: HttpClientProvider = DefaultHttpClientProvider
) : MediaSourceResolver {
    override suspend fun resolve(request: SourceRequest): SourceResult {
        val slug = request.channel.nativeId
        val cookieJarKey = chaturbateCookieJarKey(request.grant?.account)
        val origin = apiClient.mediaOrigin()
        val referer = "$origin/"
        val cached = contextLookup(request.grant)
        val ctx = cached?.second ?: try {
            apiClient.fetchRoomContext(slug, cached?.first.orEmpty(), cookieJarKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SourceResult.Unavailable(e.message ?: e.javaClass.simpleName)
        }
        if (ctx.restricted) {
            return SourceResult.Unavailable("channel restricted (possible geo-block)")
        }
        if (ctx.hlsSource.isBlank()) {
            return SourceResult.Unavailable("no hls_source (status=${ctx.roomStatus})")
        }

        val probeClient = httpClientProvider.impersonated(
            "cb_m3u8_$slug",
            expectSuccess = false,
            cookieJarKey = cookieJarKey
        )
        try {
        val cmafUrl = if (ctx.cmafEdge) ChaturbateHls.cmafFallbackUrl(ctx.hlsSource) else null
        var entryUrl = cmafUrl ?: ctx.hlsSource
        var entryRes = try {
            probeClient.get(entryUrl) {
                header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
                header(HttpHeaders.Referrer, referer)
                header(HttpHeaders.Origin, origin)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SourceResult.Unavailable("playlist fetch failed: ${e.javaClass.simpleName}")
        }
        if (entryRes.status.value !in 200..299 && cmafUrl != null && entryUrl != ctx.hlsSource) {
            // The master token is single-use. The failed CMAF probe already burned the first
            // source's token, so ask the page for a new hls_source instead of retrying the old
            // URL with the same token.
            val refreshed = try {
                apiClient.fetchRoomContext(slug, cached?.first.orEmpty(), cookieJarKey)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            entryUrl = refreshed?.hlsSource?.takeIf { it.isNotBlank() } ?: ctx.hlsSource
            entryRes = try {
                probeClient.get(entryUrl) {
                    header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
                    header(HttpHeaders.Referrer, referer)
                    header(HttpHeaders.Origin, origin)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return SourceResult.Unavailable("hls fallback failed: ${e.javaClass.simpleName}")
            }
        }
        if (entryRes.status.value !in 200..299) {
            return SourceResult.Unavailable("playlist probe HTTP ${entryRes.status.value}")
        }

        val entryText = entryRes.bodyAsChannel().toByteArray().decodeToString()
        val variantUrl: String
        val variantName: String
        val resolvedQuality: String?
        val initialParsed: ChaturbateMediaPlaylist
        if (ChaturbateHls.isMasterPlaylist(entryText)) {
            val master = ChaturbateHls.parseMaster(entryText, entryUrl)
            val variant = ChaturbateHls.selectVariant(master, request.quality)
                ?: return SourceResult.Unavailable("no playable variant")
            variantUrl = variant.url
            variantName = variant.name.ifBlank { "default" }
            resolvedQuality = variant.name.ifBlank { null }
            val mediaRes = try {
                probeClient.get(variantUrl) {
                    header(HttpHeaders.UserAgent, CHATURBATE_BROWSER_UA)
                    header(HttpHeaders.Referrer, referer)
                    header(HttpHeaders.Origin, origin)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return SourceResult.Unavailable("variant fetch failed: ${e.javaClass.simpleName}")
            }
            if (mediaRes.status.value !in 200..299) {
                return SourceResult.Unavailable("variant probe HTTP ${mediaRes.status.value}")
            }
            initialParsed = ChaturbateHls.parseMedia(mediaRes.bodyAsChannel().toByteArray().decodeToString(), variantUrl)
        } else {
            variantUrl = entryUrl
            variantName = "default"
            resolvedQuality = "source"
            initialParsed = ChaturbateHls.parseMedia(entryText, entryUrl)
        }

        val episode = request.observation?.episode
            ?: EpisodeKey(request.channel, request.grant?.episode?.occurrence ?: "live")
        val timeline = TimelineKey(episode, "$variantName:${initialParsed.discontinuitySequence}")
        val initialWindow = ChaturbateSegmentedDriver.toMediaWindow(initialParsed, timeline)
        val driver = ChaturbateSegmentedDriver(
            variantUrl = variantUrl,
            timeline = timeline,
            initialWindow = initialWindow,
            httpClientProvider = httpClientProvider,
            clientKey = "cb_$slug",
            referer = referer,
            origin = origin,
            cookieJarKey = cookieJarKey
        )
        return SourceResult.Available(
            MediaSource(
                resource = ResourceRef(variantUrl),
                driver = driver,
                capabilities = SourceCapabilities(
                    completeUnits = true,
                    stablePositions = true,
                    independentlyDecodable = true
                ),
                timeline = timeline,
                extension = initialParsed.containerExtension,
                initializationValidator = InitializationValidator {
                    HlsEncryptionGuard.initRejectionReason(it)
                },
                quality = resolvedQuality
            )
        )
        } finally {
            // Probe clients are per-resolution scratch state; the recording driver owns its own
            // cb_<slug>_m3u8/_seg clients and evicts them on close. Keeping this one forever would
            // retain a Ktor/OkHttp pool for every channel ever resolved/imported.
            httpClientProvider.evict("cb_m3u8_$slug")
        }
    }
}
