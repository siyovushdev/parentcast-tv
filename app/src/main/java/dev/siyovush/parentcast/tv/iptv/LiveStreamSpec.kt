package dev.siyovush.parentcast.tv.iptv

/** Exact live identity: channel+feed key, stream id and the URL the parent approved. */
data class LiveStreamSpec(
    val channelKey: String,
    val streamId: String,
    val url: String,
) {
    init {
        require(channelKey.isNotBlank() && streamId.isNotBlank())
        IptvStreamUrl.requireValid(url, StreamFormat.HLS)
    }
}

fun IptvCatalog.approvedStream(spec: LiveStreamSpec): IptvStream? =
    channel(spec.channelKey)?.streams?.find {
        it.id == spec.streamId && it.url == spec.url && it.approved
    }
