import AVFoundation
import AVKit
import Combine
import CoreMedia
import SwiftUI
import UIKit
#if targetEnvironment(macCatalyst)
import Darwin

// AppKit is not exposed to Mac Catalyst at compile time, so call the few
// window methods through the Objective-C runtime.
private let mmObjcMsgSend: UnsafeMutableRawPointer? = {
    guard let handle = dlopen(nil, RTLD_LAZY) else { return nil }
    return dlsym(handle, "objc_msgSend")
}()

private let mmMsgSendObject: @convention(c) (AnyObject, Selector) -> AnyObject? = {
    guard let pointer = mmObjcMsgSend else { fatalError("objc_msgSend unavailable") }
    return unsafeBitCast(pointer, to: (@convention(c) (AnyObject, Selector) -> AnyObject?).self)
}()

private let mmMsgSendBool: @convention(c) (AnyObject, Selector) -> Bool = {
    guard let pointer = mmObjcMsgSend else { fatalError("objc_msgSend unavailable") }
    return unsafeBitCast(pointer, to: (@convention(c) (AnyObject, Selector) -> Bool).self)
}()

private let mmMsgSendUInt: @convention(c) (AnyObject, Selector) -> UInt = {
    guard let pointer = mmObjcMsgSend else { fatalError("objc_msgSend unavailable") }
    return unsafeBitCast(pointer, to: (@convention(c) (AnyObject, Selector) -> UInt).self)
}()

private let mmMsgSendInt: @convention(c) (AnyObject, Selector) -> Int = {
    guard let pointer = mmObjcMsgSend else { fatalError("objc_msgSend unavailable") }
    return unsafeBitCast(pointer, to: (@convention(c) (AnyObject, Selector) -> Int).self)
}()

private let mmMsgSendVoidObject: @convention(c) (AnyObject, Selector, AnyObject?) -> Void = {
    guard let pointer = mmObjcMsgSend else { fatalError("objc_msgSend unavailable") }
    return unsafeBitCast(pointer, to: (@convention(c) (AnyObject, Selector, AnyObject?) -> Void).self)
}()

private let mmMsgSendVoidInt: @convention(c) (AnyObject, Selector, Int) -> Void = {
    guard let pointer = mmObjcMsgSend else { fatalError("objc_msgSend unavailable") }
    return unsafeBitCast(pointer, to: (@convention(c) (AnyObject, Selector, Int) -> Void).self)
}()

private let mmMsgSendVoidUInt: @convention(c) (AnyObject, Selector, UInt) -> Void = {
    guard let pointer = mmObjcMsgSend else { fatalError("objc_msgSend unavailable") }
    return unsafeBitCast(pointer, to: (@convention(c) (AnyObject, Selector, UInt) -> Void).self)
}()

private let mmMsgSendVoidBool: @convention(c) (AnyObject, Selector, Bool) -> Void = {
    guard let pointer = mmObjcMsgSend else { fatalError("objc_msgSend unavailable") }
    return unsafeBitCast(pointer, to: (@convention(c) (AnyObject, Selector, Bool) -> Void).self)
}()

enum MacPlayerWindow {
    static let didEnterFullScreen = Notification.Name("NSWindowDidEnterFullScreenNotification")
    static let didExitFullScreen = Notification.Name("NSWindowDidExitFullScreenNotification")

    private static let fullScreenMask: UInt = 1 << 14
    private static let fullSizeContentViewMask: UInt = 1 << 15

    private static var playerChromeHidden = false
    private static var savedStyleMask: UInt = 0
    private static var savedTitleVisibility: Int = 0
    private static var savedTitlebarTransparent = false
    private static var savedToolbarVisible = true
    private static var savedTitle = ""

    private static var application: AnyObject? {
        guard let cls = NSClassFromString("NSApplication") else { return nil }
        return mmMsgSendObject(cls, NSSelectorFromString("sharedApplication"))
    }

    private static var windows: [AnyObject] {
        guard let application,
              let list = mmMsgSendObject(application, NSSelectorFromString("windows")) as? [AnyObject]
        else { return [] }
        return list
    }

    private static var uiWindow: UIWindow? {
        let windows = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .flatMap(\.windows)
        return windows.first(where: \.isKeyWindow)
            ?? windows.first(where: { !$0.isHidden })
            ?? windows.first
    }

    /// Catalyst wraps each UIWindow in a private UINSWindow. Match them via
    /// the window's `uiWindows` key so we never toggle an unrelated window.
    private static var window: AnyObject? {
        if let uiWindow {
            for candidate in windows {
                guard let object = candidate as? NSObject,
                      let hosted = object.value(forKey: "uiWindows") as? [UIWindow]
                else { continue }
                if hosted.contains(where: { $0 === uiWindow }) {
                    return candidate
                }
            }
        }
        if let application,
           let main = mmMsgSendObject(application, NSSelectorFromString("mainWindow")) {
            return main
        }
        return windows.first {
            mmMsgSendBool($0, NSSelectorFromString("isVisible"))
        } ?? windows.first
    }

    static var isFullscreen: Bool {
        guard let window else { return false }
        let mask = mmMsgSendUInt(window, NSSelectorFromString("styleMask"))
        return mask & fullScreenMask != 0
    }

    static func toggleFullscreen() {
        guard let window else { return }
        mmMsgSendVoidObject(window, NSSelectorFromString("toggleFullScreen:"), nil)
    }

    private static func toolbar(of window: AnyObject) -> AnyObject? {
        mmMsgSendObject(window, NSSelectorFromString("toolbar"))
    }

    /// Hide the macOS window title ("MovieMax") and the top tab links while a
    /// player is on screen, letting the video fill the full window. Restores
    /// the normal window chrome when playback closes.
    static func setPlayerChromeHidden(_ hidden: Bool) {
        guard let window else { return }
        guard hidden != playerChromeHidden else { return }
        if hidden {
            savedStyleMask = mmMsgSendUInt(window, NSSelectorFromString("styleMask"))
            savedTitleVisibility = mmMsgSendInt(window, NSSelectorFromString("titleVisibility"))
            savedTitlebarTransparent = mmMsgSendBool(window, NSSelectorFromString("titlebarAppearsTransparent"))
            savedTitle = (mmMsgSendObject(window, NSSelectorFromString("title")) as? String) ?? ""
            if let toolbar = toolbar(of: window) {
                savedToolbarVisible = mmMsgSendBool(toolbar, NSSelectorFromString("isVisible"))
                mmMsgSendVoidBool(toolbar, NSSelectorFromString("setVisible:"), false)
            }
            mmMsgSendVoidInt(window, NSSelectorFromString("setTitleVisibility:"), 1)
            mmMsgSendVoidBool(window, NSSelectorFromString("setTitlebarAppearsTransparent:"), true)
            mmMsgSendVoidObject(window, NSSelectorFromString("setTitle:"), "" as AnyObject)
            mmMsgSendVoidUInt(
                window,
                NSSelectorFromString("setStyleMask:"),
                savedStyleMask | fullSizeContentViewMask
            )
        } else {
            let currentMask = mmMsgSendUInt(window, NSSelectorFromString("styleMask"))
            let restored = (currentMask & fullScreenMask) | (savedStyleMask & ~fullSizeContentViewMask & ~fullScreenMask)
            mmMsgSendVoidUInt(window, NSSelectorFromString("setStyleMask:"), restored)
            mmMsgSendVoidInt(window, NSSelectorFromString("setTitleVisibility:"), savedTitleVisibility)
            mmMsgSendVoidBool(window, NSSelectorFromString("setTitlebarAppearsTransparent:"), savedTitlebarTransparent)
            if let toolbar = toolbar(of: window) {
                mmMsgSendVoidBool(toolbar, NSSelectorFromString("setVisible:"), savedToolbarVisible)
            }
            mmMsgSendVoidObject(
                window,
                NSSelectorFromString("setTitle:"),
                (savedTitle.isEmpty ? "MovieMax" : savedTitle) as AnyObject
            )
        }
        playerChromeHidden = hidden
    }
}
#endif

enum PlaybackAudio {
    static func activate() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .moviePlayback, options: [.allowAirPlay])
        try? session.setActive(true)
    }
}

/// Shared player layer host — exposes layer + view for PiP.
final class PlayerSurface: ObservableObject {
    let player: AVPlayer
    weak var playerLayer: AVPlayerLayer?
    weak var hostView: UIView?

    init(player: AVPlayer) {
        self.player = player
    }
}

struct PlayerLayerView: UIViewRepresentable {
    let surface: PlayerSurface

    func makeUIView(context: Context) -> PlayerUIView {
        PlaybackAudio.activate()
        let view = PlayerUIView()
        view.playerLayer.player = surface.player
        view.playerLayer.videoGravity = .resizeAspect
        surface.playerLayer = view.playerLayer
        surface.hostView = view
        return view
    }

    func updateUIView(_ uiView: PlayerUIView, context: Context) {
        if uiView.playerLayer.player !== surface.player {
            uiView.playerLayer.player = surface.player
        }
        uiView.playerLayer.frame = uiView.bounds
        surface.playerLayer = uiView.playerLayer
        surface.hostView = uiView
    }

    final class PlayerUIView: UIView {
        let playerLayer = AVPlayerLayer()

        override init(frame: CGRect) {
            super.init(frame: frame)
            backgroundColor = .black
            isOpaque = true
            clipsToBounds = true
            playerLayer.videoGravity = .resizeAspect
            layer.addSublayer(playerLayer)
        }

        required init?(coder: NSCoder) { fatalError() }

        override func layoutSubviews() {
            super.layoutSubviews()
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            playerLayer.frame = bounds
            CATransaction.commit()
        }
    }
}

/// PiP window host — system PiP only shows this VC’s view, not SwiftUI overlays.
final class PipHostingController: AVPictureInPictureVideoCallViewController {
    private let playerLayer = AVPlayerLayer()
    private let subtitleLabel = UILabel()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        playerLayer.videoGravity = .resizeAspect
        view.layer.addSublayer(playerLayer)

        subtitleLabel.textAlignment = .center
        subtitleLabel.numberOfLines = 0
        subtitleLabel.textColor = .white
        subtitleLabel.layer.shadowColor = UIColor.black.cgColor
        subtitleLabel.layer.shadowOpacity = 1
        subtitleLabel.layer.shadowRadius = 2
        subtitleLabel.layer.shadowOffset = .zero
        view.addSubview(subtitleLabel)
    }

    func attach(player: AVPlayer) {
        playerLayer.player = player
    }

    func setSubtitle(_ text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard subtitleLabel.text != trimmed else { return }
        if trimmed.isEmpty {
            subtitleLabel.attributedText = nil
            subtitleLabel.text = nil
            return
        }
        let font = UIFont.systemFont(ofSize: max(14, view.bounds.height * 0.055), weight: .semibold)
        subtitleLabel.attributedText = NSAttributedString(
            string: trimmed,
            attributes: [
                .font: font,
                .foregroundColor: UIColor.white,
                .strokeColor: UIColor.black,
                .strokeWidth: -3.0,
            ]
        )
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        playerLayer.frame = view.bounds
        let inset = view.bounds.width * 0.06
        let height = max(48, view.bounds.height * 0.28)
        subtitleLabel.frame = CGRect(
            x: inset,
            y: view.bounds.height - height - 10,
            width: view.bounds.width - inset * 2,
            height: height
        )
        if let text = subtitleLabel.text, !text.isEmpty {
            setSubtitle(text)
        } else if let attributed = subtitleLabel.attributedText?.string, !attributed.isEmpty {
            setSubtitle(attributed)
        }
    }
}

/// Bridges AVPictureInPictureControllerDelegate to the player model.
private final class PipControllerDelegate: NSObject, AVPictureInPictureControllerDelegate {
    var onActiveChange: ((Bool) -> Void)?

    func pictureInPictureControllerWillStartPictureInPicture(
        _ pictureInPictureController: AVPictureInPictureController
    ) {
        onActiveChange?(true)
    }

    func pictureInPictureControllerDidStartPictureInPicture(
        _ pictureInPictureController: AVPictureInPictureController
    ) {
        onActiveChange?(true)
    }

    func pictureInPictureControllerDidStopPictureInPicture(
        _ pictureInPictureController: AVPictureInPictureController
    ) {
        onActiveChange?(false)
    }

    func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        failedToStartPictureInPictureWithError error: Error
    ) {
        onActiveChange?(false)
    }
}

/// Receives timed text from AVPlayer's embedded HLS/VixSrc subtitle tracks so
/// they can be rendered with the same SwiftUI style and size as sidecars.
private final class PlayerLegibleOutputDelegate: NSObject, AVPlayerItemLegibleOutputPushDelegate, @unchecked Sendable {
    weak var model: NetflixPlayerModel?

    func legibleOutput(
        _ output: AVPlayerItemLegibleOutput,
        didOutputAttributedStrings strings: [NSAttributedString],
        nativeSampleBuffers nativeSamples: [Any],
        forItemTime itemTime: CMTime
    ) {
        let text = strings
            .map(\.string)
            .joined(separator: "\n")
            .replacingOccurrences(of: "\r\n", with: "\n")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        Task { @MainActor [weak model] in
            model?.receiveEmbeddedCue(text)
        }
    }

    func outputSequenceWasFlushed(_ output: AVPlayerItemOutput) {
        Task { @MainActor [weak model] in
            model?.receiveEmbeddedCue("")
        }
    }
}

@MainActor
final class NetflixPlayerModel: ObservableObject {
    @Published var isPlaying = false
    @Published var isBuffering = true
    @Published var controlsVisible = true
    @Published var position: Double = 0
    @Published var duration: Double = 0
    @Published var scrubbing = false
    @Published var pipActive = false
    @Published var subtitleOptions: [String] = []
    @Published var audioOptions: [String] = []
    @Published var selectedSubtitle: String = "Off"
    @Published var selectedAudio: String = "Default"
    @Published var activeCueText: String = ""
    /// Dialogue window from the active/preferred sidecar — drives Skip Intro / Play Next.
    @Published var subtitleEdges: SubtitleEdges?

    let player: AVPlayer
    let surface: PlayerSurface

    private var timeObserver: Any?
    private var itemObservers: [NSKeyValueObservation] = []
    private var endObserver: NSObjectProtocol?
    private var hideTask: Task<Void, Never>?
    private var edgesTask: Task<Void, Never>?
    private var edgesSourceURL: String?
    private var pendingSeek: Double?
    private var pipController: AVPictureInPictureController?
    private var wasPlayingBeforeBackground = false
    /// User/auto intent — not cleared when rate is briefly 0 while buffering.
    private var wantsPlaying = false
    private var isLive = false
    private var sidecarCaptions: [CaptionTrack] = []
    private var sidecarCues: [SubtitleCue] = []
    private var sidecarByLabel: [String: CaptionTrack] = [:]
    private var orderedSidecarLabels: [String] = []
    /// Provider of the video currently playing (VX/CJ/MB/VN). Captions from this
    /// provider are preferred; captions from other providers are clearly tagged.
    @Published private(set) var activeProvider: String = ""
    private enum CaptionMode { case off, sidecar, embedded }
    private var captionMode: CaptionMode = .off
    private let legibleOutput = AVPlayerItemLegibleOutput()
    private let legibleDelegate = PlayerLegibleOutputDelegate()
    private let pipDelegate = PipControllerDelegate()

    var onItemFailed: ((Error?) -> Void)?
    var onPlaybackEnded: (() -> Void)?

    init(player: AVPlayer = AVPlayer()) {
        self.player = player
        self.surface = PlayerSurface(player: player)
        player.allowsExternalPlayback = true
        player.automaticallyWaitsToMinimizeStalling = true
        legibleOutput.suppressesPlayerRendering = true
        legibleDelegate.model = self
        legibleOutput.setDelegate(legibleDelegate, queue: .main)
        pipDelegate.onActiveChange = { [weak self] active in
            Task { @MainActor in self?.handlePiPActiveChange(active) }
        }
        attach(to: player)
        NotificationCenter.default.addObserver(
            forName: UIApplication.willResignActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.handleResignActive() }
        }
        NotificationCenter.default.addObserver(
            forName: UIApplication.didBecomeActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.handleBecomeActive() }
        }
    }

    func configureForLive() {
        player.automaticallyWaitsToMinimizeStalling = false
    }

    private var passthroughComposition = false

    /// True when the selected subtitle comes from a provider other than the
    /// currently playing video source — timing may differ.
    var selectedSubtitleCrossProvider: Bool {
        guard selectedSubtitle != "Off", !activeProvider.isEmpty,
              let caption = sidecarByLabel[selectedSubtitle],
              !caption.provider.isEmpty
        else { return false }
        return caption.provider.caseInsensitiveCompare(activeProvider) != .orderedSame
    }

    func replace(
        with item: AVPlayerItem,
        live: Bool = false,
        resumeAt: Double? = nil,
        startImmediately: Bool = true,
        passthroughComposition: Bool = false,
        activeProvider: String? = nil
    ) {
        detachItemObservers()
        // Drop previous item's cues; re-apply after the new item is ready.
        sidecarCues = []
        activeCueText = ""
        captionMode = .off
        subtitleEdges = nil
        edgesSourceURL = nil
        edgesTask?.cancel()
        let previousProvider = self.activeProvider
        if let activeProvider { self.activeProvider = activeProvider }
        let providerChanged = !previousProvider.isEmpty
            && previousProvider.caseInsensitiveCompare(self.activeProvider) != .orderedSame
        isLive = live
        self.passthroughComposition = passthroughComposition
        if live {
            item.preferredForwardBufferDuration = 1
            item.canUseNetworkResourcesForLiveStreamingWhilePaused = true
            configureForLive()
        } else {
            item.preferredForwardBufferDuration = 3
        }
        if let oldItem = player.currentItem {
            oldItem.remove(legibleOutput)
        }
        legibleOutput.suppressesPlayerRendering = !pipActive
        item.add(legibleOutput)
        applyEmbeddedCaptionStyle(to: item)
        pendingSeek = resumeAt
        // Always clear scrubber state so next-episode / quality changes don't keep
        // the previous item's duration or playhead.
        duration = 0
        position = resumeAt ?? 0
        player.replaceCurrentItem(with: item)
        observe(item: item)
        isBuffering = true
        wantsPlaying = true
        isPlaying = true
        PlaybackAudio.activate()
        if live || startImmediately {
            player.playImmediately(atRate: 1)
        } else {
            player.play()
        }
        bumpControls()
        refreshMediaOptions()
        // Rematch VX "English" → CJ "English (…)" only when the provider actually changes.
        if providerChanged {
            preserveSubtitleLanguageAcrossSourceChange()
        }
        applyPendingSubtitleSelection()
        setupPiPIfNeeded()
        if passthroughComposition {
            applyPassthroughVideoComposition(to: item)
        }
    }

    func configureCaptions(
        _ captions: [CaptionTrack],
        autoSelectEnglish: Bool = true,
        activeProvider: String? = nil
    ) {
        if let activeProvider { self.activeProvider = activeProvider }
        let previousLabel = selectedSubtitle

        sidecarCaptions = captions
        sidecarByLabel = [:]
        var labels = ["Off"]
        for caption in captions {
            let label = CaptionPicker.label(for: caption)
            var unique = label
            var index = 2
            while sidecarByLabel[unique] != nil {
                unique = "\(label) (\(index))"
                index += 1
            }
            sidecarByLabel[unique] = caption
            labels.append(unique)
        }
        orderedSidecarLabels = Array(labels.dropFirst())
        let previousLabelIsKnown = sidecarByLabel[previousLabel] != nil
        let embedded = embeddedOptionLabels(in: player.currentItem)
        subtitleOptions = labels + embedded.filter { !labels.contains($0) }

        let provider = self.activeProvider
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let shouldAutoEnglish = autoSelectEnglish
            || (previousLabel != "Off" && !previousLabelIsKnown)
        let matchedEnglish = provider.isEmpty
            ? CaptionPicker.preferredEnglish(from: captions)
            : CaptionPicker.matchedEnglish(from: captions, provider: provider)

        if shouldAutoEnglish {
            if let english = matchedEnglish,
               let label = pickerLabel(for: english) {
                selectSubtitle(label)
            } else if previousLabel != "Off",
                      let rematched = CaptionPicker.rematchLabel(
                          previousLabel,
                          in: captions,
                          labels: sidecarByLabel,
                          preferredProvider: provider
                      ) {
                selectSubtitle(rematched)
            } else if provider.isEmpty, selectedSubtitle == "Off", let first = labels.dropFirst().first {
                // Offline/unknown provider: preserve legacy first-track fallback.
                selectSubtitle(first)
            } else {
                applyPendingSubtitleSelection()
            }
        } else if previousLabel != "Off",
                  let rematched = CaptionPicker.rematchLabel(
                      previousLabel,
                      in: captions,
                      labels: sidecarByLabel,
                      preferredProvider: provider
                  ) {
            selectSubtitle(rematched)
        } else {
            applyPendingSubtitleSelection()
        }
        refreshSubtitleEdges()
    }

    private func pickerLabel(for caption: CaptionTrack) -> String? {
        sidecarByLabel.first(where: { $0.value.url == caption.url })?.key
            ?? sidecarByLabel.first(where: {
                $0.value.provider == caption.provider
                    && $0.value.language.caseInsensitiveCompare(caption.language) == .orderedSame
                    && $0.value.languageName == caption.languageName
            })?.key
    }

    /// Raw AVPlayer legible option names, minus any already represented by a
    /// provider-tagged caption track (e.g. VixSrc `English · VX` vs AVPlayer `English`).
    private func embeddedOptionLabels(in item: AVPlayerItem?) -> [String] {
        guard let item,
              let group = item.asset.mediaSelectionGroup(forMediaCharacteristic: .legible)
        else { return [] }
        return group.options.compactMap { option in
            let name = option.displayName
            if sidecarByLabel[name] != nil { return nil }
            if sidecarCaptions.contains(where: { caption in
                guard !Self.isExternalSubtitleFile(caption) else { return false }
                if caption.languageName.caseInsensitiveCompare(name) == .orderedSame { return true }
                let locale = option.locale?.identifier.lowercased() ?? ""
                let lang = caption.language.lowercased()
                return !lang.isEmpty && (locale.hasPrefix(lang) || name.lowercased().hasPrefix(lang))
            }) { return nil }
            return name
        }
    }

    /// Lead-in before first dialogue for Skip Intro (3–5s range).
    static let skipIntroLeadIn: Double = 4
    /// Show Play Next shortly after the last dialogue line ends.
    static let playNextAfterCreditsGap: Double = 5

    /// Resolve intro/outro from preferred English sidecar (even if CC is Off).
    private func refreshSubtitleEdges() {
        let files = sidecarCaptions.filter(Self.isExternalSubtitleFile)
        let selected: CaptionTrack? = {
            guard selectedSubtitle != "Off",
                  let caption = sidecarByLabel[selectedSubtitle],
                  Self.isExternalSubtitleFile(caption)
            else { return nil }
            return caption
        }()
        let provider = activeProvider.trimmingCharacters(in: .whitespacesAndNewlines)
        let caption = selected
            ?? CaptionPicker.preferredEnglish(from: files, preferredProvider: provider)
            ?? CaptionPicker.preferredEnglish(from: files)
            ?? files.first
        guard let caption else {
            subtitleEdges = nil
            edgesSourceURL = nil
            return
        }
        if caption.url == edgesSourceURL, subtitleEdges != nil { return }
        edgesSourceURL = caption.url
        edgesTask?.cancel()
        edgesTask = Task { await loadSubtitleEdges(from: caption) }
    }

    private func loadSubtitleEdges(from caption: CaptionTrack) async {
        let headers = CdnPlaybackHeaders.normalize([:])
        let text = await fetchPlainText(url: caption.url, headers: headers)
        guard let text, !text.isEmpty else { return }
        let edges = SubtitleParser.edges(fromText: text)
        await MainActor.run {
            guard edgesSourceURL == caption.url else { return }
            subtitleEdges = edges
        }
    }

    /// VixSrc/HLS subtitle URIs are playlists — use AVPlayer embedded tracks, not text overlay.
    private static func isExternalSubtitleFile(_ caption: CaptionTrack) -> Bool {
        let url = caption.url.lowercased()
        if url.hasPrefix("file:") { return true }
        if url.contains(".m3u8") || url.contains("mpegurl") { return false }
        if caption.provider == VideoSource.vixsrc { return false }
        return true
    }

    func togglePlay() {
        if isPlaying {
            wantsPlaying = false
            player.pause()
            isPlaying = false
            controlsVisible = true
            hideTask?.cancel()
        } else {
            PlaybackAudio.activate()
            wantsPlaying = true
            resumePlayback()
            isPlaying = true
            bumpControls()
        }
    }

    /// Fast approximate seek for skips; exact seek for scrubbing end.
    func seek(to seconds: Double, exact: Bool = false) {
        let clamped = min(max(0, seconds), max(duration > 0 ? duration : seconds + 1, 0))
        let time = CMTime(seconds: clamped, preferredTimescale: 600)
        if exact {
            player.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero)
        } else {
            player.seek(to: time, toleranceBefore: CMTime(seconds: 1, preferredTimescale: 600), toleranceAfter: CMTime(seconds: 1, preferredTimescale: 600))
        }
        position = clamped
        bumpControls()
    }

    func skip(by seconds: Double) {
        seek(to: position + seconds, exact: false)
    }

    func beginScrubbing() {
        scrubbing = true
        controlsVisible = true
        hideTask?.cancel()
    }

    func endScrubbing() {
        scrubbing = false
        seek(to: position, exact: true)
    }

    func seekFromTap(fraction: Double) {
        guard duration > 0 else { return }
        seek(to: duration * min(max(fraction, 0), 1), exact: false)
    }

    func bumpControls() {
        controlsVisible = true
        hideTask?.cancel()
        guard isPlaying else { return }
        hideTask = Task {
            try? await Task.sleep(nanoseconds: 3_500_000_000)
            guard !Task.isCancelled, isPlaying, !scrubbing else { return }
            withAnimation(.easeOut(duration: 0.25)) {
                controlsVisible = false
            }
        }
    }

    func toggleControls() {
        withAnimation(.easeOut(duration: 0.2)) {
            controlsVisible.toggle()
        }
        if controlsVisible { bumpControls() }
    }

    func togglePiP() {
        setupPiPIfNeeded()
        guard let pip = pipController else { return }
        if pip.isPictureInPictureActive {
            pip.stopPictureInPicture()
        } else if pip.isPictureInPicturePossible {
            pip.startPictureInPicture()
        }
    }

    func selectSubtitle(_ label: String) {
        selectedSubtitle = label
        sidecarCues = []
        activeCueText = ""
        captionMode = .off
        if label == "Off" {
            clearEmbeddedSubtitles()
            refreshSubtitleEdges()
            return
        }
        applyPendingSubtitleSelection()
        refreshSubtitleEdges()
    }

    func selectAudio(_ label: String) {
        selectedAudio = label
        guard let item = player.currentItem,
              let group = item.asset.mediaSelectionGroup(forMediaCharacteristic: .audible)
        else { return }

        let option =
            group.options.first(where: { $0.displayName.caseInsensitiveCompare(label) == .orderedSame })
            ?? group.options.first(where: { $0.displayName == label })
        guard let option else { return }

        // Switching audible options mid-playback often leaves A/V out of sync until
        // the item is re-aligned to the same timeline position.
        let resume = wantsPlaying || player.rate > 0
        let time = item.currentTime()
        let seconds = time.seconds.isFinite ? time.seconds : position
        item.select(option, in: group)
        isBuffering = true

        if isLive {
            seekToLiveEdge(item)
            if resume {
                wantsPlaying = true
                resumePlayback()
            }
            return
        }

        let target = CMTime(seconds: max(0, seconds), preferredTimescale: 600)
        player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] finished in
            Task { @MainActor in
                guard let self, finished else { return }
                self.position = target.seconds
                if resume {
                    self.wantsPlaying = true
                    self.resumePlayback()
                    self.isPlaying = true
                }
                self.isBuffering = false
            }
        }
    }

    /// Apply current `selectedSubtitle` to either a downloadable sidecar or an embedded HLS track.
    private func applyPendingSubtitleSelection() {
        let label = selectedSubtitle
        guard label != "Off" else {
            captionMode = .off
            clearEmbeddedSubtitles()
            sidecarCues = []
            activeCueText = ""
            return
        }

        if let caption = sidecarByLabel[label], Self.isExternalSubtitleFile(caption) {
            captionMode = .sidecar
            sidecarCues = []
            activeCueText = ""
            clearEmbeddedSubtitles()
            Task { await loadSidecar(caption) }
            return
        }

        // HLS / VixSrc: pick matching embedded legible track (don't fetch m3u8 as text).
        if selectEmbeddedSubtitle(matching: label, languageHint: sidecarByLabel[label]?.language) {
            captionMode = .embedded
            sidecarCues = []
            activeCueText = ""
            return
        }

        // Embedded tracks not ready yet — keep selection pending for readyToPlay.
        // Only legacy/offline sessions (no active provider) fall back to any English sidecar.
        let provider = activeProvider.trimmingCharacters(in: .whitespacesAndNewlines)
        if provider.isEmpty, !sidecarByLabel.isEmpty, CaptionPicker.isEnglishLabel(label),
           let english = CaptionPicker.preferredEnglish(from: sidecarCaptions.filter(Self.isExternalSubtitleFile))
                ?? CaptionPicker.preferredEnglish(from: sidecarCaptions),
           let engLabel = pickerLabel(for: english), engLabel != label,
           Self.isExternalSubtitleFile(english) {
            selectSubtitle(engLabel)
        }
    }

    /// Keep English (or the prior language) when source labels change across providers.
    private func preserveSubtitleLanguageAcrossSourceChange() {
        let label = selectedSubtitle
        guard label != "Off" else { return }
        let provider = activeProvider.trimmingCharacters(in: .whitespacesAndNewlines)
        let isEnglish = CaptionPicker.isEnglishLabel(label)
        let matchedProviderEnglish = provider.isEmpty
            ? nil
            : CaptionPicker.matchedEnglish(from: sidecarCaptions, provider: provider)

        // Selected captions from a different provider must switch to the new
        // provider's matching track instead of silently keeping mistimed cues.
        if !provider.isEmpty,
           let current = sidecarByLabel[label],
           !current.provider.isEmpty,
           current.provider.caseInsensitiveCompare(provider) != .orderedSame {
            if isEnglish, let matched = matchedProviderEnglish, let matchedLabel = pickerLabel(for: matched) {
                selectedSubtitle = matchedLabel
            }
            return
        }

        if sidecarByLabel[label] != nil { return }
        if let rematched = CaptionPicker.rematchLabel(
            label,
            in: sidecarCaptions,
            labels: sidecarByLabel,
            preferredProvider: provider
        ) {
            selectedSubtitle = rematched
            return
        }
        // Raw embedded labels (e.g. VixSrc `English`) map to the tagged active-provider track.
        guard isEnglish else { return }
        if let matched = matchedProviderEnglish, let matchedLabel = pickerLabel(for: matched) {
            selectedSubtitle = matchedLabel
            return
        }
        if provider.isEmpty,
           let english = CaptionPicker.preferredEnglish(from: sidecarCaptions.filter(Self.isExternalSubtitleFile))
                ?? CaptionPicker.preferredEnglish(from: sidecarCaptions),
           let engLabel = pickerLabel(for: english) {
            selectedSubtitle = engLabel
        }
    }

    private func clearEmbeddedSubtitles() {
        guard let item = player.currentItem,
              let group = item.asset.mediaSelectionGroup(forMediaCharacteristic: .legible)
        else { return }
        item.select(nil, in: group)
    }

    @discardableResult
    private func selectEmbeddedSubtitle(matching label: String, languageHint: String?) -> Bool {
        guard let item = player.currentItem,
              let group = item.asset.mediaSelectionGroup(forMediaCharacteristic: .legible),
              !group.options.isEmpty
        else { return false }

        let needle = label.lowercased()
        let lang = (languageHint ?? "").lowercased()
        let option =
            group.options.first(where: { $0.displayName.caseInsensitiveCompare(label) == .orderedSame })
            ?? group.options.first(where: { option in
                let name = option.displayName.lowercased()
                let locale = option.locale?.identifier.lowercased() ?? ""
                if !lang.isEmpty, locale.hasPrefix(lang) || name.hasPrefix(lang) { return true }
                if needle.contains("english") || needle.hasPrefix("en") {
                    return name.contains("english") || name.hasPrefix("en") || locale.hasPrefix("en")
                }
                return name.contains(needle) || locale.contains(needle)
            })
            ?? group.options.first

        guard let option else { return false }
        item.select(option, in: group)
        return true
    }

    func teardown() {
        hideTask?.cancel()
        wantsPlaying = false
        isLive = false
        sidecarCues = []
        activeCueText = ""
        if let timeObserver {
            player.removeTimeObserver(timeObserver)
            self.timeObserver = nil
        }
        detachItemObservers()
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
            self.endObserver = nil
        }
        pipController?.stopPictureInPicture()
        pipController = nil
        player.currentItem?.remove(legibleOutput)
        player.pause()
        player.replaceCurrentItem(with: nil)
    }

    private func handleResignActive() {
        wasPlayingBeforeBackground = wantsPlaying || isPlaying
        // Keep playing in background / PiP when possible; only pause if PiP unavailable and not external.
        if pipController?.isPictureInPictureActive == true { return }
        if player.isExternalPlaybackActive { return }
        // Allow audio to continue; video may freeze until resume — re-kick play on foreground.
    }

    private func handleBecomeActive() {
        PlaybackAudio.activate()
        if wasPlayingBeforeBackground || wantsPlaying {
            wantsPlaying = true
            resumePlayback()
            isPlaying = true
        }
    }

    private func setupPiPIfNeeded() {
        guard AVPictureInPictureController.isPictureInPictureSupported(),
              let layer = surface.playerLayer
        else { return }
        if pipController == nil {
            pipController = AVPictureInPictureController(playerLayer: layer)
            pipController?.canStartPictureInPictureAutomaticallyFromInline = true
        }
        pipController?.delegate = pipDelegate
    }

    private func handlePiPActiveChange(_ active: Bool) {
        pipActive = active
        // While PiP is active AVPlayer must render embedded captions itself;
        // inline playback uses our unified SwiftUI caption layer.
        legibleOutput.suppressesPlayerRendering = !active
        if !active {
            refreshEmbeddedCaptionStyle()
        }
    }

    func refreshEmbeddedCaptionStyle() {
        guard let item = player.currentItem else { return }
        applyEmbeddedCaptionStyle(to: item)
    }

    /// Timed text pushed from an embedded HLS/VixSrc track.
    func receiveEmbeddedCue(_ text: String) {
        // Only embedded mode may drive the overlay; sidecar mode is driven by
        // updateSidecarCue and must never be overwritten by legible output.
        guard selectedSubtitle != "Off", captionMode == .embedded else { return }
        if activeCueText != text {
            activeCueText = text
        }
    }

    private func attach(to player: AVPlayer) {
        timeObserver = player.addPeriodicTimeObserver(
            forInterval: CMTime(seconds: 0.25, preferredTimescale: 600),
            queue: .main
        ) { [weak self] time in
            Task { @MainActor in
                guard let self, !self.scrubbing else { return }
                self.position = time.seconds.isFinite ? time.seconds : 0
                if let duration = player.currentItem?.duration.seconds, duration.isFinite {
                    self.duration = duration
                }
                // Don't clear play intent while still loading — live HLS often sits at rate 0 until ready.
                if player.rate > 0 {
                    self.isPlaying = true
                } else if !self.isBuffering, player.currentItem?.status == .readyToPlay, !self.wantsPlaying {
                    self.isPlaying = false
                }
                self.updateSidecarCue(at: self.position)
            }
        }
    }

    private func observe(item: AVPlayerItem) {
        detachItemObservers()
        itemObservers = [
            item.observe(\.isPlaybackBufferEmpty, options: [.new]) { [weak self] item, _ in
                Task { @MainActor in self?.isBuffering = item.isPlaybackBufferEmpty }
            },
            item.observe(\.isPlaybackLikelyToKeepUp, options: [.new]) { [weak self] item, _ in
                Task { @MainActor in
                    guard let self else { return }
                    if item.isPlaybackLikelyToKeepUp {
                        self.isBuffering = false
                        if self.wantsPlaying { self.resumePlayback() }
                    }
                }
            },
            item.observe(\.status, options: [.new, .initial]) { [weak self] item, _ in
                Task { @MainActor in
                    guard let self else { return }
                    if item.status == .readyToPlay {
                        self.isBuffering = false
                        let duration = item.duration.seconds
                        if duration.isFinite { self.duration = duration }
                        if let pending = self.pendingSeek {
                            self.pendingSeek = nil
                            self.seek(to: pending, exact: true)
                        } else if self.isLive {
                            self.seekToLiveEdge(item)
                        }
                        if self.wantsPlaying {
                            self.resumePlayback()
                            self.isPlaying = true
                        }
                        self.refreshMediaOptions()
                        self.applyPendingSubtitleSelection()
                        self.setupPiPIfNeeded()
                        if self.passthroughComposition, item.videoComposition == nil {
                            self.applyPassthroughVideoComposition(to: item)
                        }
                    } else if item.status == .failed {
                        self.onItemFailed?(item.error)
                    }
                }
            },
        ]
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
        }
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                self?.wantsPlaying = false
                self?.isPlaying = false
                self?.controlsVisible = true
                self?.onPlaybackEnded?()
            }
        }
    }

    private func resumePlayback() {
        PlaybackAudio.activate()
        if isLive {
            player.playImmediately(atRate: 1)
        } else {
            player.play()
        }
    }

    /// AVPlayer often plays audio with a black frame on odd MP4s (VFR, unusual
    /// SAR, HEVC). A same-size passthrough composition forces a compositor
    /// render — https://stackoverflow.com/questions/28778779
    private func applyPassthroughVideoComposition(to item: AVPlayerItem) {
        let asset = item.asset
        Task {
            _ = try? await asset.load(.tracks)
            guard player.currentItem === item else { return }
            let tracks = (try? await asset.loadTracks(withMediaType: .video)) ?? []
            guard let video = tracks.first else { return }

            let generated = AVMutableVideoComposition(propertiesOf: asset)
            let composition: AVMutableVideoComposition
            if generated.renderSize.width >= 2, generated.renderSize.height >= 2 {
                composition = generated
            } else {
                let natural = video.naturalSize
                let transform = video.preferredTransform
                let mapped = CGRect(origin: .zero, size: natural).applying(transform)
                let renderSize = CGSize(width: abs(mapped.width), height: abs(mapped.height))
                guard renderSize.width >= 2, renderSize.height >= 2 else { return }
                let manual = AVMutableVideoComposition()
                manual.renderSize = renderSize
                let fps = video.nominalFrameRate > 1 ? video.nominalFrameRate : 30
                manual.frameDuration = CMTime(value: 1, timescale: max(CMTimeScale(fps.rounded()), 24))
                let instruction = AVMutableVideoCompositionInstruction()
                let duration = item.duration
                instruction.timeRange = CMTimeRange(
                    start: .zero,
                    duration: duration.isValid && duration.isNumeric ? duration : CMTime(seconds: 86_400, preferredTimescale: 600)
                )
                let layer = AVMutableVideoCompositionLayerInstruction(assetTrack: video)
                var adjusted = transform
                adjusted.tx -= mapped.minX
                adjusted.ty -= mapped.minY
                layer.setTransform(adjusted, at: .zero)
                instruction.layerInstructions = [layer]
                manual.instructions = [instruction]
                composition = manual
            }

            await MainActor.run {
                guard player.currentItem === item else { return }
                item.videoComposition = composition
                if wantsPlaying { resumePlayback() }
            }
        }
    }

    private func seekToLiveEdge(_ item: AVPlayerItem) {
        guard let range = item.seekableTimeRanges.last?.timeRangeValue,
              range.duration.seconds.isFinite,
              range.duration.seconds > 0
        else { return }
        let edge = CMTimeRangeGetEnd(range)
        player.seek(to: edge, toleranceBefore: .positiveInfinity, toleranceAfter: .positiveInfinity)
    }

    private func refreshMediaOptions() {
        guard let item = player.currentItem else {
            if sidecarByLabel.isEmpty {
                subtitleOptions = ["Off"]
            }
            audioOptions = ["Default"]
            return
        }
        let labels = orderedSidecarLabels.isEmpty ? sidecarByLabel.keys.sorted() : orderedSidecarLabels
        var subs = ["Off"]
        for label in labels where !subs.contains(label) {
            subs.append(label)
        }
        for name in embeddedOptionLabels(in: item) where !subs.contains(name) {
            subs.append(name)
        }
        subtitleOptions = subs

        var audios: [String] = []
        if let group = item.asset.mediaSelectionGroup(forMediaCharacteristic: .audible) {
            audios = group.options.map(\.displayName)
            if let selected = item.selectedMediaOption(in: group) {
                selectedAudio = selected.displayName
            }
        }
        audioOptions = audios.isEmpty ? ["Default"] : audios
    }

    private func applyEmbeddedCaptionStyle(to item: AVPlayerItem) {
        // Match the sidecar overlay: white, outlined, transparent background,
        // bold-ish, and sized from the same user-selected percentage of height.
        let percent = PlaybackSettingsStore.shared.subtitleSize.heightPercent
        let attrs: [String: Any] = [
            kCMTextMarkupAttribute_ForegroundColorARGB as String: [1.0, 1.0, 1.0, 1.0],
            kCMTextMarkupAttribute_BackgroundColorARGB as String: [0.0, 0.0, 0.0, 0.0],
            kCMTextMarkupAttribute_CharacterEdgeStyle as String: kCMTextMarkupCharacterEdgeStyle_Uniform,
            kCMTextMarkupAttribute_BoldStyle as String: true,
            kCMTextMarkupAttribute_BaseFontSizePercentageRelativeToVideoHeight as String: percent,
        ]
        if let rule = AVTextStyleRule(textMarkupAttributes: attrs) {
            item.textStyleRules = [rule]
        }
    }

    private func autoSelectEnglishEmbeddedIfNeeded(_ item: AVPlayerItem) {
        // Kept for call-site compatibility; selection is handled by applyPendingSubtitleSelection.
        _ = item
        if selectedSubtitle == "Off", sidecarByLabel.isEmpty {
            if selectEmbeddedSubtitle(matching: "English", languageHint: "en") {
                selectedSubtitle = "English"
            }
        } else {
            applyPendingSubtitleSelection()
        }
    }

    private func loadSidecar(_ caption: CaptionTrack) async {
        guard Self.isExternalSubtitleFile(caption) else {
            await MainActor.run { _ = selectEmbeddedSubtitle(matching: CaptionPicker.label(for: caption), languageHint: caption.language) }
            return
        }
        var headers = CdnPlaybackHeaders.normalize([:])
        let text = await fetchPlainText(url: caption.url, headers: headers)
        guard let text, !text.isEmpty else {
            // Sidecar download failed — fall back to embedded English if present.
            await MainActor.run {
                if selectEmbeddedSubtitle(matching: selectedSubtitle, languageHint: caption.language) {
                    captionMode = .embedded
                    sidecarCues = []
                    activeCueText = ""
                } else {
                    captionMode = .off
                }
            }
            return
        }
        let cues = SubtitleParser.parse(text)
        await MainActor.run {
            guard selectedSubtitle != "Off",
                  sidecarByLabel[selectedSubtitle]?.url == caption.url
            else { return }
            if cues.isEmpty {
                if selectEmbeddedSubtitle(matching: selectedSubtitle, languageHint: caption.language) {
                    captionMode = .embedded
                    sidecarCues = []
                    activeCueText = ""
                } else {
                    captionMode = .off
                }
                return
            }
            clearEmbeddedSubtitles()
            captionMode = .sidecar
            sidecarCues = cues
            if let edges = SubtitleParser.edges(from: cues) {
                subtitleEdges = edges
                edgesSourceURL = caption.url
            }
            updateSidecarCue(at: position)
        }
    }

    private func fetchPlainText(url: String, headers: [String: String]) async -> String? {
        guard let resolved = URL(string: url) else { return nil }
        if resolved.isFileURL {
            return try? String(contentsOf: resolved, encoding: .utf8)
                ?? String(contentsOf: resolved, encoding: .isoLatin1)
        }
        var request = URLRequest(url: resolved)
        headers.forEach { request.setValue($0.value, forHTTPHeaderField: $0.key) }
        request.setValue(AppConfig.iosUserAgent, forHTTPHeaderField: "User-Agent")
        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            let code = (response as? HTTPURLResponse)?.statusCode ?? 0
            guard (200...299).contains(code) else { return nil }
            return String(data: data, encoding: .utf8)
                ?? String(data: data, encoding: .isoLatin1)
        } catch {
            return nil
        }
    }

    private func updateSidecarCue(at seconds: Double) {
        // Never drive the overlay while an embedded HLS track is active: an empty
        // sidecarCues array previously wiped embedded VixSrc cues every 0.25s.
        guard captionMode == .sidecar, selectedSubtitle != "Off", !sidecarCues.isEmpty else { return }
        let cue = sidecarCues.first { seconds >= $0.start && seconds <= $0.end }
        let next = cue?.text ?? ""
        if activeCueText != next { activeCueText = next }
    }

    private func detachItemObservers() {
        itemObservers.forEach { $0.invalidate() }
        itemObservers = []
    }
}

struct NetflixPlayerView: View {
    @ObservedObject var model: NetflixPlayerModel
    @ObservedObject private var playback = PlaybackSettingsStore.shared
    let title: String
    let subtitle: String?
    let sources: [VideoSource]
    let selected: VideoSource?
    let onSelectSource: (VideoSource) -> Void
    let onClose: () -> Void
    var canGoPreviousEpisode: Bool = false
    var canGoNextEpisode: Bool = false
    var onPreviousEpisode: (() -> Void)? = nil
    var onNextEpisode: (() -> Void)? = nil
    var seasons: [SeasonInfo] = []
    var currentSeason: Int = 0
    var currentEpisode: Int = 0
    var onSelectEpisode: ((Int, Int) -> Void)? = nil
    /// Set true from outside (e.g. wrong-stream alert) to open the quality/source picker.
    var openQualityPicker: Binding<Bool> = .constant(false)

    @State private var picker: PlayerPicker?
    @State private var showEpisodes = false
    /// Hide Skip Intro immediately on tap (before seek lands).
    @State private var skipIntroDismissed = false
    #if targetEnvironment(macCatalyst)
    @State private var isMacFullscreen = MacPlayerWindow.isFullscreen
    #endif

    private enum PlayerPicker {
        case quality
        case subtitles
        case audio
    }

    /// Show only while still before the skip target (a few seconds before first dialogue).
    private var showSkipIntro: Bool {
        guard !skipIntroDismissed, let edges = model.subtitleEdges else { return false }
        let target = edges.firstSeconds - NetflixPlayerModel.skipIntroLeadIn
        return edges.firstSeconds > 10
            && model.position > 1
            && model.position < target
            && model.position < 300
    }

    /// After last dialogue + a short gap, while credits are still running.
    private var showPlayNextEpisode: Bool {
        guard canGoNextEpisode, onNextEpisode != nil,
              let edges = model.subtitleEdges,
              edges.lastSeconds > 0
        else { return false }
        let remaining = model.duration - model.position
        return model.position > (edges.lastSeconds + NetflixPlayerModel.playNextAfterCreditsGap)
            && (model.duration <= 0 || remaining > 10)
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            PlayerLayerView(surface: model.surface)
                .ignoresSafeArea()
                .contentShape(Rectangle())
                .allowsHitTesting(picker == nil)
                .onTapGesture {
                    model.toggleControls()
                }

            // Sidecar + embedded captions share this outlined white style, whose
            // size follows the user's Subtitle Size setting and player height.
            if !model.activeCueText.isEmpty {
                GeometryReader { proxy in
                    VStack(spacing: 0) {
                        Spacer(minLength: 0)
                        OutlinedSubtitleLabel(
                            text: model.activeCueText,
                            fontSize: subtitleFontSize(for: proxy.size)
                        )
                        .padding(.horizontal, 48)
                        .padding(.bottom, model.controlsVisible ? 96 : 36)
                    }
                    .frame(width: proxy.size.width, height: proxy.size.height)
                }
                .ignoresSafeArea()
                .allowsHitTesting(false)
            }

            if model.controlsVisible, picker == nil {
                controlsOverlay
                    .transition(.opacity)
            }

            if picker == nil, showSkipIntro || showPlayNextEpisode {
                VStack {
                    Spacer()
                    HStack {
                        if showSkipIntro, let edges = model.subtitleEdges {
                            Button {
                                skipIntroDismissed = true
                                let target = max(0, edges.firstSeconds - NetflixPlayerModel.skipIntroLeadIn)
                                model.seek(to: target, exact: false)
                            } label: {
                                Text("Skip Intro")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(.black)
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 8)
                                    .background(MovieMaxTheme.cyan)
                                    .clipShape(Capsule())
                            }
                        }
                        Spacer()
                        if showPlayNextEpisode {
                            Button {
                                onNextEpisode?()
                            } label: {
                                Text("Play Next Episode")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(.black)
                                    .padding(.horizontal, 16)
                                    .padding(.vertical, 10)
                                    .background(MovieMaxTheme.cyan)
                                    .clipShape(Capsule())
                            }
                        }
                    }
                    .padding(.horizontal, 24)
                    .padding(.bottom, 90)
                }
            }

            if let picker {
                playerPickerOverlay(picker)
                    .zIndex(100)
            }

            if model.isBuffering {
                ProgressView()
                    .tint(.white)
                    .scaleEffect(1.3)
                    .allowsHitTesting(false)
                    .zIndex(200)
            }
        }
        .statusBarHidden(true)
        .persistentSystemOverlays(.hidden)
        .sheet(isPresented: $showEpisodes) {
            EpisodePickerSheet(
                seasons: seasons,
                currentSeason: currentSeason,
                currentEpisode: currentEpisode,
                onSelect: { season, episode in
                    showEpisodes = false
                    onSelectEpisode?(season, episode)
                },
                onClose: { showEpisodes = false }
            )
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
        }
        .onAppear {
            OrientationLock.lockLandscape()
            #if targetEnvironment(macCatalyst)
            isMacFullscreen = MacPlayerWindow.isFullscreen
            #endif
            model.bumpControls()
        }
        #if targetEnvironment(macCatalyst)
        .onReceive(NotificationCenter.default.publisher(for: MacPlayerWindow.didEnterFullScreen)) { _ in
            isMacFullscreen = true
        }
        .onReceive(NotificationCenter.default.publisher(for: MacPlayerWindow.didExitFullScreen)) { _ in
            isMacFullscreen = false
        }
        #endif
        .onChange(of: currentEpisode) { _, _ in
            skipIntroDismissed = false
        }
        .onChange(of: currentSeason) { _, _ in
            skipIntroDismissed = false
        }
        .onChange(of: model.subtitleEdges?.firstSeconds) { _, _ in
            // New caption edges for a fresh title — allow Skip Intro again.
            skipIntroDismissed = false
        }
        .onChange(of: openQualityPicker.wrappedValue) { _, open in
            guard open else { return }
            picker = .quality
            model.controlsVisible = true
            openQualityPicker.wrappedValue = false
        }
        .onChange(of: playback.subtitleSize) { _, _ in
            model.refreshEmbeddedCaptionStyle()
        }
    }

    private func subtitleFontSize(for size: CGSize) -> CGFloat {
        let raw = size.height * playback.subtitleSize.heightPercent / 100.0
        return max(15, min(raw, 96))
    }

    private var controlsOverlay: some View {
        ZStack {
            LinearGradient(
                colors: [.black.opacity(0.75), .clear, .clear, .black.opacity(0.85)],
                startPoint: .top,
                endPoint: .bottom
            )
            .ignoresSafeArea()
            .allowsHitTesting(false)

            VStack(spacing: 0) {
                topBar
                Spacer()
                centerControls
                Spacer()
                bottomBar
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 12)
        }
    }

    private var topBar: some View {
        HStack(alignment: .center, spacing: 10) {
            #if !targetEnvironment(macCatalyst)
            Button(action: onClose) {
                Image(systemName: "chevron.down")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white)
                    .frame(width: 44, height: 44)
                    .background(.white.opacity(0.12))
                    .clipShape(Circle())
            }
            #endif
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.headline.weight(.semibold))
                    .foregroundStyle(.white)
                    .lineLimit(1)
                if let subtitle, !subtitle.isEmpty {
                    Text(subtitle)
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.7))
                        .lineLimit(1)
                }
            }
            Spacer()
            if !seasons.isEmpty, currentSeason > 0 {
                chipButton("Episodes", icon: "list.bullet") {
                    showEpisodes = true
                    model.bumpControls()
                }
            }
            if !sources.isEmpty {
                chipButton(selected?.qualityLabel ?? "Quality", icon: "slider.horizontal.3") {
                    picker = .quality
                    model.bumpControls()
                }
            }
            if model.subtitleOptions.count > 1 {
                chipButton("CC", icon: "captions.bubble") {
                    picker = .subtitles
                    model.bumpControls()
                }
            }
            if model.audioOptions.count > 1 {
                chipButton("Audio", icon: "waveform") {
                    picker = .audio
                    model.bumpControls()
                }
            }
            #if targetEnvironment(macCatalyst)
            Button {
                MacPlayerWindow.toggleFullscreen()
                model.bumpControls()
                Task { @MainActor in
                    try? await Task.sleep(nanoseconds: 500_000_000)
                    isMacFullscreen = MacPlayerWindow.isFullscreen
                }
            } label: {
                Image(systemName: isMacFullscreen
                    ? "arrow.down.right.and.arrow.up.left"
                    : "arrow.up.left.and.arrow.down.right")
                    .foregroundStyle(.white)
                    .frame(width: 40, height: 40)
                    .background(.white.opacity(0.12))
                    .clipShape(Circle())
            }
            .buttonStyle(.plain)
            .keyboardShortcut("f", modifiers: [.command, .control])
            .help(isMacFullscreen ? "Exit Full Screen" : "Enter Full Screen")
            .accessibilityLabel(isMacFullscreen ? "Exit full screen" : "Enter full screen")
            #endif
            Button {
                model.togglePiP()
                model.bumpControls()
            } label: {
                Image(systemName: "pip.enter")
                    .foregroundStyle(.white)
                    .frame(width: 40, height: 40)
                    .background(.white.opacity(0.12))
                    .clipShape(Circle())
            }
        }
        #if targetEnvironment(macCatalyst)
        .padding(.leading, isMacFullscreen ? 50 : 116)
        #endif
    }

    private var centerControls: some View {
        HStack(spacing: 36) {
            if canGoPreviousEpisode {
                Button { onPreviousEpisode?() } label: {
                    Image(systemName: "backward.end.fill")
                        .font(.system(size: 28, weight: .medium))
                        .foregroundStyle(.white)
                }
            }
            Button { model.skip(by: -10) } label: {
                Image(systemName: "gobackward.10")
                    .font(.system(size: 34, weight: .medium))
                    .foregroundStyle(.white)
            }
            Button { model.togglePlay() } label: {
                Image(systemName: model.isPlaying ? "pause.fill" : "play.fill")
                    .font(.system(size: 42, weight: .bold))
                    .foregroundStyle(.white)
                    .frame(width: 76, height: 76)
                    .background(.white.opacity(0.18))
                    .clipShape(Circle())
            }
            Button { model.skip(by: 10) } label: {
                Image(systemName: "goforward.10")
                    .font(.system(size: 34, weight: .medium))
                    .foregroundStyle(.white)
            }
            if canGoNextEpisode {
                Button { onNextEpisode?() } label: {
                    Image(systemName: "forward.end.fill")
                        .font(.system(size: 28, weight: .medium))
                        .foregroundStyle(.white)
                }
            }
        }
    }

    private var bottomBar: some View {
        VStack(spacing: 8) {
            GeometryReader { geo in
                let width = geo.size.width
                let fraction = model.duration > 0 ? min(max(model.position / model.duration, 0), 1) : 0
                ZStack(alignment: .leading) {
                    Capsule().fill(.white.opacity(0.25)).frame(height: 4)
                    Capsule().fill(MovieMaxTheme.cyan).frame(width: width * fraction, height: 4)
                    Circle()
                        .fill(.white)
                        .frame(width: 14, height: 14)
                        .offset(x: max(width * fraction - 7, 0))
                }
                .frame(maxHeight: .infinity)
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            model.beginScrubbing()
                            let f = min(max(value.location.x / max(width, 1), 0), 1)
                            model.position = model.duration * f
                        }
                        .onEnded { value in
                            let f = min(max(value.location.x / max(width, 1), 0), 1)
                            model.seekFromTap(fraction: f)
                            model.scrubbing = false
                        }
                )
            }
            .frame(height: 28)

            HStack {
                Text(format(model.position))
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.white.opacity(0.85))
                Spacer()
                Text(format(max(model.duration - model.position, 0)))
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.white.opacity(0.85))
            }
        }
        .padding(.bottom, 8)
    }

    private func chipButton(_ title: String, icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: icon)
                .font(.caption.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(.white.opacity(0.12))
                .clipShape(Capsule())
        }
    }

    @ViewBuilder
    private func playerPickerOverlay(_ kind: PlayerPicker) -> some View {
        ZStack {
            Color.black.opacity(0.55)
                .ignoresSafeArea()
                .contentShape(Rectangle())
                .onTapGesture { picker = nil }
            VStack(spacing: 0) {
                HStack {
                    Text(pickerTitle(kind))
                        .font(.headline)
                        .foregroundStyle(.white)
                    Spacer()
                    Button("Done") { picker = nil }
                        .foregroundStyle(MovieMaxTheme.cyan)
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 14)

                ScrollView {
                    VStack(spacing: 4) {
                        switch kind {
                        case .quality:
                            ForEach(sources) { source in
                                pickerRow(source.qualityLabel, selected: source.id == selected?.id) {
                                    applyQuality(source)
                                }
                            }
                        case .subtitles:
                            subtitleSizeControls
                            if model.selectedSubtitleCrossProvider {
                                Text("\(model.selectedSubtitle) comes from a different provider — timing may not match this video.")
                                    .font(.caption)
                                    .foregroundStyle(MovieMaxTheme.grayText)
                                    .multilineTextAlignment(.leading)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .padding(.horizontal, 14)
                                    .padding(.bottom, 8)
                            }
                            ForEach(model.subtitleOptions, id: \.self) { option in
                                pickerRow(option, selected: option == model.selectedSubtitle) {
                                    picker = nil
                                    model.selectSubtitle(option)
                                }
                            }
                        case .audio:
                            ForEach(model.audioOptions, id: \.self) { option in
                                pickerRow(option, selected: option == model.selectedAudio) {
                                    picker = nil
                                    model.selectAudio(option)
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.bottom, 20)
                }
            }
            .frame(maxWidth: 420)
            .frame(maxHeight: 360)
            .background(MovieMaxTheme.surface)
            .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
            .padding(24)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .ignoresSafeArea()
        .contentShape(Rectangle())
    }

    private var subtitleSizeControls: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Subtitle size")
                .font(.caption.weight(.semibold))
                .foregroundStyle(MovieMaxTheme.grayText)
            HStack(spacing: 8) {
                ForEach(SubtitleSize.allCases) { size in
                    Button {
                        playback.subtitleSize = size
                    } label: {
                        Text(size.title)
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                            .minimumScaleFactor(0.75)
                            .foregroundStyle(playback.subtitleSize == size ? .black : .white)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 8)
                            .frame(maxWidth: .infinity)
                            .background(
                                playback.subtitleSize == size
                                    ? MovieMaxTheme.cyan
                                    : Color.white.opacity(0.08)
                            )
                            .clipShape(Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
        .padding(.horizontal, 14)
        .padding(.top, 6)
        .padding(.bottom, 12)
    }

    private func applyQuality(_ source: VideoSource) {
        picker = nil
        model.isBuffering = true
        model.controlsVisible = true
        model.player.pause()
        Task { @MainActor in
            await Task.yield()
            try? await Task.sleep(nanoseconds: 50_000_000)
            onSelectSource(source)
        }
    }

    private func pickerTitle(_ kind: PlayerPicker) -> String {
        switch kind {
        case .quality: return "Quality"
        case .subtitles: return "Subtitles"
        case .audio: return "Audio"
        }
    }

    private func pickerRow(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Text(title).foregroundStyle(.white)
                Spacer()
                if selected {
                    Image(systemName: "checkmark").foregroundStyle(MovieMaxTheme.cyan)
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 12)
            .background(selected ? MovieMaxTheme.cyan.opacity(0.12) : Color.clear)
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    private func format(_ seconds: Double) -> String {
        guard seconds.isFinite else { return "0:00" }
        let total = Int(seconds.rounded())
        let h = total / 3600
        let m = (total % 3600) / 60
        let s = total % 60
        if h > 0 { return String(format: "%d:%02d:%02d", h, m, s) }
        return String(format: "%d:%02d", m, s)
    }
}

/// White text with black letter shadow/outline — no caption box background.
/// Used for both sidecar and embedded subtitles so every track looks the same.
private struct OutlinedSubtitleLabel: View {
    let text: String
    var fontSize: CGFloat = 22

    var body: some View {
        Text(text)
            .font(.system(size: fontSize, weight: .semibold))
            .foregroundStyle(.white)
            .multilineTextAlignment(.center)
            .shadow(color: .black.opacity(0.95), radius: 1.2, x: 0, y: 1)
            .shadow(color: .black, radius: 0, x: 1, y: 0)
            .shadow(color: .black, radius: 0, x: -1, y: 0)
            .shadow(color: .black, radius: 0, x: 0, y: 1)
            .shadow(color: .black, radius: 0, x: 0, y: -1)
            .shadow(color: .black.opacity(0.7), radius: 3, x: 0, y: 2)
    }
}

private struct EpisodePickerSheet: View {
    let seasons: [SeasonInfo]
    let currentSeason: Int
    let currentEpisode: Int
    let onSelect: (Int, Int) -> Void
    let onClose: () -> Void

    @State private var selectedSeason: Int

    init(
        seasons: [SeasonInfo],
        currentSeason: Int,
        currentEpisode: Int,
        onSelect: @escaping (Int, Int) -> Void,
        onClose: @escaping () -> Void
    ) {
        self.seasons = seasons
        self.currentSeason = currentSeason
        self.currentEpisode = currentEpisode
        self.onSelect = onSelect
        self.onClose = onClose
        let initial = seasons.contains(where: { $0.season == currentSeason })
            ? currentSeason
            : (seasons.first?.season ?? 1)
        _selectedSeason = State(initialValue: initial)
    }

    private var episodeCount: Int {
        seasons.first(where: { $0.season == selectedSeason })?.episodeCount
            ?? seasons.first(where: { $0.season == selectedSeason })?.episodes.count
            ?? 0
    }

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 12) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(seasons, id: \.season) { season in
                            Button {
                                selectedSeason = season.season
                            } label: {
                                Text("Season \(season.season)")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(selectedSeason == season.season ? .black : .white)
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 8)
                                    .background(selectedSeason == season.season ? Color.white : MovieMaxTheme.surface)
                                    .clipShape(Capsule())
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal)
                }
                ScrollView {
                    LazyVStack(spacing: 8) {
                        if episodeCount > 0 {
                            ForEach(1...episodeCount, id: \.self) { episode in
                                let playing = selectedSeason == currentSeason && episode == currentEpisode
                                Button {
                                    onSelect(selectedSeason, episode)
                                } label: {
                                    HStack {
                                        Text("Episode \(episode)")
                                            .foregroundStyle(playing ? MovieMaxTheme.cyan : .white)
                                            .fontWeight(playing ? .bold : .regular)
                                        Spacer()
                                        if playing {
                                            Text("Playing")
                                                .font(.caption.weight(.bold))
                                                .foregroundStyle(MovieMaxTheme.cyan)
                                        }
                                    }
                                    .padding(14)
                                    .background(playing ? MovieMaxTheme.cyan.opacity(0.15) : MovieMaxTheme.surface)
                                    .clipShape(RoundedRectangle(cornerRadius: 8))
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                    .padding(.horizontal)
                    .padding(.bottom, 24)
                }
            }
            .background(MovieMaxTheme.background.ignoresSafeArea())
            .navigationTitle("Episodes")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Done", action: onClose)
                }
            }
        }
    }
}
