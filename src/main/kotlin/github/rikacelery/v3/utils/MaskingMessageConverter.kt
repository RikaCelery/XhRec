package github.rikacelery.v3.utils

import ch.qos.logback.classic.pattern.MessageConverter
import ch.qos.logback.classic.spi.ILoggingEvent

class MaskingMessageConverter : MessageConverter() {

    override fun convert(event: ILoggingEvent): String {
        val msg = event.formattedMessage ?: return ""
        return mask(msg)
    }

    companion object {
        /**
         * The credential patterns on their own: token, cookie, key and proxy values.
         *
         * Shared with anything that renders internal state outside the log pipeline —
         * `GET /diagnose` embeds state machine transition data verbatim, and that data carries
         * playlist URLs. Unlike [mask] this leaves room ids alone: those are masked in logs because
         * a log line travels, while the diagnose view already reports the room it is about.
         */
        fun maskCredentials(text: String): String {
            if (!SensitiveStringRegistry.enabled) return text
            return redactAlways(text)
        }

        /**
         * Always-on redaction for log statements that would otherwise capture arbitrary wire
         * messages or exceptions. Unlike [maskCredentials] this does not depend on the operator's
         * mask toggle: templates and third-party message payloads must never carry secrets even
         * when display masking is disabled.
         */
        fun redactAlways(text: String): String =
            STATIC_RULES.fold(text) { acc, rule -> rule.first.replace(acc, rule.second) }

        /**
         * Full log masking pipeline for ordinary messages. With masking disabled the original text
         * is returned untouched (deliberate raw-log debugging mode).
         */
        fun mask(text: String): String {
            if (!SensitiveStringRegistry.enabled) return text
            return maskInternal(text, collapseUrls = false)
        }

        /**
         * Mask-ON pipeline for throwable stacks and third-party wire/HTTP text. It follows the same
         * toggle as [mask] (OFF returns raw); when ON, complete URLs are conservatively collapsed
         * to <url> so unknown signed query/path credentials cannot escape.
         */
        fun maskForSensitiveOutput(text: String): String {
            if (!SensitiveStringRegistry.enabled) return text
            return maskInternal(text, collapseUrls = true)
        }

        private fun maskInternal(text: String, collapseUrls: Boolean): String {
            var msg = redactAlways(text)
            if (collapseUrls) {
                // Unknown signed URL parameters/path segments cannot be enumerated. Wire/throwable
                // text is conservative: the whole absolute URL becomes <url> so AWS/Google/CDN
                // credentials never leak through a query name we did not anticipate.
                msg = URL_RULE.replace(msg) { "<url>" }
            }
            // Room ids are masked before the substring pass and only here: an id is pure digits, so
            // maskText must never hold it (it would rewrite every unrelated number). The replacement
            // is the room's own name mask, which keeps an id and its model name readable as one entity.
            msg = ROOM_ID_RULE.replace(msg) { m ->
                m.groupValues[1] + m.groupValues[2] +
                    SensitiveStringRegistry.maskPattern(m.groupValues[3]) + m.groupValues[4]
            }
            msg = SensitiveStringRegistry.maskText(msg)
            if (!collapseUrls) {
                // Ordinary mask-ON logs retain host/path diagnostics, with room ids inside URLs
                // replaced by the same stable mask as the room name.
                msg = URL_RULE.replace(msg) { url ->
                    PATH_ID_RULE.replace(url.value) { m -> SensitiveStringRegistry.maskPattern(m.value) }
                }
            }
            return msg
        }

        /**
         * Masks the id segments of a *bare* path, i.e. one that is not wrapped in a URL.
         *
         * [mask] applies [PATH_ID_RULE] only inside a full `https://…` match, so a path logged on
         * its own (`api/front/v2/models/1001/cam`) would carry a raw room id into a log that masks
         * every other one. Anything that logs a bare path routes it through here.
         */
        fun maskPath(path: String): String =
            if (!SensitiveStringRegistry.enabled) path
            else PATH_ID_RULE.replace(path) { m -> SensitiveStringRegistry.maskPattern(m.value) }

        private val SENSITIVE_NAMES = "proxy-authorization|authorization|x-api-key|x-auth-token|x-csrf-token|x-xsrf-token|x-session-token|x-access-token|access_token|refresh_token|id_token|modeltoken|csrftoken|csrftimestamp|sessionid|session_id|session_?token|security-?token|signature|sig|password|secret|token|credential|credentials|api_?key|client_secret|awsaccesskeyid|googleaccessid|key-pair-id|policy|x-amz-[a-z0-9-]+|x-goog-[a-z0-9-]+|access_key|secret_key"

        private val STATIC_RULES: List<Pair<Regex, String>> = listOf(
            // JWT token
            Regex("eyJ[a-zA-Z0-9_-]+\\.[a-zA-Z0-9_-]+\\.[a-zA-Z0-9_-]+") to "***jwt***",
            // Quoted Cookie header value is masked as one complete quoted value, including escapes.
            Regex("(?i)(?<![A-Za-z0-9_-])Cookie:\\s*(?:\"(?:\\\\.|[^\"\\\\\\r\\n])*\"|'(?:\\\\.|[^'\\\\\\r\\n])*')") to "Cookie: ***",
            // Entire Cookie header: every name=value pair (any cookie name/count) is consumed until
            // the next non-cookie field/newline, never truncated at the first semicolon.
            Regex("(?i)(?<![A-Za-z0-9_-])Cookie:\\s*[^\\s;=,]+=(?:\"[^\"]*\"|[^\\s;]*)(?:\\s*;\\s*[^\\s;=,]+=(?:\"[^\"]*\"|[^\\s;]*))*") to "Cookie: ***",
            // Fail-closed raw Cookie header without name=value: mask to line end or the next
            // explicit log field (`nextField=`) / pipe separator. Negative lookahead avoids
            // re-consuming an already-masked `Cookie: *** nextField=...` result.
            Regex("(?i)(?<![A-Za-z0-9_-])Cookie:\\s*+(?!\\*\\*\\*)[^\\r\\n]*?(?=\\s+\\|\\s*|\\s+(?=[A-Za-z_][A-Za-z0-9_.-]*=)|$)") to "Cookie: ***",
            // cookie="sid=a; other=b" / cookie=... assignment form (quoted complete value).
            Regex("(?i)([\"']?cookie[\"']?\\s*[=:]\\s*)(?:\"(?:\\\\.|[^\"\\\\\\r\\n])*\"|'(?:\\\\.|[^'\\\\\\r\\n])*')") to "$1***",
            Regex("(?i)(?<![A-Za-z0-9_-])cookie\\s*[=:]\\s*[^\\s;=,]+=(?:\"[^\"]*\"|[^\\s;]*)(?:\\s*;\\s*[^\\s;=,]+=(?:\"[^\"]*\"|[^\\s;]*))*") to "cookie=***",
            Regex("(?i)Set-Cookie:\\s*[^\\r\\n]+") to "Set-Cookie: ***",
            // Quoted/unquoted proxy authorization and authorization headers. Quoted values may
            // contain spaces (Bearer scheme) and are consumed through the closing quote only.
            Regex("(?i)(?<![A-Za-z0-9_-])Proxy-Authorization\\s*[:=]\\s*(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|(?:Bearer\\s+|Basic\\s+)?[^\\s,;\\r\\n]+)") to "Proxy-Authorization: ***",
            Regex("(?i)(?<![A-Za-z0-9_-])Authorization\\s*[:=]\\s*(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|(?:Bearer\\s+|Basic\\s+)?[^\\s,;\\r\\n]+)") to "Authorization: ***",
            // aclAuth URL parameter
            Regex("(?i)aclAuth=[^&\\s]+") to "aclAuth=***",
            // pkey URL parameter value
            Regex("(?i)pkey=[^&\\s]+") to "pkey=***",
            // HTTP proxy address
            Regex("proxy=https?://[^\\s]+") to "proxy=***",
            // Common signed-URL query parameters (case-insensitive full parameter/signature family).
            Regex("(?i)([?&](?:$SENSITIVE_NAMES|expires|exp|auth|key)=)[^&#\\s]+") to "$1***",
            // Optional quoted key + quoted/unquoted value, for JSON `"token":"SECRET","next":"ok"`,
            // `Authorization="Bearer ..."`, header/query key=value and escaped quoted values.
            // Only the value is replaced; closing quotes/brackets and following JSON keys survive.
            Regex("(?i)((?<![A-Za-z0-9_-])[\"']?(?:$SENSITIVE_NAMES)[\"']?\\s*[=:]\\s*)(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^\\s,;&)}\\]\"']+)") to "$1***",
        )

        /** Covers `roomId=1001`, `roomId="1001"`, `"roomId":1001` and `roomId: 1001`. */
        private val ROOM_ID_RULE = Regex("""(["']?roomId["']?\s*[=:]\s*)(["']?)(\d+)(["']?)""")

        /** An absolute http(s) URL, greedily up to the first whitespace. */
        private val URL_RULE = Regex("""https?://\S+""")

        /**
         * A 3+ digit run that is a whole path segment (`/hls/1001/master`), or the start of a file
         * name (`/1001_480p_h264_...mp4`). Two digits or fewer are left alone so versions (`v2`) and
         * resolutions are not touched; segment ids and timestamps are not path segments.
         */
        private val PATH_ID_RULE = Regex("""(?<=/)(\d{3,})(?=[/?_.]|$)""")
    }
}
