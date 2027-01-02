import AVFoundation
import SwiftUI

struct WatchView: View {
    let subjectId: String
    let detailPath: String
    let title: String
    let season: Int
    let episode: Int
    let poster: String
    let mediaType: Int
    var restart: Bool = false

    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var appState: AppState
    @StateObject private var playerModel = NetflixPlayerModel()
    @State private var files: MediaFiles?
    @State private var selected: VideoSource?
    @State private var error: String?
    @State private var loading = true
    @State private var ready = false
    @State private var lastSyncedProgress = 0
    @State private var seasons: [SeasonInfo] = []
    @State private var loadTask: Task<Void, Never>?
    /// Catalog runtime in minutes (TMDB movie runtime / TV episode_run_time).
    @State private var expectedRuntimeMinutes: Int?
    @State private var showWrongStreamAlert = false
    @State private var openQualityPicker = false
    @State private var wrongStreamPromptHandled = false

    private var isShow: Bool { mediaType == 2 || season > 0 }

    private var maxEpisode: Int {
        seasons.first(where: { $0.season == season })?.episodeCount
            ?? seasons.first(where: { $0.season == season })?.episodes.map(\.episode).max()
            ?? 0
    }

    private var canGoPrevious: Bool { isShow && episode > 1 }
    private var canGoNext: Bool {
        guard isShow else { return false }
        if maxEpisode > 0 { return episode < maxEpisode }
        return true
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if loading {
                ProgressView().tint(.white)
            } else if let error {
                VStack(spacing: 16) {
                    Text(error).foregroundStyle(.white).multilineTextAlignment(.center)
                    if canGoPrevious {
                        Button("Previous episode") {
                            jumpTo(season: season, episode: episode - 1)
                        }
                        .foregroundStyle(MovieMaxTheme.cyan)
                    }
                    Button("Close") { close() }.foregroundStyle(.white.opacity(0.85))
                }
                .padding()
            } else if ready {
                NetflixPlayerView(
                    model: playerModel,
                    title: title,
                    subtitle: isShow ? "Season \(season) · Episode \(episode)" : selected?.qualityLabel,
                    sources: playbackSources,
                    selected: selected,
                    onSelectSource: { source in
                        let resume = playerModel.position
                        selected = source
                        playerModel.isBuffering = true
                        playerModel.controlsVisible = true
                        Task { @MainActor in
                            await Task.yield()
                            play(source, resumeAt: resume > 5 ? resume : nil)
                        }
                    },
                    onClose: close,
                    canGoPreviousEpisode: canGoPrevious,
                    canGoNextEpisode: canGoNext,
                    onPreviousEpisode: { jumpTo(season: season, episode: episode - 1) },
                    onNextEpisode: { jumpTo(season: season, episode: episode + 1) },
                    seasons: seasons,
                    currentSeason: season,
                    currentEpisode: episode,
                    onSelectEpisode: { nextSeason, nextEpisode in
                        jumpTo(season: nextSeason, episode: nextEpisode)
                    },
                    openQualityPicker: $openQualityPicker
                )
            }

            #if !targetEnvironment(macCatalyst)
            if loading || error != nil {
                VStack {
                    HStack {
                        Button(action: close) {
                            Image(systemName: "chevron.down")
                                .font(.title2.weight(.semibold))
                                .foregroundStyle(.white)
                                .frame(width: 44, height: 44)
                                .background(.white.opacity(0.12))
                                .clipShape(Circle())
                        }
                        .accessibilityLabel("Close")
                        Spacer()
                    }
                    .padding(.horizontal, 20)
                    .padding(.top, 12)
                    Spacer()
                }
            }
            #endif
        }
        .navigationBarBackButtonHidden(true)
        .toolbar(.hidden, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        .statusBarHidden(true)
        .task {
            OrientationLock.lockLandscape()
            // Never auto-switch quality/source — MovieBox CDN flaps would loop forever.
            playerModel.onItemFailed = { [weak playerModel] _ in
                Task { @MainActor in
                    playerModel?.isBuffering = false
                    playerModel?.controlsVisible = true
                }
            }
            playerModel.onPlaybackEnded = {
                if canGoNext { jumpTo(season: season, episode: episode + 1) }
            }
            loadTask = Task { await load() }
            await loadTask?.value
        }
        .onChange(of: playerModel.position) { _, _ in
            Task { await maybeSyncProgress(force: false) }
        }
        .onChange(of: playerModel.duration) { _, duration in
            evaluateWrongStream(streamSeconds: duration)
        }
        .onChange(of: files?.sources.count) { _, _ in
            evaluateWrongStream(streamSeconds: playerModel.duration)
        }
        .alert("Stream length looks off", isPresented: $showWrongStreamAlert) {
            Button("Keep watching", role: .cancel) {
                wrongStreamPromptHandled = true
            }
            Button("Change source") {
                wrongStreamPromptHandled = true
                openQualityPicker = true
            }
        } message: {
            Text("This stream’s length doesn’t match the title. It may be the wrong video — you can pick another source.")
        }
        .onDisappear {
            loadTask?.cancel()
            Task { await maybeSyncProgress(force: true) }
            playerModel.teardown()
            // Episode next/prev remounts WatchView in place — don't unlock or iOS
            // flashes portrait between the old and new player.
            if case .watch = appState.path.last {
                return
            }
            OrientationLock.unlockAll()
        }
    }

    /// Picker order: provider groups (CJ → VX → MB), then resolution high → low.
    private var playbackSources: [VideoSource] {
        arrangeForPicker(files?.sources ?? [])
    }

    private func arrangeForPicker(_ sources: [VideoSource]) -> [VideoSource] {
        sources.sorted { a, b in
            let pa = providerRank(a.provider)
            let pb = providerRank(b.provider)
            if pa != pb { return pa < pb }
            let ha = pickerHeight(a)
            let hb = pickerHeight(b)
            if ha != hb { return ha > hb }
            return a.size > b.size
        }
    }

    private func providerRank(_ provider: String) -> Int {
        switch provider {
        case VideoSource.shegu: return 0
        case VideoSource.vixsrc: return 1
        case VideoSource.vidnest: return 2
        case VideoSource.moviebox: return 3
        default: return 9
        }
    }

    private func pickerHeight(_ source: VideoSource) -> Int {
        if source.resolution.lowercased() == "auto" { return 10_000 }
        return source.qualityHeight ?? 0
    }

    /// Prefer CJ, then VX; honor Data Saver / default quality cap from Settings.
    private func score(_ source: VideoSource) -> Int {
        var value = 0
        switch source.provider {
        case VideoSource.shegu: value += 1_000
        case VideoSource.vixsrc: value += 900
        case VideoSource.vidnest: value += 800
        case VideoSource.moviebox: value += 200
        default: value += 100
        }
        let isHLS = source.isM3U8 || VideoSource.looksLikeHLS(source.url)
        if source.provider == VideoSource.moviebox {
            value += isHLS ? 40 : 280
            switch source.codecKind {
            case .avc: value += 80
            case .hevc: value -= 20
            case .av1, .vp9: value -= 180
            case .unknown: break
            }
        } else if isHLS {
            value += 300
        }
        let height = source.qualityHeight ?? 720
        let maxHeight = PlaybackSettingsStore.shared.qualityMode.maxHeight
        if let maxHeight, height > maxHeight {
            value -= 5_000
        }
        if (720...1080).contains(height) {
            value += 140
        } else if height > 0 && height < 720 {
            value += 80
        } else if height > 1080 {
            value += source.provider == VideoSource.moviebox ? -40 : 40
        }
        // Prefer exact cap rung when Data Saver / Low Data is on.
        if let maxHeight, height == maxHeight {
            value += 60
        }
        return value
    }

    private func preferredSource(from sources: [VideoSource]) -> VideoSource? {
        let maxHeight = PlaybackSettingsStore.shared.qualityMode.maxHeight
        let capped: [VideoSource]
        if let maxHeight {
            let under = sources.filter { source in
                if source.resolution.lowercased() == "auto" { return true }
                guard let height = source.qualityHeight else { return true }
                return height <= maxHeight
            }
            capped = under.isEmpty ? sources : under
        } else {
            capped = sources
        }
        return capped.max(by: { score($0) < score($1) })
    }

    private func close() {
        loadTask?.cancel()
        Task { await maybeSyncProgress(force: true) }
        playerModel.teardown()
        OrientationLock.unlockAll()
        dismiss()
    }

    private func jumpTo(season nextSeason: Int, episode nextEpisode: Int) {
        guard nextSeason > 0, nextEpisode > 0 else { return }
        if nextSeason == season, nextEpisode == episode { return }
        loadTask?.cancel()
        Task { await maybeSyncProgress(force: true) }
        // Keep landscape locked across the remount so UIKit never snaps to portrait.
        OrientationLock.lockLandscape()
        let route = AppState.Route.watch(
            subjectId: subjectId,
            detailPath: detailPath,
            title: title,
            season: nextSeason,
            episode: nextEpisode,
            poster: poster,
            mediaType: 2,
            restart: true
        )
        if appState.path.isEmpty {
            appState.path.append(route)
        } else {
            appState.path[appState.path.count - 1] = route
        }
    }

    private func load() async {
        loading = true
        async let detailTask: DetailResponse? = {
            try? await ContentRepository().detail(
                detailPath: detailPath,
                subjectId: subjectId,
                mediaType: mediaType
            )
        }()
        do {
            let loaded = try await WatchRepository().getMediaFiles(
                subjectId: subjectId,
                detailPath: detailPath,
                season: season,
                episode: episode,
                tmdbId: StreamTmdbIds.parse(subjectId),
                tv: isShow
            )
            guard !Task.isCancelled else { return }
            files = loaded
            let pick = preferredSource(from: playbackSources) ?? loaded?.sortedSources.first
            selected = pick
            if let pick {
                play(pick)
                ready = true
                loading = false
                playerModel.configureCaptions(
                    loaded?.captions ?? [],
                    autoSelectEnglish: true,
                    activeProvider: pick.provider
                )
                await resumeIfNeeded()
                await maybeSyncProgress(force: true)
            } else {
                error = unavailableMessage
                loading = false
            }
            if let detail = await detailTask {
                guard !Task.isCancelled else { return }
                seasons = detail.seasons
                if let minutes = detail.subject?.duration, minutes > 0 {
                    expectedRuntimeMinutes = minutes
                    evaluateWrongStream(streamSeconds: playerModel.duration)
                }
            }
            if let loaded, !(loaded.sources.isEmpty) {
                Task {
                    let extras = await WatchRepository().fetchAlternateSources(
                        subjectId: subjectId,
                        detailPath: detailPath,
                        season: season,
                        episode: episode,
                        tmdbId: StreamTmdbIds.parse(subjectId),
                        tv: isShow,
                        existing: loaded
                    )
                    guard !Task.isCancelled else { return }
                    files = extras
                    playerModel.configureCaptions(
                        extras.captions,
                        autoSelectEnglish: playerModel.selectedSubtitle == "Off",
                        activeProvider: selected?.provider
                    )
                }
            }
        } catch APIError.http(let code, _) where code >= 500 {
            guard !Task.isCancelled else { return }
            error = unavailableMessage
            loading = false
        } catch {
            guard !Task.isCancelled else { return }
            // Hide Cloudflare/JSON dumps from stream gateways.
            let raw = error.localizedDescription
            if raw.contains("502") || raw.contains("Bad gateway") || raw.contains("cloudflare") {
                self.error = unavailableMessage
            } else {
                self.error = raw
            }
            loading = false
        }
    }

    private var unavailableMessage: String {
        isShow ? "This episode isn’t available yet." : "No streams available right now."
    }

    /// Coarse gate: stream duration vs catalog runtime. Same-length wrong titles still slip through.
    private func evaluateWrongStream(streamSeconds: Double) {
        guard !wrongStreamPromptHandled, !showWrongStreamAlert else { return }
        guard let expectedMinutes = expectedRuntimeMinutes, expectedMinutes >= 20 else { return }
        guard streamSeconds.isFinite, streamSeconds >= 120 else { return }
        guard hasAlternateProviders else { return }

        let expectedSeconds = Double(expectedMinutes) * 60
        let delta = abs(streamSeconds - expectedSeconds)
        let ratio = delta / expectedSeconds
        // Need both relative and absolute gap so small catalog drift doesn't nag.
        guard ratio >= 0.25, delta >= 12 * 60 else { return }

        showWrongStreamAlert = true
    }

    private var hasAlternateProviders: Bool {
        guard let current = selected?.provider else { return playbackSources.count > 1 }
        return playbackSources.contains { $0.provider != current }
    }

    private func play(_ source: VideoSource, resumeAt: Double? = nil) {
        PlaybackAudio.activate()
        guard let url = URL(string: source.url) else {
            error = "Invalid stream URL"
            return
        }
        let isHLS = source.isM3U8 || VideoSource.looksLikeHLS(source.url)
        let isMovieBoxProgressive = source.provider == VideoSource.moviebox && !isHLS
        let item: AVPlayerItem
        if isMovieBoxProgressive {
            // Stream + rewrite hev1→hvc1 (Apple HEVC tag). Then a passthrough
            // videoComposition forces AVPlayer to actually draw the frames.
            item = HeaderAwarePlayerItem.make(url: url, headers: source.headers)
        } else {
            var options: [String: Any] = [:]
            if !source.headers.isEmpty {
                options["AVURLAssetHTTPHeaderFieldsKey"] = source.headers
            }
            item = AVPlayerItem(asset: AVURLAsset(url: url, options: options))
        }
        item.preferredForwardBufferDuration = 3
        if isHLS {
            applyHlsQualityLock(to: item, source: source)
        }
        playerModel.replace(
            with: item,
            resumeAt: resumeAt,
            startImmediately: isHLS,
            passthroughComposition: isMovieBoxProgressive,
            activeProvider: source.provider
        )
    }

    /// Lock ABR to the picker rung (or Settings data-saver cap for Auto).
    private func applyHlsQualityLock(to item: AVPlayerItem, source: VideoSource) {
        let isAuto = source.resolution.lowercased() == "auto"
        if isAuto {
            if let maxHeight = PlaybackSettingsStore.shared.qualityMode.maxHeight {
                item.preferredMaximumResolution = CGSize(width: 4096, height: CGFloat(maxHeight))
                item.preferredPeakBitRate = Double(
                    maxHeight >= 1080 ? 6_000_000 : maxHeight >= 720 ? 3_000_000 : 1_200_000
                )
            }
            return
        }
        guard let height = source.qualityHeight, height > 0 else { return }
        // Cap at the selected height so ABR cannot jump above the picker choice.
        item.preferredMaximumResolution = CGSize(width: 4096, height: CGFloat(height))
        if source.size > 0 {
            // Soft ceiling at the STREAM-INF bandwidth for that rung.
            item.preferredPeakBitRate = Double(source.size)
        } else {
            item.preferredPeakBitRate = Double(
                height >= 2160 ? 16_000_000
                    : height >= 1080 ? 6_000_000
                    : height >= 720 ? 3_000_000
                    : 1_200_000
            )
        }
    }

    private func resumeIfNeeded() async {
        guard !restart else { return }
        if let history = await LibraryRepository().latestHistory(mediaId: subjectId),
           let progress = history.progressSeconds,
           progress > 30,
           (history.season ?? 0) == season,
           (history.episode ?? 0) == episode {
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled else { return }
            playerModel.seek(to: Double(progress), exact: true)
        }
    }

    private func maybeSyncProgress(force: Bool) async {
        let progress = Int(playerModel.position.rounded())
        let duration = Int(playerModel.duration.rounded())
        guard progress > 0 else { return }
        if !force && abs(progress - lastSyncedProgress) < 20 { return }
        lastSyncedProgress = progress
        let item = MediaItem(
            id: subjectId,
            title: title,
            coverUrl: poster.isEmpty ? nil : poster,
            type: mediaType == 0 ? (season > 0 ? 2 : 1) : mediaType,
            detailPath: detailPath,
            progressSeconds: progress,
            durationSeconds: duration
        )
        _ = await LibraryRepository().upsertWatchHistory(
            item: item,
            season: season,
            episode: episode,
            progressSeconds: progress,
            durationSeconds: duration
        )
    }
}
