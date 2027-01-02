import Foundation

struct MediaItem: Identifiable, Hashable, Codable {
    var id: String
    var title: String
    var coverUrl: String?
    var type: Int
    var detailPath: String?
    var year: String?
    var imdbRating: Double?
    var season: Int?
    var episode: Int?
    var progressSeconds: Int?
    var durationSeconds: Int?

    var progressFraction: Double? {
        guard let progress = progressSeconds, let duration = durationSeconds, duration > 0 else { return nil }
        return min(max(Double(progress) / Double(duration), 0), 1)
    }

    var isContinueWatching: Bool {
        let progress = progressSeconds ?? 0
        let duration = durationSeconds ?? 0
        guard progress > 60 else { return false }
        if duration <= 0 { return true }
        return progress < duration - 90
    }
}

struct MediaSection: Identifiable, Hashable {
    var id: String { title + type }
    var title: String
    var type: String
    var items: [MediaItem]
}

struct SubjectDetail: Hashable {
    var subjectId: String
    var subjectType: Int
    var title: String
    var description: String
    var coverUrl: String?
    /// Wide still for detail hero (TMDB backdrop). Falls back to cover when nil.
    var backdropUrl: String?
    var releaseDate: String?
    var imdbRating: Double
    var genres: [String]
    var countryName: String?
    var duration: Int?
    var detailPath: String?
    var tmdbId: Int?
    var trailerUrl: String?
    var logoUrl: String?

    var year: String? {
        guard let releaseDate, releaseDate.count >= 4 else { return nil }
        return String(releaseDate.prefix(4))
    }

    var typeLabel: String {
        subjectType == 2 ? "Series" : "Movie"
    }

    var heroImageUrl: String? {
        let backdrop = backdropUrl?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !backdrop.isEmpty { return backdrop }
        return coverUrl
    }
}

struct CastMember: Identifiable, Hashable {
    var id: String
    var name: String
    var character: String
    var avatarUrl: String?
}

struct EpisodeInfo: Identifiable, Hashable {
    var id: Int { episode }
    var episode: Int
    var title: String?
    var description: String?
    var stillUrl: String?
    /// TMDB `air_date` (yyyy-MM-dd). Nil when unknown (e.g. MovieBox-only).
    var airDate: String?

    var displayTitle: String {
        let trimmed = title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return trimmed.isEmpty ? "Episode \(episode)" : trimmed
    }

    /// True when we know the episode airs in the future.
    var isUnreleased: Bool {
        guard let parsed = Self.parseDay(airDate) else { return false }
        return parsed > Calendar.current.startOfDay(for: Date())
    }

    var comingLabel: String? {
        guard isUnreleased else { return nil }
        if let parsed = Self.parseDay(airDate) {
            let formatter = DateFormatter()
            formatter.locale = .current
            formatter.setLocalizedDateFormatFromTemplate("MMMd")
            return "Coming \(formatter.string(from: parsed))"
        }
        return "Coming soon"
    }

    private static func parseDay(_ raw: String?) -> Date? {
        guard let raw, raw.count >= 10 else { return nil }
        let formatter = DateFormatter()
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "yyyy-MM-dd"
        return formatter.date(from: String(raw.prefix(10))).map {
            Calendar.current.startOfDay(for: $0)
        }
    }
}

struct SeasonInfo: Hashable {
    var season: Int
    var episodeCount: Int
    var episodes: [EpisodeInfo] = []

    func episodeInfo(_ number: Int) -> EpisodeInfo? {
        episodes.first { $0.episode == number }
    }
}

struct DetailResponse: Hashable {
    var subject: SubjectDetail?
    var cast: [CastMember]
    var seasons: [SeasonInfo]
}

struct VideoSource: Identifiable, Hashable {
    var id: String { url + provider + resolution }
    var url: String
    var downloadUrl: String?
    var resolution: String
    var size: Int64
    var isM3U8: Bool
    var headers: [String: String]
    var provider: String
    var format: String?
    var codecName: String? = nil

    static let vixsrc = "vixsrc"
    static let shegu = "shegu"
    static let moviebox = "moviebox"
    static let vidnest = "vidnest"

    /// Short provider badge shown in source and subtitle pickers.
    static func providerTag(_ provider: String) -> String? {
        switch provider.lowercased() {
        case vixsrc: return "VX"
        case shegu: return "CJ"
        case moviebox: return "MB"
        case vidnest: return "VN"
        default:
            let trimmed = provider.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? nil : trimmed.uppercased()
        }
    }

    var qualityLabel: String {
        let res = qualityDisplayName
        switch provider {
        case Self.vixsrc: return "\(res) · VX"
        case Self.shegu: return "\(res) · CJ"
        case Self.moviebox: return "\(res) · MB"
        case Self.vidnest: return "\(res) · VN"
        default: return res
        }
    }

    /// Human-facing resolution: 2160+ → `4K`, auto → `Auto`, else `1080p`.
    var qualityDisplayName: String {
        let lower = resolution.lowercased()
        if lower == "auto" { return "Auto" }
        if lower.contains("4k") || lower.contains("uhd") { return "4K" }
        if let height = qualityHeight {
            if height >= 2160 { return "4K" }
            return "\(height)p"
        }
        let trimmed = resolution.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? "Auto" : trimmed
    }

    var sizeLabel: String? {
        Self.formatBytes(size)
    }

    var qualityHeight: Int? {
        let lower = resolution.lowercased()
        if lower == "auto" { return nil }
        if lower.contains("4k") || lower.contains("uhd") { return 2160 }
        return Int(resolution.filter(\.isNumber))
    }

    /// Lookr reports H264/H265. AVPlayer plays AVC reliably; HEVC MP4 is hit-or-miss.
    var codecKind: VideoCodecKind {
        VideoCodecKind.parse(codecName ?? format)
    }

    static func formatBytes(_ bytes: Int64) -> String? {
        guard bytes > 0 else { return nil }
        let mb = Double(bytes) / 1_048_576
        if mb >= 1024 {
            return String(format: "%.2f GB", mb / 1024)
        }
        return String(format: "%.1f MB", mb)
    }

    static func parseResolution(_ value: Any?) -> String {
        guard let value, !(value is NSNull) else { return "720" }
        if let number = value as? NSNumber {
            let height = number.intValue
            return height > 0 ? String(height) : "720"
        }
        if let text = value as? String {
            let digits = text.filter(\.isNumber)
            if let height = Int(digits), height > 0 { return String(height) }
            let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? "720" : trimmed.replacingOccurrences(of: "p", with: "", options: .caseInsensitive)
        }
        return "720"
    }

    static func parseSize(_ value: Any?) -> Int64 {
        guard let value, !(value is NSNull) else { return 0 }
        if let number = value as? NSNumber { return number.int64Value }
        if let text = value as? String {
            let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
            if let asInt = Int64(trimmed) { return asInt }
            if let asDouble = Double(trimmed) { return Int64(asDouble) }
        }
        return 0
    }
}

enum VideoCodecKind {
    case avc
    case hevc
    case av1
    case vp9
    case unknown

    static func parse(_ raw: String?) -> VideoCodecKind {
        let value = (raw ?? "").lowercased()
        if value.contains("av1") { return .av1 }
        if value.contains("vp9") || value.contains("vp09") { return .vp9 }
        if value.contains("265") || value.contains("hevc") || value.contains("hvc") || value.contains("hev1") {
            return .hevc
        }
        if value.contains("264") || value.contains("avc") { return .avc }
        return .unknown
    }
}

struct CaptionTrack: Identifiable, Hashable {
    var id: String { url }
    var url: String
    var language: String
    var languageName: String
    var provider: String
}

struct StreamAudioTrack: Identifiable, Hashable {
    var id: String { language + languageName }
    var language: String
    var languageName: String
    var isDefault: Bool
    var provider: String
}

struct MediaFiles {
    var sources: [VideoSource]
    var captions: [CaptionTrack]
    var audioTracks: [StreamAudioTrack]
    var title: String?
    var poster: String?

    var sortedSources: [VideoSource] {
        sources.sorted { a, b in
            let ha = a.qualityHeight ?? (a.resolution.lowercased() == "auto" ? 10_000 : 0)
            let hb = b.qualityHeight ?? (b.resolution.lowercased() == "auto" ? 10_000 : 0)
            if ha != hb { return ha > hb }
            return a.size > b.size
        }
    }

    var offlineDownloadSources: [VideoSource] {
        sources.filter { !$0.isM3U8 && !VideoSource.looksLikeHLS($0.downloadUrl ?? $0.url) }
            .sorted { ($0.qualityHeight ?? 0) > ($1.qualityHeight ?? 0) }
    }

    func hasProvider(_ provider: String) -> Bool {
        sources.contains { $0.provider.caseInsensitiveCompare(provider) == .orderedSame }
    }
}

extension VideoSource {
    static func looksLikeHLS(_ url: String) -> Bool {
        let lower = url.lowercased()
        return lower.contains(".m3u8") || lower.contains("mpegurl")
    }

    var preferredOfflineURL: String? {
        for candidate in [downloadUrl, url].compactMap({ $0 }) where !candidate.isEmpty {
            if !Self.looksLikeHLS(candidate) && !isM3U8 { return candidate }
            if !Self.looksLikeHLS(candidate) { return candidate }
        }
        return nil
    }
}

struct OfflineSubtitle: Identifiable, Hashable, Codable {
    var id: String { fileName }
    var fileName: String
    var language: String
    var languageName: String
}

struct DownloadItem: Identifiable, Hashable, Codable {
    var id: String
    var contentId: String
    var title: String
    var posterUrl: String?
    var detailPath: String?
    var season: Int
    var episode: Int
    var resolution: String?
    var fileName: String
    var subjectType: Int
    var addedAt: TimeInterval
    var status: DownloadStatus
    var progress: Double
    var localPath: String?
    var errorMessage: String?
    var totalBytes: Int64?
    /// Source URL used to start / restart the download.
    var remoteUrl: String?
    var requestHeaders: [String: String]?
    var subtitles: [OfflineSubtitle] = []
    var playbackProgressSeconds: Int = 0
    var playbackDurationSeconds: Int = 0
    var pendingProgressSync: Bool = false

    var displayTitle: String {
        if season > 0 {
            return "\(title) S\(season)E\(episode)"
        }
        return title
    }

    var sizeLabel: String? {
        VideoSource.formatBytes(totalBytes ?? 0)
    }

    var isSeriesEpisode: Bool { season > 0 }

    var episodeLabel: String {
        guard season > 0 else { return title }
        return String(format: "S%02d E%d", season, episode)
    }
}

enum DownloadStatus: String, Codable {
    case pending, running, paused, success, failed
}

struct AiRecommendation: Identifiable, Hashable {
    var id: String { title + reason }
    var title: String
    var reason: String
}

struct AiChatResult {
    var reply: String?
    var recommendations: [AiRecommendation]
    var unlocked: Bool
}

struct LiveMatch: Identifiable, Hashable, Codable {
    var id: String
    var name: String
    var time: String
    var startTime: String
    var league: String
    var logo: String
    var link: String
    var referrer: String
    var origin: String
    var userAgent: String
    var cookie: String

    var streamHeaders: [String: String] {
        var headers: [String: String] = [:]
        if !referrer.isEmpty { headers["Referer"] = referrer }
        if !origin.isEmpty { headers["Origin"] = origin }
        headers["User-Agent"] = userAgent.isEmpty ? AppConfig.iosUserAgent : userAgent
        if !cookie.isEmpty { headers["Cookie"] = cookie }
        return headers
    }
}

struct RemoteAppConfig: Hashable {
    var enableLiveSports = true
    var enableDownloading = true
    var cdnOrigin: String?
    var cdnReferer: String?
    var isMaintenance = false
}

enum StreamTmdbIds {
    static func parse(_ subjectId: String?) -> Int? {
        guard let trimmed = subjectId?.trimmingCharacters(in: .whitespacesAndNewlines),
              trimmed.lowercased().hasPrefix("tmdb:")
        else { return nil }
        let parts = trimmed.split(separator: ":")
        // tmdb:123 | tmdb:tv:123 | tmdb:movie:123
        if parts.count >= 3, let id = Int(parts[2]) { return id }
        if parts.count == 2, let id = Int(parts[1]) { return id }
        return nil
    }

    static func isTV(_ subjectId: String?) -> Bool? {
        guard let trimmed = subjectId?.trimmingCharacters(in: .whitespacesAndNewlines)
        else { return nil }
        let parts = trimmed.lowercased().split(separator: ":")
        guard parts.count >= 3, parts[0] == "tmdb" else { return nil }
        if parts[1] == "tv" { return true }
        if parts[1] == "movie" { return false }
        return nil
    }
}

enum JSONValue {
    static func string(_ json: [String: Any], _ key: String) -> String? {
        guard let value = json[key], !(value is NSNull) else { return nil }
        if let text = value as? String {
            return text.isEmpty ? nil : text
        }
        if let number = value as? NSNumber {
            return number.stringValue
        }
        let text = String(describing: value)
        return text.isEmpty || text == "<null>" ? nil : text
    }

    static func int(_ json: [String: Any], _ key: String) -> Int? {
        if let number = json[key] as? NSNumber { return number.intValue }
        if let text = json[key] as? String { return Int(text) }
        return nil
    }

    static func double(_ json: [String: Any], _ key: String) -> Double? {
        if let number = json[key] as? NSNumber { return number.doubleValue }
        if let text = json[key] as? String { return Double(text) }
        return nil
    }
}
