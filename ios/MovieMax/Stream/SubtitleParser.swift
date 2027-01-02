import Foundation

struct SubtitleCue: Hashable {
    var start: Double
    var end: Double
    var text: String
}

struct SubtitleEdges: Hashable {
    var firstSeconds: Double
    var lastSeconds: Double
}

enum SubtitleParser {
    static func parse(_ raw: String) -> [SubtitleCue] {
        // OpenSubtitles / Shegu often ship CRLF SRT. Normalize before block splits.
        let trimmed = raw
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }

        // Old heuristic treated any SRT with "." in dialogue as WebVTT, then failed to
        // split CRLF blocks and collapsed the whole file into one ~1s cue.
        if trimmed.lowercased().hasPrefix("webvtt") {
            let vtt = parseVTT(trimmed)
            if !vtt.isEmpty { return vtt }
        }
        let srt = parseSRT(trimmed)
        if !srt.isEmpty { return srt }
        return parseVTT(trimmed)
    }

    /// First / last dialogue times from parsed cues (for Skip Intro / Play Next).
    static func edges(from cues: [SubtitleCue]) -> SubtitleEdges? {
        guard cues.count >= 2,
              let first = cues.first,
              let last = cues.last
        else { return nil }
        return SubtitleEdges(firstSeconds: first.start, lastSeconds: last.end)
    }

    static func edges(fromText raw: String) -> SubtitleEdges? {
        edges(from: parse(raw))
    }

    private static func parseVTT(_ text: String) -> [SubtitleCue] {
        var cues: [SubtitleCue] = []
        let blocks = text.components(separatedBy: "\n\n")
        for block in blocks {
            let lines = block.components(separatedBy: .newlines)
                .map { $0.trimmingCharacters(in: .whitespaces) }
                .filter { !$0.isEmpty && !$0.hasPrefix("WEBVTT") && !$0.hasPrefix("NOTE") && !$0.hasPrefix("STYLE") }
            guard let timingIndex = lines.firstIndex(where: { $0.contains("-->") }) else { continue }
            let timing = lines[timingIndex]
            let parts = timing.components(separatedBy: "-->")
            guard parts.count >= 2,
                  let start = parseTimestamp(parts[0]),
                  let end = parseTimestamp(parts[1].split(separator: " ").first.map(String.init) ?? parts[1])
            else { continue }
            // Stop cue body at the next timing line if a malformed block glues cues together.
            let bodyLines = lines.suffix(from: timingIndex + 1).prefix(while: { !$0.contains("-->") })
            let cleaned = stripTags(bodyLines.joined(separator: "\n"))
            if !cleaned.isEmpty {
                cues.append(SubtitleCue(start: start, end: end, text: cleaned))
            }
        }
        return cues
    }

    private static func parseSRT(_ text: String) -> [SubtitleCue] {
        var cues: [SubtitleCue] = []
        let blocks = text.components(separatedBy: "\n\n")
        for block in blocks {
            let lines = block.components(separatedBy: .newlines)
                .map { $0.trimmingCharacters(in: .whitespaces) }
                .filter { !$0.isEmpty }
            guard let timingIndex = lines.firstIndex(where: { $0.contains("-->") }) else { continue }
            let timing = lines[timingIndex].replacingOccurrences(of: ",", with: ".")
            let parts = timing.components(separatedBy: "-->")
            guard parts.count >= 2,
                  let start = parseTimestamp(parts[0]),
                  let end = parseTimestamp(parts[1])
            else { continue }
            let body = lines.suffix(from: timingIndex + 1).joined(separator: "\n")
            let cleaned = stripTags(body)
            if !cleaned.isEmpty {
                cues.append(SubtitleCue(start: start, end: end, text: cleaned))
            }
        }
        return cues
    }

    private static func parseTimestamp(_ raw: String) -> Double? {
        let cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: ",", with: ".")
        let parts = cleaned.split(separator: ":").map(String.init)
        guard parts.count >= 2 else { return nil }
        let hours: Double
        let minutes: Double
        let secondsPart: String
        if parts.count >= 3 {
            hours = Double(parts[0]) ?? 0
            minutes = Double(parts[1]) ?? 0
            secondsPart = parts[2]
        } else {
            hours = 0
            minutes = Double(parts[0]) ?? 0
            secondsPart = parts[1]
        }
        guard let seconds = Double(secondsPart.split(separator: " ").first.map(String.init) ?? secondsPart) else {
            return nil
        }
        return hours * 3600 + minutes * 60 + seconds
    }

    private static func stripTags(_ text: String) -> String {
        text.replacingOccurrences(of: #"<[^>]+>"#, with: "", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

enum CaptionPicker {
    /// Prefer English captions from the currently playing provider so timing matches
    /// the selected video. Cross-provider captions remain selectable but are never
    /// auto-selected while a matched-provider English track exists.
    static func preferredEnglish(
        from captions: [CaptionTrack],
        preferredProvider: String? = nil
    ) -> CaptionTrack? {
        let english = captions.filter { isEnglish($0) }
        guard !english.isEmpty else { return nil }
        let nonForced = english.filter { !$0.languageName.lowercased().contains("forced") }
        let candidates = nonForced.isEmpty ? english : nonForced
        let provider = preferredProvider?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !provider.isEmpty {
            let matched = candidates.filter { $0.provider.caseInsensitiveCompare(provider) == .orderedSame }
            if let exact = matched.first(where: { isExternalSubtitleFile($0) }) ?? matched.first {
                return exact
            }
        }
        return candidates.first
    }

    /// Same-provider English only — used for automatic selection.
    static func matchedEnglish(
        from captions: [CaptionTrack],
        provider: String
    ) -> CaptionTrack? {
        let trimmed = provider.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        let matched = captions.filter {
            isEnglish($0) && $0.provider.caseInsensitiveCompare(trimmed) == .orderedSame
        }
        let nonForced = matched.filter { !$0.languageName.lowercased().contains("forced") }
        return nonForced.first ?? matched.first
    }

    static func isExternalSubtitleFile(_ caption: CaptionTrack) -> Bool {
        let url = caption.url.lowercased()
        if url.hasPrefix("file:") { return true }
        if url.contains(".m3u8") || url.contains("mpegurl") { return false }
        if caption.provider.caseInsensitiveCompare(VideoSource.vixsrc) == .orderedSame { return false }
        return true
    }

    static func isEnglish(_ caption: CaptionTrack) -> Bool {
        isEnglishLabel(caption.language) || isEnglishLabel(caption.languageName)
    }

    static func isEnglishLabel(_ raw: String) -> Bool {
        let value = raw.lowercased().trimmingCharacters(in: .whitespacesAndNewlines)
        if value.isEmpty || value == "off" { return false }
        if value.hasPrefix("en") { return true }
        if value.contains("english") { return true }
        return false
    }

    static func label(for caption: CaptionTrack) -> String {
        let name = caption.languageName.trimmingCharacters(in: .whitespacesAndNewlines)
        let base: String
        if !name.isEmpty {
            base = name
        } else {
            let lan = caption.language.trimmingCharacters(in: .whitespacesAndNewlines)
            base = lan.isEmpty ? "Subtitle" : lan.uppercased()
        }
        if let tag = VideoSource.providerTag(caption.provider) {
            return "\(base) · \(tag)"
        }
        return base
    }

    /// Provider tag parsed from a picker label like `English · CJ` (if present).
    static func providerTag(in label: String) -> String? {
        guard let separator = label.range(of: " · ", options: .backwards) else { return nil }
        let tag = label[separator.upperBound...].trimmingCharacters(in: .whitespacesAndNewlines)
        return tag.isEmpty ? nil : String(tag)
    }

    /// Map a previous picker label onto a new caption list (VX "English" → CJ "English (123)").
    static func rematchLabel(
        _ previous: String,
        in captions: [CaptionTrack],
        labels: [String: CaptionTrack],
        preferredProvider: String? = nil
    ) -> String? {
        if previous == "Off" { return nil }
        if labels[previous] != nil { return previous }
        if let byURL = labels.first(where: { $0.key.caseInsensitiveCompare(previous) == .orderedSame })?.key {
            return byURL
        }
        if isEnglishLabel(previous),
           let english = preferredEnglish(from: captions, preferredProvider: preferredProvider) {
            return labels.first(where: { $0.value.url == english.url })?.key
                ?? Self.label(for: english)
        }
        let needle = previous.lowercased()
        let langHint = needle.split(whereSeparator: { $0 == " " || $0 == "(" || $0 == "-" }).first.map(String.init) ?? needle
        if let match = captions.first(where: {
            let lan = $0.language.lowercased()
            let name = $0.languageName.lowercased()
            return (!langHint.isEmpty && (lan.hasPrefix(langHint) || name.hasPrefix(langHint) || name.contains(langHint)))
        }) {
            return labels.first(where: { $0.value.url == match.url })?.key ?? Self.label(for: match)
        }
        return nil
    }
}