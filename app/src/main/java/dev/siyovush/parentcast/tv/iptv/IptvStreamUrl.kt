package dev.siyovush.parentcast.tv.iptv

import java.net.URI
import java.net.URISyntaxException

/**
 * Structural validation of a parent-entered stream URL. Transport-level checks
 * (DNS, redirects, private addresses, HLS segment and key URLs) belong to the
 * network layer and are deliberately out of scope for this model.
 */
object IptvStreamUrl {
    private const val MAX_LENGTH = 2048

    fun requireValid(url: String, format: StreamFormat): String {
        require(url.length in 1..MAX_LENGTH && url == url.trim()) { "Invalid stream URL length" }
        val uri = try {
            URI(url)
        } catch (e: URISyntaxException) {
            throw IllegalArgumentException("Malformed stream URL", e)
        }
        require(uri.scheme?.lowercase() == "https") { "Only HTTPS streams are allowed" }
        require(uri.rawUserInfo == null) { "User info is not allowed in stream URLs" }
        require(uri.rawFragment == null) { "Fragments are not allowed in stream URLs" }
        require(uri.port == -1 || uri.port == 443) { "Only the default HTTPS port is allowed" }
        require(!uri.host.isNullOrEmpty()) { "Stream URL must have a host" }
        val path = uri.rawPath.orEmpty()
        when (format) {
            StreamFormat.HLS -> require(path.endsWith(".m3u8", ignoreCase = true)) {
                "HLS stream URL must point to an .m3u8 playlist"
            }
        }
        return url
    }
}
