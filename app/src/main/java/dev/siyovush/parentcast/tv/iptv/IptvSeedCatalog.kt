package dev.siyovush.parentcast.tv.iptv

/**
 * Starter candidates from the owner-approved 2026-11-08 report (tasks/IPTV_HERDR.md).
 * Nothing is approved for the child and nothing carries a baked availability claim:
 * every stream starts UNCHECKED. One-off Ubuntu playlist probes of these URLs are
 * recorded in the stage report, not in the catalog; they are not a hardware or
 * rights verdict.
 */
object IptvSeedCatalog {
    fun catalog(): IptvCatalog = IptvCatalog(
        channels = listOf(
            IptvChannel(
                id = "RadostMoya.ru",
                feedId = "SD",
                name = "Радость моя",
                language = "ru",
                origin = ChannelOrigin.IPTV_ORG,
                advertising = Advertising.UNKNOWN,
                description = "Семейный образовательный канал православной направленности; только после осознанного выбора родителя",
                sourceUrl = "https://radostmoya.ru/",
                streams = listOf(
                    IptvStream(
                        id = "radm-mediacdn",
                        url = "https://radm.mediacdn.ru/cdn/radost/playlist.m3u8",
                        label = "576p",
                    ),
                ),
            ),
            IptvChannel(
                id = "SmileTV.ru",
                feedId = "SD",
                name = "Смайл ТВ",
                language = "ru",
                origin = ChannelOrigin.IPTV_ORG,
                advertising = Advertising.UNKNOWN,
                description = "Детский развлекательный канал; длительная стабильность потока не подтверждена",
                sourceUrl = "https://smile-tv.org/",
                streams = listOf(
                    IptvStream(
                        id = "streamlock",
                        url = "https://5d23269b3ec0c.streamlock.net/WEB_Smilik/ngrp:Smilik.stream-adaptive/playlist.m3u8",
                        label = "720p",
                    ),
                ),
            ),
            IptvChannel(
                id = "Carousel.ru",
                feedId = "SD",
                name = "Карусель",
                language = "ru",
                origin = ChannelOrigin.IPTV_ORG,
                advertising = Advertising.ADS_PRESENT,
                description = "Федеральный детский телеканал; официальный эфир «Медиавитрины», канал содержит рекламу",
                sourceUrl = "https://www.karusel-tv.ru/live",
                streams = listOf(
                    IptvStream(
                        id = "smotrim",
                        url = "https://stream.smotrim.ru/hls2/karusel/playlist_3.m3u8",
                        label = "576p",
                    ),
                ),
            ),
            IptvChannel(
                id = "PBSKids.us",
                feedId = "SD",
                name = "PBS Kids",
                language = "en",
                origin = ChannelOrigin.IPTV_ORG,
                advertising = Advertising.AD_FREE_CLAIMED,
                description = "Детский канал PBS; вещатель заявляет бесплатный просмотр без рекламы, полный аудит вставок не проводился",
                sourceUrl = "https://pbskids.org/apps/pbs-kids-video?ct=t",
                streams = listOf(
                    IptvStream(
                        id = "pbskids-est",
                        url = "https://livestream.pbskids.org/out/v1/14507d931bbe48a69287e4850e53443c/est.m3u8",
                        label = "720p",
                    ),
                ),
            ),
            IptvChannel(
                id = "SpacetoonArabic.ae",
                feedId = "SD",
                name = "Spacetoon Arabic",
                language = "ar",
                origin = ChannelOrigin.IPTV_ORG,
                advertising = Advertising.UNKNOWN,
                description = "Детский канал; аудиодорожка HLS помечена eng, при несовпадении язык исправляется родителем",
                sourceUrl = "https://spacetoongo.com/ar",
                streams = listOf(
                    IptvStream(
                        id = "spacetoongo-uae",
                        url = "https://live-uae-next.spacetoongo.com/ST_MENA_NEXT/hls/r9p2hjipmw2kl.m3u8",
                        label = "576p",
                    ),
                ),
            ),
            IptvChannel(
                id = "MBC3USA.us",
                feedId = "SD",
                name = "MBC 3 USA",
                language = "ar",
                origin = ChannelOrigin.IPTV_ORG,
                advertising = Advertising.UNKNOWN,
                description = "Детский канал MBC; региональная версия USA, доступность в других регионах не подтверждена",
                streams = listOf(
                    IptvStream(
                        id = "edgenext",
                        url = "https://shd-gcp-live.edgenextcdn.net/live/bitmovin-mbc-3-usa/5d58265a862a476dc7f97694addb5ded/index.m3u8",
                        label = "1080p",
                    ),
                ),
            ),
        ),
    )
}
