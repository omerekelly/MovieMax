import CryptoKit
import Foundation

/// VidNest (`vidnest.pro`) fallback resolver.
/// The page embeds a short-lived `vp` play pass; the stream API returns an
/// AES-256-GCM sealed HLS URL, and subtitles come from its own VTT catalog.
enum VidNestClient {
    static let baseURL = "https://vidnest.pro"
    static let siteOrigin = baseURL
    static let userAgent = AppConfig.iosUserAgent

    // Player constants shipped in VidNest's web bundle.
    private static let playerKey = "3a67e8866ae1d2bb9e81fe7f73315a56eb3bdf5e3e755c7554c8be6910aa6b13"
    private static let decryptKeyHex = "79f8dd4e6917a0b9de2574f99db9d06ccbc18d2b7dc1bf1f3ca91c056987b4cf"
    // `vidly` is the default movie source; TV episodes fall through to r6kd/j5wq.
    private static let sourceCandidates = [
        "vidly", "r6kd", "j5wq", "m2vt", "f3xr", "n8qa", "w3ly", "k9fe", "q7mv",
    ]

    struct Playlist {
        var playlistURL: String
        var referer: String
        var variants: [Variant]
        var captions: [CaptionTrack]
    }

    struct Variant {
        var url: String
        var resolution: String
        var bandwidth: Int64
    }

    static func playbackHeaders() -> [String: String] {
        [
            "User-Agent": userAgent,
            "Referer": siteOrigin + "/",
            "Origin": siteOrigin,
            "Accept": "*/*",
        ]
    }

    static func fetchPlaylist(tmdbId: Int, tv: Bool, season: Int, episode: Int) async -> Playlist? {
        guard tmdbId > 0 else { return nil }
        let pageURL = tv
            ? "\(baseURL)/tv/\(tmdbId)/\(max(season, 1))/\(max(episode, 1))"
            : "\(baseURL)/movie/\(tmdbId)"
        async let captionsTask = fetchCaptions(tmdbId: tmdbId, tv: tv, season: season, episode: episode, pageURL: pageURL)
        async let playPassTask = fetchPlayPass(pageURL: pageURL)
        let captions = await captionsTask
        guard var playPass = await playPassTask else { return nil }
        var refreshedPass = false

        for source in sourceCandidates {
            let apiPath = tv
                ? "/api/stream/v1/tv/\(tmdbId)/\(max(season, 1))/\(max(episode, 1))"
                : "/api/stream/v1/movie/\(tmdbId)"
            let apiURL = baseURL + apiPath + (source == "vidly" ? "" : "?source=\(source)")

            for attempt in 0..<2 {
                let (status, data) = await apiGet(apiURL, pageURL: pageURL, playPass: playPass)
                if (status == 401 || status == 403), attempt == 0, !refreshedPass,
                   let newPass = await fetchPlayPass(pageURL: pageURL) {
                    playPass = newPass
                    refreshedPass = true
                    continue
                }
                guard status == 200,
                      let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                      (json["result"] as? Bool) == true,
                      let sources = json["sources"] as? [[String: Any]],
                      let link = sources.first?["link"] as? String,
                      let resolvedURL = decryptLink(link)
                else { break }

                let headers = playbackHeaders()
                guard let body = await httpGet(url: resolvedURL, headers: headers),
                      body.contains("#EXTM3U")
                else { break }
                let parsed = VixSrcClient.parseMasterPlaylist(body, baseURL: resolvedURL)
                let variants = parsed.variants.map {
                    Variant(url: $0.url, resolution: $0.resolution, bandwidth: $0.bandwidth)
                }
                let mergedCaptions = dedupe(captions + parsed.captions)
                return Playlist(
                    playlistURL: resolvedURL,
                    referer: siteOrigin + "/",
                    variants: variants,
                    captions: mergedCaptions
                )
            }
        }
        return nil
    }

    // MARK: - API

    private static func fetchPlayPass(pageURL: String) async -> String? {
        let (status, data) = await rawGet(pageURL, headers: [
            "User-Agent": userAgent,
            "Accept": "text/html,application/xhtml+xml",
            "Referer": siteOrigin + "/",
        ])
        guard status == 200,
              let html = String(data: data, encoding: .utf8)
        else { return nil }
        if let pass = firstMatch(html, pattern: #"<meta[^>]*name=["']vp["'][^>]*content=["']([^"']+)["']"#) {
            return pass
        }
        return firstMatch(html, pattern: #"<meta[^>]*content=["']([^"']+)["'][^>]*name=["']vp["']"#)
    }

    private static func fetchCaptions(
        tmdbId: Int,
        tv: Bool,
        season: Int,
        episode: Int,
        pageURL: String
    ) async -> [CaptionTrack] {
        let path = tv
            ? "/api/stream/v1/subtitles/tv/\(tmdbId)/\(max(season, 1))/\(max(episode, 1))"
            : "/api/stream/v1/subtitles/movie/\(tmdbId)"
        let baseHeaders = [
            "User-Agent": userAgent,
            "Accept": "application/json",
            "Referer": pageURL,
            "x-player-key": playerKey,
        ]
        let (status, data) = await rawGet(baseURL + path, headers: baseHeaders)
        var tracks: [[String: Any]] = []
        if status == 200,
           let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let parsed = json["tracks"] as? [[String: Any]] {
            tracks = parsed
        }
        if tracks.isEmpty {
            // Episodes often have no embedded tracks; VidNest falls back to its
            // community subtitle catalog (`/subtitles/alt`) for a matched track.
            let altPath = tv
                ? "/api/stream/v1/subtitles/alt/tv/\(tmdbId)/\(max(season, 1))/\(max(episode, 1))"
                : "/api/stream/v1/subtitles/alt/movie/\(tmdbId)"
            let (altStatus, altData) = await rawGet(baseURL + altPath, headers: baseHeaders)
            if altStatus == 200,
               let altJSON = try? JSONSerialization.jsonObject(with: altData) as? [String: Any],
               let altTracks = altJSON["tracks"] as? [[String: Any]] {
                tracks = altTracks
            }
        }
        let mapped: [CaptionTrack] = tracks.compactMap { track in
            guard let src = (track["src"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !src.isEmpty
            else { return nil }
            let url: String
            if src.lowercased().hasPrefix("http://") || src.lowercased().hasPrefix("https://") {
                url = src
            } else {
                let trimmed = src.hasPrefix("/") ? String(src.dropFirst()) : src
                url = "\(baseURL)/api/stream/\(trimmed)"
            }
            let language = (track["language"] as? String) ?? ""
            let display = (track["languageName"] as? String)
                ?? (track["label"] as? String)
                ?? language
            return CaptionTrack(
                url: url,
                language: language,
                languageName: display.isEmpty ? "Subtitle" : display,
                provider: VideoSource.vidnest
            )
        }
        let english = mapped.filter { $0.language.lowercased().hasPrefix("en") }
        let others = mapped.filter { !$0.language.lowercased().hasPrefix("en") }
        return Array((english + others).prefix(12))
    }

    private static func apiGet(
        _ url: String,
        pageURL: String,
        playPass: String
    ) async -> (Int, Data) {
        await rawGet(url, headers: [
            "User-Agent": userAgent,
            "Accept": "application/json",
            "Referer": pageURL,
            "x-player-key": playerKey,
            "x-play-pass": playPass,
        ])
    }

    private static func rawGet(_ url: String, headers: [String: String]) async -> (Int, Data) {
        guard let resolved = URL(string: url) else { return (0, Data()) }
        var request = URLRequest(url: resolved)
        for (key, value) in headers {
            request.setValue(value, forHTTPHeaderField: key)
        }
        request.timeoutInterval = 15
        guard let (data, response) = try? await URLSession.shared.data(for: request) else {
            return (0, Data())
        }
        return ((response as? HTTPURLResponse)?.statusCode ?? 0, data)
    }

    private static func httpGet(url: String, headers: [String: String]) async -> String? {
        let (status, data) = await rawGet(url, headers: headers)
        guard (200...299).contains(status) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    // MARK: - Decode

    private static func decryptLink(_ link: String) -> String? {
        var base64 = link
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        while base64.count % 4 != 0 { base64 += "=" }
        guard let blob = Data(base64Encoded: base64),
              blob.count > 28,
              let keyData = hexData(decryptKeyHex)
        else { return nil }
        do {
            let nonce = try AES.GCM.Nonce(data: blob.prefix(12))
            let sealed = try AES.GCM.SealedBox(
                nonce: nonce,
                ciphertext: blob.dropFirst(12).dropLast(16),
                tag: blob.suffix(16)
            )
            let plain = try AES.GCM.open(sealed, using: SymmetricKey(data: keyData))
            return String(data: plain, encoding: .utf8)
        } catch {
            return nil
        }
    }

    private static func hexData(_ hex: String) -> Data? {
        let chars = Array(hex)
        guard chars.count % 2 == 0 else { return nil }
        var data = Data(capacity: chars.count / 2)
        var index = 0
        while index < chars.count {
            let pair = String(chars[index...index + 1])
            guard let byte = UInt8(pair, radix: 16) else { return nil }
            data.append(byte)
            index += 2
        }
        return data
    }

    private static func dedupe(_ captions: [CaptionTrack]) -> [CaptionTrack] {
        var seen = Set<String>()
        return captions.filter { seen.insert($0.url).inserted }
    }

    private static func firstMatch(_ text: String, pattern: String) -> String? {
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]),
              let match = regex.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
              match.numberOfRanges > 1,
              let range = Range(match.range(at: 1), in: text)
        else { return nil }
        return String(text[range])
    }
}
