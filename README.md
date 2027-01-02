# MovieMax

MovieMax is a pair of native streaming clients built around a simple idea: open the app, find something good, and press play. There is no MovieMax account to create and no MovieMax server in the middle. Catalog data comes from TMDB, streams are resolved on the device, and your list, watch history, and playback progress stay with you.

Both clients live in this one repository:

| Folder | App | Built with |
| --- | --- | --- |
| [`ios/`](ios/) | MovieMax for iPhone, iPad, and Mac | SwiftUI, AVKit |
| [`tv/`](tv/) | MovieMax for Android TV and Google TV | Kotlin, Leanback, Media3 |

The two apps are separate on purpose. Each one uses the player, focus handling, and UI patterns that feel right on its platform instead of sharing a cross-platform layer. What they share is the name, the catalog, the live-sports sources, and the same local-first approach.

## Download

Prebuilt binaries are on the [Releases](https://github.com/omerekelly/MovieMax/releases) page:

- **Android TV / Google TV** — `MovieMax-TV-<version>.apk` (Android 8.0+, works on arm64 and 32-bit devices).
- **Mac** — `MovieMax-macOS-<version>.zip` (Mac Catalyst, ad-hoc signed). On first launch, right-click the app and choose **Open**, or allow it under **System Settings → Privacy & Security**.
- **iPhone / iPad** — build from source with Xcode using the instructions below.

Release builds do not bundle a TMDB API key. After installing, add your own key in the app:

- **Android TV:** **Profile → TMDB API key**
- **Mac / iPhone / iPad:** **Profile → Settings → TMDB API key**

## Screenshots

<p align="center">
  <img src="docs/screenshots/ios-home.png" width="240" alt="MovieMax home screen on iPhone">
  &nbsp;&nbsp;
  <img src="docs/screenshots/ios-live.png" width="240" alt="MovieMax live sports on iPhone">
</p>
<p align="center"><sub>iPhone: home and live sports</sub></p>

<p align="center">
  <img src="docs/screenshots/mac-home.png" width="620" alt="MovieMax running on Mac">
</p>
<p align="center"><sub>Mac Catalyst</sub></p>

<p align="center">
  <img src="docs/screenshots/tv-home.png" width="410" alt="MovieMax home screen on Android TV">
  &nbsp;&nbsp;
  <img src="docs/screenshots/tv-live.png" width="410" alt="MovieMax live sports on Android TV">
</p>
<p align="center"><sub>Android TV: home and live sports</sub></p>

## What you get

### Browse

Both apps open straight into a catalog powered by TMDB. You can search, browse categories and filters, open details with cast and artwork, and find something to watch without signing in anywhere.

### Watch

Movies and series play in the platform's native player: AVPlayer on Apple devices and Media3 ExoPlayer on Android TV. Streams and their required request headers are resolved directly on the device through the source clients for CJ/Shegu, VixSrc, VidNest, and MovieBox/Lookr. Nothing is proxied through a MovieMax backend. Subtitles are matched to the active source where possible, and tracks from another provider are clearly tagged so mismatched timing is less likely.

### Live sports

Live sports are put together from SportyTV, TheMemeTV, Fawa, ScoreSwiss, and FawaNews. For football, MovieMax checks FawaNews first for the full schedule and falls back to ScoreSwiss when FawaNews has no fixtures. This also works without any backend dependency.

### Playback that fits the device

On iPhone, iPad, and Mac, downloaded subtitles and embedded HLS captions share one outlined style and a saved size setting: Small, Medium, Large, or Extra Large. On Mac Catalyst, the player gets out of the way by hiding the window title, toolbar, and tab chrome, while a persistent back button stays within reach above loading, picker, and video states.

On Android TV, the whole interface is built for a D-pad and a couch. You get quality and subtitle selection, next/previous episode, seek and resume, and automatic selection of English subtitles when they are available.

### Your stuff stays yours

My List, watch history, playback progress, the local profile, caches, and Android TV home channels all stay on the device. There are no MovieMax accounts and no server sync. The TV app also fits into Leanback with launcher support, global search, voice search, Assistant aliases, and home-screen channels.

## A few practical notes

- MovieMax does not host or distribute media. Streams and playback metadata come from third-party services at runtime, and those services can change, rate-limit, or disappear without notice.
- You need your own TMDB API key to load catalog data. No keys are included in this repository or the prebuilt releases, and the apps still build without one. You can paste your key into the app at runtime, or supply it at build time as described below.
- The iOS, iPad, and Mac builds share the bundle ID `com.vgt.moviemax`. The TV app uses `com.vgt.moviemax.tv`.
- If you installed an older pre-rename TV build, the new package installs alongside it instead of upgrading it. Local data from the old package is not migrated.

## Configure TMDB

Grab a free API key from [TMDB](https://www.themoviedb.org/settings/api). Keep it in a local file that git ignores, or enter it inside the app after launch. A key saved in the app is stored only on that device and overrides any build-time key.

For the Apple apps, copy the example config and add your key:

```bash
cd ios
cp Config.local.xcconfig.example Config.local.xcconfig
```

```xcconfig
TMDB_API_KEY = your_tmdb_api_key_here
```

For the TV app, add your key to `tv/local.properties`:

```properties
sdk.dir=/path/to/Android/sdk
TMDB_API_KEY=your_tmdb_api_key_here
```

You can also skip `local.properties` for a single build and pass `-PTMDB_API_KEY=your_tmdb_api_key_here` to Gradle. Similarly, `ios/Config.local.xcconfig` is ignored, and a command-line `TMDB_API_KEY=...` overrides it for Xcode builds.

## Build the Apple apps

You will need Xcode 15 or later, iOS 17.0+, and macOS 14.0+ for the Mac Catalyst build.

```bash
cd ios
open MovieMax.xcodeproj
```

Pick an iPhone or iPad simulator, a signed-in device, or **My Mac (Mac Catalyst)**. For a physical device or signed Mac build, choose your own team under **Signing & Capabilities** and change the bundle identifier if needed. The project does not ship with a development team.

Prefer the command line?

```bash
cd ios

# iOS Simulator
xcodebuild -scheme MovieMax \
  -destination 'generic/platform=iOS Simulator' build

# Mac Catalyst
xcodebuild -scheme MovieMax \
  -destination 'platform=macOS,variant=Mac Catalyst' build
```

The Mac build installs like any other app:

```bash
cp -R ~/Library/Developer/Xcode/DerivedData/MovieMax-*/Build/Products/Debug-maccatalyst/MovieMax.app /Applications/
open /Applications/MovieMax.app
```

`SheguClient` loads its WebAssembly helper from the upstream API at runtime. The binary is not redistributed here.

## Build the TV app

You will need the Android SDK (compile SDK 36.1), JDK 17 or later, and an Android TV or Google TV device or emulator running Android 8.0+ (API 26+). Android Studio works too; the commands below assume the SDK location is set.

```bash
cd tv

# Debug build
./gradlew assembleDebug -PTMDB_API_KEY=your_tmdb_api_key_here

# Release build
./gradlew assembleRelease -PTMDB_API_KEY=your_tmdb_api_key_here
```

Gradle writes one APK per ABI under `app/build/outputs/apk/`. Most modern TVs use `arm64-v8a`:

```bash
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

Release builds use your own keystore when `tv/keystore.properties` exists. Copy `tv/keystore.properties.example` as a starting point. `keystore.properties`, `*.jks`, and `*.keystore` are ignored by git. Without a keystore file, release builds fall back to the debug keystore so they are easy to sideload; use a real key for anything you distribute.

## Repository layout

```text
MovieMax/
├── README.md
├── LICENSE
├── ios/
│   ├── Config.xcconfig
│   ├── Config.local.xcconfig.example
│   ├── MovieMax.xcodeproj/
│   └── MovieMax/
│       ├── App/          Config, theme, navigation, playback settings
│       ├── Data/         TMDB browse, library, downloads, recommendations
│       ├── Stream/       CJ/Shegu, VixSrc, VidNest, MovieBox/Lookr, player glue
│       ├── Live/         FawaNews, ScoreSwiss, SportyTV, TheMemeTV, Fawa
│       ├── Features/     SwiftUI screens
│       └── Assets.xcassets/
└── tv/
    ├── app/
    │   ├── build.gradle.kts
    │   └── src/main/
    │       ├── AndroidManifest.xml
    │       ├── java/com/vgt/moviemax/tv/
    │       └── res/
    ├── gradle/libs.versions.toml
    └── gradlew
```

A couple of useful starting points:

- `ios/MovieMax/App/Config.swift` reads the TMDB key from the generated Info.plist, and `ios/MovieMax/Data/TmdbBrowseClient.swift` handles catalog requests.
- `ios/MovieMax/Live/FawaNewsClient.swift` and `ios/MovieMax/Stream/WatchRepository.swift` cover live fixtures and playback source resolution.
- `tv/app/src/main/java/com/vgt/moviemax/tv/HomeContentManager.kt` and `TmdbBrowseClient.kt` build the TV home and browse experience from TMDB.
- `tv/app/src/main/java/com/vgt/moviemax/tv/FawaNewsClient.kt` and `PlaybackVideoFragment.kt` cover TV fixtures and playback.

## Third-party services and attribution

This product uses the TMDB API but is not endorsed or certified by TMDB. Poster images and metadata are provided by [TMDB](https://www.themoviedb.org/). Playback metadata and streams are resolved from third-party services at runtime; MovieMax does not host or distribute media. Availability and terms of those services are outside this project's control.

## Disclaimer

MovieMax is an independent client and is not affiliated with TMDB, Apple, Google, or any streaming provider. You are responsible for complying with the laws and terms that apply where you are, and for using the apps only with content you are authorized to access.

## License

MovieMax is available under the [MIT License](LICENSE).
