import Foundation

struct WatchRepository {
    func getMediaFiles(
        subjectId: String,
        detailPath: String?,
        season: Int,
        episode: Int,
        tmdbId: Int? = nil,
        tv: Bool? = nil,
        forDownload: Bool = false
    ) async throws -> MediaFiles? {
        let resolvedTmdb = tmdbId ?? StreamTmdbIds.parse(subjectId)
        let isTV = tv ?? (season > 0 || episode > 0)
        if forDownload {
            let box = await MovieBoxClient.shared.fetchMediaFiles(
                subjectId: subjectId,
                tmdbId: resolvedTmdb,
                tv: isTV,
                season: season,
                episode: episode
            )
            guard let box else { return nil }
            return MediaFiles(
                sources: box.offlineDownloadSources,
                captions: box.captions,
                audioTracks: box.audioTracks,
                title: box.title,
                poster: box.poster
            )
        }
        guard let resolvedTmdb else {
            return await MovieBoxClient.shared.fetchMediaFiles(
                subjectId: subjectId,
                tmdbId: nil,
                tv: isTV,
                season: season,
                episode: episode
            )
        }
        if let shegu = await fetchShegu(tmdbId: resolvedTmdb, tv: isTV, season: season, episode: episode) {
            return shegu
        }
        if let vix = await fetchVixSrc(tmdbId: resolvedTmdb, tv: isTV, season: season, episode: episode) {
            return vix
        }
        if let vidnest = await fetchVidNest(tmdbId: resolvedTmdb, tv: isTV, season: season, episode: episode) {
            return vidnest
        }
        // Direct MovieBox / Lookr fallback.
        return await MovieBoxClient.shared.fetchMediaFiles(
            subjectId: subjectId,
            tmdbId: resolvedTmdb,
            tv: isTV,
            season: season,
            episode: episode
        )
    }

    func fetchAlternateSources(
        subjectId: String,
        detailPath: String?,
        season: Int,
        episode: Int,
        tmdbId: Int?,
        tv: Bool,
        existing: MediaFiles
    ) async -> MediaFiles {
        let resolvedTmdb = tmdbId ?? StreamTmdbIds.parse(subjectId)
        var merged = existing
        if !existing.hasProvider(VideoSource.shegu), let resolvedTmdb,
           let extra = await fetchShegu(tmdbId: resolvedTmdb, tv: tv, season: season, episode: episode) {
            merged = merge(merged, extra) ?? merged
        }
        if !existing.hasProvider(VideoSource.vixsrc), let resolvedTmdb,
           let extra = await fetchVixSrc(tmdbId: resolvedTmdb, tv: tv, season: season, episode: episode) {
            merged = merge(merged, extra) ?? merged
        }
        if !existing.hasProvider(VideoSource.vidnest), let resolvedTmdb,
           let extra = await fetchVidNest(tmdbId: resolvedTmdb, tv: tv, season: season, episode: episode) {
            merged = merge(merged, extra) ?? merged
        }
        if !existing.hasProvider(VideoSource.moviebox),
           let extra = await MovieBoxClient.shared.fetchMediaFiles(
                subjectId: subjectId,
                tmdbId: resolvedTmdb,
                tv: tv,
                season: season,
                episode: episode
           ) {
            merged = merge(merged, extra) ?? merged
        }
        return merged
    }

    private func fetchVixSrc(tmdbId: Int, tv: Bool, season: Int, episode: Int) async -> MediaFiles? {
        guard let playlist = await VixSrcClient.fetchPlaylist(tmdbId: tmdbId, tv: tv, season: season, episode: episode) else {
            return nil
        }
        let headers = [
            "Referer": playlist.referer,
            "User-Agent": VixSrcClient.userAgent,
        ]
        let masterBody = await fetchPlaylistBody(playlist.playlistURL, headers: headers)
        let sources = hlsQualitySources(
            masterURL: playlist.playlistURL,
            masterBody: masterBody,
            variants: playlist.variants.map { ($0.url, $0.resolution, $0.bandwidth) },
            headers: headers,
            provider: VideoSource.vixsrc,
            format: "vixsrc-hls"
        )
        return MediaFiles(sources: sources, captions: playlist.captions, audioTracks: playlist.audioTracks, title: nil, poster: nil)
    }

    private func fetchVidNest(tmdbId: Int, tv: Bool, season: Int, episode: Int) async -> MediaFiles? {
        guard let playlist = await VidNestClient.fetchPlaylist(tmdbId: tmdbId, tv: tv, season: season, episode: episode) else {
            return nil
        }
        let headers = VidNestClient.playbackHeaders()
        let masterBody = await fetchPlaylistBody(playlist.playlistURL, headers: headers)
        let sources = hlsQualitySources(
            masterURL: playlist.playlistURL,
            masterBody: masterBody,
            variants: playlist.variants.map { ($0.url, $0.resolution, $0.bandwidth) },
            headers: headers,
            provider: VideoSource.vidnest,
            format: "vidnest-hls"
        )
        return MediaFiles(sources: sources, captions: playlist.captions, audioTracks: [], title: nil, poster: nil)
    }

    private func fetchShegu(tmdbId: Int, tv: Bool, season: Int, episode: Int) async -> MediaFiles? {
        guard let playlist = await SheguClient.fetchPlaylist(tmdbId: tmdbId, tv: tv, season: season, episode: episode) else {
            return nil
        }
        let headers = SheguClient.playbackHeaders(referer: playlist.referer)
        let masterBody = await fetchPlaylistBody(playlist.playlistURL, headers: headers)
        let sources = hlsQualitySources(
            masterURL: playlist.playlistURL,
            masterBody: masterBody,
            variants: playlist.variants.map { ($0.url, $0.resolution, $0.bandwidth) },
            headers: headers,
            provider: VideoSource.shegu,
            format: "shegu-hls"
        )
        return MediaFiles(sources: sources, captions: playlist.captions, audioTracks: [], title: nil, poster: nil)
    }

    /// Auto + named qualities all play the remote master (keeps demuxed AUDIO + CDN headers).
    /// Named rungs are enforced in `WatchView.play` via preferredMaximumResolution / peak bitrate.
    private func hlsQualitySources(
        masterURL: String,
        masterBody: String?,
        variants: [(url: String, resolution: String, bandwidth: Int64)],
        headers: [String: String],
        provider: String,
        format: String
    ) -> [VideoSource] {
        _ = masterBody // used by callers for future lock helpers; variants already parsed
        if variants.isEmpty {
            return [
                VideoSource(
                    url: masterURL,
                    downloadUrl: nil,
                    resolution: "auto",
                    size: 0,
                    isM3U8: true,
                    headers: headers,
                    provider: provider,
                    format: format
                )
            ]
        }
        let hasDemuxedAudio = masterBody?.contains("#EXT-X-MEDIA:TYPE=AUDIO") == true
        var sources: [VideoSource] = [
            VideoSource(
                url: masterURL,
                downloadUrl: nil,
                resolution: "auto",
                size: 0,
                isM3U8: true,
                headers: headers,
                provider: provider,
                format: format
            )
        ]
        for variant in variants {
            let variantURL = variant.url.isEmpty ? masterURL : variant.url
            // Demuxed-audio masters must stay on the master URL or audio disappears / load hangs.
            // Muxed variants can use the media playlist directly.
            let playURL = hasDemuxedAudio ? masterURL : variantURL
            sources.append(
                VideoSource(
                    url: playURL,
                    downloadUrl: variantURL,
                    resolution: variant.resolution,
                    size: variant.bandwidth,
                    isM3U8: true,
                    headers: headers,
                    provider: provider,
                    format: format
                )
            )
        }
        return sources
    }

    private func fetchPlaylistBody(_ url: String, headers: [String: String]) async -> String? {
        guard let resolved = URL(string: url) else { return nil }
        var request = URLRequest(url: resolved)
        for (key, value) in headers {
            request.setValue(value, forHTTPHeaderField: key)
        }
        guard let (data, response) = try? await URLSession.shared.data(for: request),
              let code = (response as? HTTPURLResponse)?.statusCode,
              (200...299).contains(code),
              let body = String(data: data, encoding: .utf8),
              body.contains("#EXTM3U")
        else { return nil }
        return body
    }

    private func merge(_ primary: MediaFiles?, _ extra: MediaFiles?) -> MediaFiles? {
        guard let primary else { return extra }
        guard let extra else { return primary }
        let urls = Set(primary.sources.map(\.url))
        return MediaFiles(
            sources: primary.sources + extra.sources.filter { !urls.contains($0.url) },
            captions: primary.captions + extra.captions.filter { cap in !primary.captions.contains(where: { $0.url == cap.url }) },
            audioTracks: primary.audioTracks + extra.audioTracks,
            title: primary.title ?? extra.title,
            poster: primary.poster ?? extra.poster
        )
    }

}
