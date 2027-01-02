package com.vgt.moviemax.tv

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.leanback.app.VideoSupportFragment
import androidx.leanback.app.VideoSupportFragmentGlueHost
import androidx.leanback.media.PlaybackTransportControlGlue
import androidx.leanback.widget.Action
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.PlaybackControlsRow
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL
import kotlin.math.max

/** Handles video playback with media controls. */
class PlaybackVideoFragment : VideoSupportFragment() {

    private lateinit var mTransportControlGlue: MoviePlaybackGlue
    private lateinit var playerAdapter: HeaderMediaPlayerAdapter
    private lateinit var currentMovie: Movie
    private var subtitleView: TextView? = null
    private var currentCaption: MovieCaption? = null
    private var currentAudioTrack: MovieAudioTrack? = null
    private var preferredAudioKey: String? = null
    private var subtitleCues: List<SubtitleCue> = emptyList()
    private var preferredCaptionLanguage: String? = null
    private val failedSourceUrls = mutableSetOf<String>()
    private val failedSourceKeys = mutableSetOf<String>()
    private var playbackBuffering = false
    private var lastProgressSyncSeconds = -1
    private var autoAdvancingToNextEpisode = false
    private var wasPlayingBeforePause = false
    private var refreshStreamInProgress = false
    private var lastStreamRefreshAtMs = 0L
    private var liveProxyFallbackUrl: String? = null
    private var selectedQualityResolution: String? = null
    private var selectedQualityProvider: String? = null
    private var alternateSourcesJob: Job? = null
    private var alternateSourcesKey: String? = null
    private var prefetchedNext: PrefetchedEpisode? = null
    private var prefetchJob: Job? = null
    private var prefetchInFlightTarget: EpisodeTarget? = null
    private var skipNextOverlay: View? = null
    private var skipNextButton: Button? = null
    private var skipNextMeta: TextView? = null
    private var skipNextTitle: TextView? = null
    private var skipNextDismissedForEpisode: EpisodeTarget? = null
    private var skipNextVisibleFor: EpisodeTarget? = null
    private var playerChromeTitle: TextView? = null
    private var playerChromeLogo: ImageView? = null
    private var playerChromeMeta: TextView? = null
    private var playerChromeScrim: View? = null
    private var episodeLoadingBanner: TextView? = null
    private var playerSheetOverlay: ViewGroup? = null
    private var playerSheetTitle: TextView? = null
    private var playerSheetList: LinearLayout? = null
    private var skipNextCountdownSeconds: Int = -1
    private var periodicCallbacksActive = false
    private val skipNextCountdownRunnable = object : Runnable {
        override fun run() {
            if (!isAdded) return
            refreshSkipNextCountdown()
            skipNextButton?.postDelayed(this, 400L)
        }
    }
    private val clearSubtitleRunnable = Runnable {
        subtitleView?.text = ""
        subtitleView?.visibility = View.GONE
    }
    private val bufferingControlsSuppressRunnable = object : Runnable {
        override fun run() {
            if (!isAdded || !periodicCallbacksActive) return
            if (playbackBuffering) {
                hideControlsOverlay(false)
                view?.postDelayed(this, BUFFERING_CONTROLS_SUPPRESS_INTERVAL_MS)
            }
        }
    }
    private val bufferingControlsStartRunnable = Runnable {
        if (!isAdded || !periodicCallbacksActive) return@Runnable
        if (playbackBuffering) {
            hideControlsOverlay(false)
            view?.postDelayed(bufferingControlsSuppressRunnable, BUFFERING_CONTROLS_SUPPRESS_INTERVAL_MS)
        }
    }
    private val subtitlePollRunnable = object : Runnable {
        override fun run() {
            if (!isAdded || !periodicCallbacksActive) return
            if (currentCaption != null && isEmbeddedHlsCaption(currentCaption!!)) {
                showSubtitleText(playerAdapter.currentCueText())
            } else {
                renderSubtitleAt(playerAdapter.currentPosition)
            }
            subtitleView?.postDelayed(this, 500L)
        }
    }
    private val progressSyncRunnable = object : Runnable {
        override fun run() {
            if (!isAdded || !periodicCallbacksActive) return
            syncWatchProgressIfNeeded(force = false)
            maybePrefetchNextEpisode()
            view?.postDelayed(this, WATCH_PROGRESS_SYNC_INTERVAL_MS)
        }
    }
    private val prefetchCheckRunnable = object : Runnable {
        override fun run() {
            if (!isAdded || !periodicCallbacksActive) return
            maybePrefetchNextEpisode()
            updateSkipNextPrompt()
            view?.postDelayed(this, NEXT_EPISODE_PREFETCH_CHECK_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val movie = activity?.intent?.getSerializableExtra(DetailsActivity.MOVIE) as? Movie
        if (movie == null) {
            Toast.makeText(context, "Video unavailable", Toast.LENGTH_SHORT).show()
            activity?.finish()
            return
        }
        currentMovie = movie

        val glueHost = VideoSupportFragmentGlueHost(this@PlaybackVideoFragment)
        playerAdapter = HeaderMediaPlayerAdapter(requireContext())
        playerAdapter.setRepeatAction(PlaybackControlsRow.RepeatAction.INDEX_NONE)
        playerAdapter.setTimedTextListener { text ->
            showSubtitleText(text)
        }
        playerAdapter.setBufferingStateListener { isBuffering ->
            view?.post {
                if (currentMovie.isLiveStream) {
                    handleBufferingControlsState(isBuffering)
                }
                if (!isBuffering) {
                    showEpisodeLoadingBanner(false)
                }
            }
        }
        playerAdapter.setPlaybackErrorListener {
            view?.post { handlePlaybackFailure() }
        }
        playerAdapter.setPlaybackStalledListener {
            view?.post { handlePlaybackStalled() }
        }
        playerAdapter.setPlaybackCompletedListener {
            view?.post { handlePlaybackCompleted() }
        }
        playerAdapter.setQueuedNextStartedListener {
            view?.post { handleQueuedNextEpisodeStarted() }
        }
        playerAdapter.setAudioTracksChangedListener {
            view?.post {
                syncCurrentAudioFromPlayer()
                if (::mTransportControlGlue.isInitialized) {
                    mTransportControlGlue.updateTrackActions()
                    updateGlueMetadata()
                }
            }
        }

        mTransportControlGlue = MoviePlaybackGlue()
        mTransportControlGlue.host = glueHost
        updateGlueMetadata()
        mTransportControlGlue.isSeekEnabled = !currentMovie.isLiveStream
        mTransportControlGlue.playWhenPrepared()

        val videoUrl = currentMovie.videoUrl
        if (videoUrl.isNullOrBlank()) {
            Toast.makeText(context, "Video unavailable", Toast.LENGTH_SHORT).show()
            activity?.finish()
            return
        }
        startInitialPlayback()
    }

    private fun startInitialPlayback() {
        if (currentMovie.isLiveStream && SportyTvClient.isSportyMatch(currentMovie)) {
            liveProxyFallbackUrl = currentMovie.videoUrl
            showStatusBanner(getString(R.string.playback_status_reconnecting))
            lifecycleScope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    SportyTvClient.resolvePlayback(requireContext(), currentMovie)
                }
                if (!isAdded) return@launch
                if (resolved != null) {
                    currentMovie.videoUrl = resolved.url
                    currentMovie.streamHeaders = HashMap(resolved.headers)
                }
                bindPlaybackSource(playWhenPrepared = true)
                showEpisodeLoadingBanner(false)
            }
            return
        }
        if (currentMovie.isLiveStream && FawaClient.isFawaMovie(currentMovie)) {
            showStatusBanner(getString(R.string.playback_status_reconnecting))
            lifecycleScope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    resolveFawaPlayback()
                }
                if (!isAdded) return@launch
                applyFawaPlayback(resolved)
                bindPlaybackSource(playWhenPrepared = true)
                showEpisodeLoadingBanner(false)
            }
            return
        }
        bindPlaybackSource(playWhenPrepared = true)
    }

    private fun bindPlaybackSource(playWhenPrepared: Boolean) {
        val videoUrl = currentMovie.videoUrl ?: return
        playerAdapter.setDataSource(
            Uri.parse(videoUrl),
            currentMovie.streamHeaders,
            startPositionMs = currentMovie.watchProgressSeconds.toLong().coerceAtLeast(0L) * 1000L,
            playWhenPrepared = playWhenPrepared,
            isLiveStream = currentMovie.isLiveStream,
            isHlsSource = currentMovie.isCurrentSourceHls(),
            subtitles = currentMovie.playbackSubtitles(),
        )
        applyExpectedDuration()
        if (currentMovie.isLiveStream) {
            hideControlsOverlay(false)
        }
        autoSelectEnglishSubtitle()
        applyPreferredAudio()
        subtitleView?.post(subtitlePollRunnable)
        if (!currentMovie.isLiveStream) {
            rememberCurrentSourcePreference()
            parseQualityHeight(selectedQualityResolution.orEmpty())?.let { height ->
                playerAdapter.setMaxVideoHeight(height)
            }
            prefetchAlternateSources()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        installSubtitleOverlay(view)
        installPlayerChromeOverlay(view)
        updateGlueMetadata()
        if (currentMovie.isLiveStream) {
            hideControlsOverlay(false)
        }
        setPlayerChromeVisible(isControlsOverlayVisible)
        startPeriodicCallbacks()
    }

    override fun showControlsOverlay(runAnimation: Boolean) {
        super.showControlsOverlay(runAnimation)
        setPlayerChromeVisible(true)
    }

    override fun hideControlsOverlay(runAnimation: Boolean) {
        super.hideControlsOverlay(runAnimation)
        setPlayerChromeVisible(false)
    }

    override fun onVideoSizeChanged(videoWidth: Int, videoHeight: Int) {
        val root = view ?: return
        if (videoWidth <= 0 || videoHeight <= 0 || root.width <= 0 || root.height <= 0) return

        val screenWidth = root.width
        val screenHeight = root.height
        val params = surfaceView.layoutParams

        if (screenWidth * videoHeight > videoWidth * screenHeight) {
            params.width = screenWidth
            params.height = screenWidth * videoHeight / videoWidth
        } else {
            params.height = screenHeight
            params.width = screenHeight * videoWidth / videoHeight
        }

        if (params is FrameLayout.LayoutParams) {
            params.gravity = Gravity.CENTER
        }
        surfaceView.layoutParams = params
    }

    override fun onPause() {
        wasPlayingBeforePause = ::playerAdapter.isInitialized && playerAdapter.isPlaying
        syncWatchProgressIfNeeded(force = true)
        stopPeriodicCallbacks()
        super.onPause()
        mTransportControlGlue.pause()
    }

    override fun onResume() {
        super.onResume()
        if (activity?.isFinishing != true) {
            startPeriodicCallbacks()
        }
        if (wasPlayingBeforePause && ::playerAdapter.isInitialized) {
            playerAdapter.play()
        }
    }

    override fun onDestroy() {
        if (::mTransportControlGlue.isInitialized) {
            mTransportControlGlue.host = null
        }
        super.onDestroy()
    }

    override fun onDestroyView() {
        highQualityFallbackJob?.cancel()
        highQualityFallbackJob = null
        stopPeriodicCallbacks()
        if (::playerAdapter.isInitialized) {
            playerAdapter.pause()
        }
        subtitleView?.removeCallbacks(clearSubtitleRunnable)
        subtitleView?.removeCallbacks(subtitlePollRunnable)
        view?.removeCallbacks(progressSyncRunnable)
        view?.removeCallbacks(prefetchCheckRunnable)
        clearPrefetchState()
        hideSkipNextPrompt(requestFocusElsewhere = false)
        skipNextOverlay = null
        skipNextButton = null
        skipNextMeta = null
        skipNextTitle = null
        playerChromeTitle = null
        playerChromeLogo = null
        playerChromeMeta = null
        playerChromeScrim = null
        episodeLoadingBanner = null
        playerSheetOverlay = null
        playerSheetTitle = null
        playerSheetList = null
        syncWatchProgressIfNeeded(force = true)
        view?.removeCallbacks(bufferingControlsStartRunnable)
        view?.removeCallbacks(bufferingControlsSuppressRunnable)
        subtitleView = null
        super.onDestroyView()
    }

    private fun startPeriodicCallbacks() {
        if (!isAdded || periodicCallbacksActive) return
        periodicCallbacksActive = true
        val root = view ?: return
        root.removeCallbacks(progressSyncRunnable)
        root.removeCallbacks(prefetchCheckRunnable)
        root.removeCallbacks(bufferingControlsStartRunnable)
        root.removeCallbacks(bufferingControlsSuppressRunnable)
        root.postDelayed(progressSyncRunnable, WATCH_PROGRESS_SYNC_INTERVAL_MS)
        root.postDelayed(prefetchCheckRunnable, NEXT_EPISODE_PREFETCH_CHECK_INTERVAL_MS)
        subtitleView?.removeCallbacks(subtitlePollRunnable)
        subtitleView?.post(subtitlePollRunnable)
    }

    private fun stopPeriodicCallbacks() {
        periodicCallbacksActive = false
        view?.removeCallbacks(progressSyncRunnable)
        view?.removeCallbacks(prefetchCheckRunnable)
        view?.removeCallbacks(bufferingControlsStartRunnable)
        view?.removeCallbacks(bufferingControlsSuppressRunnable)
        subtitleView?.removeCallbacks(subtitlePollRunnable)
        subtitleView?.removeCallbacks(clearSubtitleRunnable)
        skipNextButton?.removeCallbacks(skipNextCountdownRunnable)
    }

    private fun handleBufferingControlsState(isBuffering: Boolean) {
        val root = view ?: return
        playbackBuffering = isBuffering
        root.removeCallbacks(bufferingControlsStartRunnable)
        root.removeCallbacks(bufferingControlsSuppressRunnable)

        if (isBuffering) {
            root.postDelayed(bufferingControlsStartRunnable, BUFFERING_CONTROLS_START_DELAY_MS)
        } else {
            hideControlsOverlay(false)
            root.postDelayed({ hideControlsOverlay(false) }, BUFFERING_CONTROLS_RECOVERY_HIDE_DELAY_MS)
        }
    }

    private fun installSubtitleOverlay(root: View) {
        val container = root as? ViewGroup ?: return
        if (subtitleView != null) return
        subtitleView = TextView(requireContext()).apply {
            text = ""
            visibility = View.GONE
            setTextColor(Color.WHITE)
            setShadowLayer(10f, 2f, 2f, Color.BLACK)
            textSize = 32f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 3
            setPadding(48, 12, 48, 12)
        }

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            leftMargin = 96
            rightMargin = 96
            bottomMargin = 96
        }

        container.addView(subtitleView, params)
        subtitleView?.post(subtitlePollRunnable)
        installSkipNextOverlay(container)
    }

    private fun installSkipNextOverlay(container: ViewGroup) {
        if (skipNextOverlay != null) return
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val panel = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isFocusable = false
            isClickable = false
            setPadding(dp(28), dp(22), dp(28), dp(22))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(ContextCompat.getColor(requireContext(), R.color.scrim_heavy))
                setStroke(dp(2), ContextCompat.getColor(requireContext(), R.color.brand_primary))
            }
            elevation = dp(8).toFloat()
        }

        val title = TextView(requireContext()).apply {
            text = getString(R.string.playback_skip_next_title)
            setTextColor(ContextCompat.getColor(requireContext(), R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        skipNextTitle = title
        skipNextMeta = TextView(requireContext()).apply {
            setTextColor(ContextCompat.getColor(requireContext(), R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(16))
        }
        skipNextButton = Button(requireContext()).apply {
            text = getString(R.string.playback_skip_next_button)
            isFocusable = true
            isFocusableInTouchMode = true
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(ContextCompat.getColor(requireContext(), R.color.button_primary_text))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(ContextCompat.getColor(requireContext(), R.color.button_primary_bg))
            }
            setPadding(dp(28), dp(14), dp(28), dp(14))
            setOnClickListener { skipToNextEpisodeFromPrompt() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                        dismissSkipNextPrompt()
                        true
                    }
                    else -> false
                }
            }
            onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                val bg = view.background as? GradientDrawable ?: return@OnFocusChangeListener
                if (hasFocus) {
                    bg.setColor(ContextCompat.getColor(requireContext(), R.color.brand_primary))
                    setTextColor(Color.WHITE)
                } else {
                    bg.setColor(ContextCompat.getColor(requireContext(), R.color.button_primary_bg))
                    setTextColor(ContextCompat.getColor(requireContext(), R.color.button_primary_text))
                }
            }
        }

        panel.addView(title)
        panel.addView(skipNextMeta)
        panel.addView(skipNextButton)
        panel.alpha = 0f
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        ).apply {
            rightMargin = dp(48)
            bottomMargin = dp(120)
        }
        container.addView(panel, params)
        skipNextOverlay = panel
    }

    private fun updateSkipNextPrompt() {
        if (!::currentMovie.isInitialized || !::playerAdapter.isInitialized) return
        val target = resolveAdjacentEpisode(1)
        if (target == null || currentMovie.isLiveStream || (currentMovie.subjectType ?: 1) == 1) {
            hideSkipNextPrompt(requestFocusElsewhere = false)
            return
        }
        if (skipNextDismissedForEpisode == target) {
            hideSkipNextPrompt(requestFocusElsewhere = false)
            return
        }
        if (!shouldOfferSkipNext()) {
            hideSkipNextPrompt(requestFocusElsewhere = false)
            return
        }

        ensureSkipNextOverlay()
        skipNextMeta?.text = getString(
            R.string.playback_skip_next_episode_format,
            target.season,
            target.episode,
        )
        val overlay = skipNextOverlay ?: return
        val newlyShown = overlay.visibility != View.VISIBLE || skipNextVisibleFor != target
        if (newlyShown) {
            overlay.visibility = View.VISIBLE
            overlay.alpha = 0f
            overlay.translationY = 24f
            overlay.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .start()
            hideControlsOverlay(false)
            skipNextButton?.post {
                skipNextButton?.requestFocus()
            }
            skipNextButton?.removeCallbacks(skipNextCountdownRunnable)
            skipNextButton?.post(skipNextCountdownRunnable)
        } else if (skipNextButton?.hasFocus() != true && !isControlsOverlayVisible) {
            skipNextButton?.requestFocus()
        }
        skipNextVisibleFor = target
        refreshSkipNextCountdown()
    }

    private fun refreshSkipNextCountdown() {
        if (!::playerAdapter.isInitialized) return
        val durationMs = playerAdapter.duration
        val positionMs = playerAdapter.currentPosition
        if (durationMs <= 0L || positionMs < 0L) return
        val remainingSec = ((durationMs - positionMs) / 1000L).toInt().coerceAtLeast(0)
        if (remainingSec == skipNextCountdownSeconds) return
        skipNextCountdownSeconds = remainingSec
        val button = skipNextButton ?: return
        button.text = if (remainingSec in 1..15) {
            getString(R.string.playback_skip_next_countdown, remainingSec)
        } else {
            getString(R.string.playback_skip_next_button)
        }
    }

    private fun shouldOfferSkipNext(): Boolean {
        val durationMs = playerAdapter.duration
        val positionMs = playerAdapter.currentPosition
        if (durationMs <= 0L || positionMs < 0L) return false
        val remainingMs = durationMs - positionMs
        if (remainingMs <= SKIP_NEXT_LAST_SECONDS_MS) return true

        val lastCueEnd = subtitleCues.maxOfOrNull { it.endMs } ?: return false
        // After the last spoken/subtitle dialog, during the credits window.
        return positionMs > lastCueEnd && remainingMs <= SKIP_NEXT_AFTER_DIALOG_WINDOW_MS
    }

    private fun ensureSkipNextOverlay() {
        val root = view as? ViewGroup ?: return
        if (skipNextOverlay == null) {
            installSkipNextOverlay(root)
        }
    }

    private fun skipToNextEpisodeFromPrompt() {
        val target = resolveAdjacentEpisode(1) ?: return
        hideSkipNextPrompt(requestFocusElsewhere = false)
        skipNextDismissedForEpisode = null
        playEpisode(target.season, target.episode, fromAutoAdvance = true)
    }

    private fun dismissSkipNextPrompt() {
        skipNextVisibleFor?.let { skipNextDismissedForEpisode = it }
        hideSkipNextPrompt(requestFocusElsewhere = true)
    }

    private fun hideSkipNextPrompt(requestFocusElsewhere: Boolean) {
        skipNextButton?.removeCallbacks(skipNextCountdownRunnable)
        skipNextCountdownSeconds = -1
        val overlay = skipNextOverlay
        if (overlay != null && overlay.visibility == View.VISIBLE) {
            overlay.animate()
                .alpha(0f)
                .translationY(16f)
                .setDuration(160L)
                .withEndAction {
                    overlay.visibility = View.GONE
                    overlay.alpha = 1f
                    overlay.translationY = 0f
                }
                .start()
        } else {
            overlay?.visibility = View.GONE
        }
        skipNextVisibleFor = null
        if (requestFocusElsewhere) {
            view?.requestFocus()
        }
    }

    private fun resetSkipNextForNewEpisode() {
        skipNextDismissedForEpisode = null
        hideSkipNextPrompt(requestFocusElsewhere = false)
    }

    private fun showSubtitleText(text: String?) {
        subtitleView?.post {
            subtitleView?.removeCallbacks(clearSubtitleRunnable)
            if (text.isNullOrBlank()) {
                subtitleView?.text = ""
                subtitleView?.visibility = View.GONE
            } else {
                subtitleView?.text = text
                subtitleView?.visibility = View.VISIBLE
                subtitleView?.postDelayed(clearSubtitleRunnable, 4_000L)
            }
        }
    }

    private fun installPlayerChromeOverlay(root: View) {
        val container = root as? ViewGroup ?: return
        if (playerChromeTitle != null) return
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        playerChromeScrim = View(requireContext()).apply {
            background = ContextCompat.getDrawable(requireContext(), R.drawable.player_chrome_scrim)
            visibility = View.GONE
            alpha = 0f
            isFocusable = false
            isClickable = false
        }
        container.addView(
            playerChromeScrim,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(180),
                Gravity.TOP,
            ),
        )

        playerChromeTitle = TextView(requireContext()).apply {
            setTextColor(ContextCompat.getColor(requireContext(), R.color.text_primary))
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.type_player_chrome),
            )
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(8f, 1f, 2f, Color.BLACK)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
            alpha = 0f
            isFocusable = false
        }
        playerChromeLogo = ImageView(requireContext()).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_START
            maxHeight = dp(64)
            visibility = View.GONE
            alpha = 0f
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        playerChromeMeta = TextView(requireContext()).apply {
            setTextColor(ContextCompat.getColor(requireContext(), R.color.text_secondary))
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.type_player_meta),
            )
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(8f, 1f, 2f, Color.BLACK)
            maxLines = 2
            gravity = Gravity.END
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
            alpha = 0f
            isFocusable = false
        }
        episodeLoadingBanner = TextView(requireContext()).apply {
            text = getString(R.string.playback_loading_episode)
            setTextColor(ContextCompat.getColor(requireContext(), R.color.text_primary))
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.type_body),
            )
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(ContextCompat.getColor(requireContext(), R.color.scrim_heavy))
                setStroke(dp(1), ContextCompat.getColor(requireContext(), R.color.brand_primary))
            }
            visibility = View.GONE
            alpha = 0f
            isFocusable = false
        }

        container.addView(
            playerChromeTitle,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = dp(48)
                topMargin = dp(36)
                rightMargin = dp(360)
            }
        )
        container.addView(
            playerChromeLogo,
            FrameLayout.LayoutParams(
                dp(280),
                dp(64),
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = dp(48)
                topMargin = dp(28)
                rightMargin = dp(360)
            }
        )
        container.addView(
            playerChromeMeta,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                rightMargin = dp(48)
                topMargin = dp(40)
                leftMargin = dp(360)
            }
        )
        container.addView(
            episodeLoadingBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL or Gravity.TOP,
            ).apply {
                topMargin = dp(96)
            },
        )
    }

    private fun setPlayerChromeVisible(visible: Boolean) {
        val hasLogo = ::currentMovie.isInitialized && !currentMovie.logoUrl.isNullOrBlank()
        val views = listOfNotNull(playerChromeScrim, playerChromeLogo, playerChromeTitle, playerChromeMeta)
        views.forEach { view ->
            view.animate().cancel()
            if (visible) {
                if (view === playerChromeTitle && hasLogo) return@forEach
                if (view === playerChromeLogo && !hasLogo) return@forEach
                view.visibility = View.VISIBLE
                view.animate().alpha(1f).setDuration(180L).start()
            } else {
                view.animate()
                    .alpha(0f)
                    .setDuration(160L)
                    .withEndAction {
                        if (!isControlsOverlayVisible) {
                            view.visibility = View.GONE
                        }
                    }
                    .start()
            }
        }
    }

    private fun showStatusBanner(message: String, autoHideMs: Long = 0L) {
        ensurePlayerChromeInstalled()
        val banner = episodeLoadingBanner ?: return
        banner.animate().cancel()
        banner.removeCallbacks(hideStatusBannerRunnable)
        banner.text = message
        banner.visibility = View.VISIBLE
        banner.animate().alpha(1f).setDuration(160L).start()
        if (autoHideMs > 0L) {
            banner.postDelayed(hideStatusBannerRunnable, autoHideMs)
        } else {
            banner.postDelayed(hideStatusBannerRunnable, STATUS_BANNER_FALLBACK_HIDE_MS)
        }
    }

    private val hideStatusBannerRunnable = Runnable {
        showEpisodeLoadingBanner(false)
    }

    private fun showEpisodeLoadingBanner(show: Boolean) {
        ensurePlayerChromeInstalled()
        val banner = episodeLoadingBanner ?: return
        banner.animate().cancel()
        banner.removeCallbacks(hideStatusBannerRunnable)
        if (show) {
            banner.text = getString(R.string.playback_loading_episode)
            banner.visibility = View.VISIBLE
            banner.animate().alpha(1f).setDuration(160L).start()
        } else {
            banner.animate()
                .alpha(0f)
                .setDuration(160L)
                .withEndAction { banner.visibility = View.GONE }
                .start()
        }
    }

    private fun ensurePlayerChromeInstalled() {
        val root = view ?: return
        if (playerChromeTitle == null) {
            installPlayerChromeOverlay(root)
        }
    }

    private fun updateGlueMetadata() {
        // Keep Leanback's built-in title/subtitle empty — we render chrome ourselves.
        mTransportControlGlue.title = null
        mTransportControlGlue.subtitle = null

        playerChromeTitle?.text = currentMovie.displayTitle()
        ImageRequests.bindTitleLogo(
            this,
            currentMovie.logoUrl,
            playerChromeLogo,
            playerChromeTitle,
        )
        playerChromeMeta?.text = buildPlayerChromeMeta()
        mTransportControlGlue.updateTrackActions()
    }

    private fun buildPlayerChromeMeta(): String {
        return buildString {
            if (currentMovie.isLiveStream) {
                append("LIVE")
                currentMovie.studio?.takeIf { it.isNotBlank() }?.let {
                    append("  ·  ")
                    append(it)
                }
                return@buildString
            }
            val year = currentMovie.releaseDate
                ?.take(4)
                ?.takeIf { it.length == 4 && it.all(Char::isDigit) }
            if (!year.isNullOrBlank()) append(year)
            val quality = currentMovie.videoSources
                .firstOrNull { source ->
                    source.url == currentMovie.videoUrl &&
                        (selectedQualityProvider.isNullOrBlank() ||
                            source.provider.equals(selectedQualityProvider, ignoreCase = true)) &&
                        (selectedQualityResolution.isNullOrBlank() ||
                            source.resolution.equals(selectedQualityResolution, ignoreCase = true))
                }
                ?: currentMovie.videoSources.firstOrNull { it.url == currentMovie.videoUrl }
            if (quality != null) {
                if (isNotEmpty()) append("  ·  ")
                append(quality.qualityLabel())
            }
            if ((currentMovie.subjectType ?: 1) != 1 && currentMovie.currentEpisode > 0) {
                if (isNotEmpty()) append("  ·  ")
                append("S${currentMovie.currentSeason} E${currentMovie.currentEpisode}")
            }
            currentCaption?.let {
                if (isNotEmpty()) append("  ·  ")
                append(it.languageName)
            }
            currentAudioTrack?.let {
                if (isNotEmpty()) append("  ·  ")
                append(it.languageName)
            }
        }
    }

    private fun switchSource(source: MovieVideoSource) {
        val resumePosition = playerAdapter.currentPosition.takeIf { it > 0 } ?: 0L
        selectedQualityResolution = source.resolution
        selectedQualityProvider = source.provider
        // Manual pick: clear burn lists so a failed 4K lock cannot poison Auto/1080 on the
        // same CJ/VX master URL.
        failedSourceUrls.remove(source.url)
        failedSourceKeys.removeAll { it.startsWith("${source.url}|") }
        highQualityFallbackJob?.cancel()

        currentMovie = currentMovie.copy(
            videoUrl = source.url,
            streamHeaders = source.headers
        )
        val qualityHeight = parseQualityHeight(source.resolution)
        val isHls = source.isM3u8 || urlLooksLikeHls(source.url)

        // Always reprepare for HLS quality changes. setDataSource no-ops on the same master
        // URL (CJ/VX share one URL for every rung); height-only switches leave a broken 4K
        // decoder state and make every other rung look dead.
        val applied = playerAdapter.setDataSource(
            Uri.parse(source.url),
            source.headers,
            resumePosition,
            playWhenPrepared = true,
            isLiveStream = currentMovie.isLiveStream,
            isHlsSource = isHls,
            subtitles = currentMovie.playbackSubtitles(),
        )
        if (!applied) {
            playerAdapter.reopenCurrentSource(
                positionMs = resumePosition,
                uri = Uri.parse(source.url),
                headers = source.headers,
            )
        }
        if (isHls) {
            playerAdapter.setMaxVideoHeight(qualityHeight)
            scheduleHighQualityFallback(qualityHeight)
        }
        applyPreferredSubtitle()
        applyPreferredAudio()
        updateGlueMetadata()
        applyExpectedDuration()
    }

    /** If 4K never becomes ready on this TV SoC, step down without burning the master URL. */
    private var highQualityFallbackJob: Job? = null
    private fun scheduleHighQualityFallback(qualityHeight: Int?) {
        highQualityFallbackJob?.cancel()
        if (qualityHeight == null || qualityHeight < 2160) return
        highQualityFallbackJob = lifecycleScope.launch {
            delay(8_000L)
            if (!isAdded) return@launch
            val stillLockedTo4k = parseQualityHeight(selectedQualityResolution.orEmpty())
                ?.let { it >= 2160 } == true
            if (!stillLockedTo4k) return@launch
            if (playerAdapter.isPrepared && playerAdapter.isPlaying) return@launch

            showStatusBanner(getString(R.string.playback_status_trying_stream), autoHideMs = 2_500L)
            val lower = currentMovie.videoSources
                .filter { source ->
                    source.url == currentMovie.videoUrl &&
                        (selectedQualityProvider.isNullOrBlank() ||
                            source.provider.equals(selectedQualityProvider, ignoreCase = true)) &&
                        (
                            source.resolution.equals("auto", ignoreCase = true) ||
                                (source.qualityHeight() ?: 0) in 1 until 2160
                            )
                }
                .maxByOrNull { source ->
                    if (source.resolution.equals("auto", ignoreCase = true)) 1_080
                    else source.qualityHeight() ?: 0
                }
            if (lower != null) {
                switchSource(lower)
            } else {
                selectedQualityResolution = "1080"
                playerAdapter.setMaxVideoHeight(1080)
                val url = currentMovie.videoUrl ?: return@launch
                playerAdapter.reopenCurrentSource(
                    positionMs = playerAdapter.currentPosition.coerceAtLeast(0L),
                    uri = Uri.parse(url),
                    headers = currentMovie.streamHeaders,
                )
            }
        }
    }

    private fun tryFallbackSource(): Boolean {
        if (currentMovie.isLiveStream || currentMovie.videoSources.isEmpty()) return false

        val currentUrl = currentMovie.videoUrl ?: return false
        fun qualityRank(source: MovieVideoSource): Int = source.qualityHeight() ?: 0
        fun sourceKey(source: MovieVideoSource): String =
            "${source.url}|${source.provider.lowercase()}|${source.resolution.lowercase()}"

        val failedSource = currentMovie.videoSources.firstOrNull { source ->
            source.url == currentUrl &&
                (selectedQualityProvider.isNullOrBlank() ||
                    source.provider.equals(selectedQualityProvider, ignoreCase = true)) &&
                (selectedQualityResolution.isNullOrBlank() ||
                    source.resolution.equals(selectedQualityResolution, ignoreCase = true))
        } ?: currentMovie.videoSources.firstOrNull { it.url == currentUrl }

        val failedProvider = failedSource?.provider.orEmpty()
            .ifBlank { selectedQualityProvider.orEmpty() }
        val failedHeight = failedSource?.qualityHeight()
            ?: parseQualityHeight(selectedQualityResolution.orEmpty())
        failedSource?.let { failedSourceKeys.add(sourceKey(it)) }

        // CJ / VixSrc: all qualities share one master URL. A failed 2160 lock must
        // step down on the same URL — never blacklist the master or every CJ rung dies.
        val sameUrlCandidates = currentMovie.videoSources.filter { source ->
            source.url == currentUrl &&
                sourceKey(source) !in failedSourceKeys &&
                (failedProvider.isBlank() ||
                    source.provider.equals(failedProvider, ignoreCase = true))
        }
        val lowerRung = sameUrlCandidates
            .filter { source ->
                val height = source.qualityHeight()
                when {
                    failedHeight == null -> source.resolution.equals("auto", ignoreCase = true)
                    height == null -> true // Auto under a failed explicit lock
                    else -> height < failedHeight
                }
            }
            .maxByOrNull(::qualityRank)
        if (lowerRung != null) {
            showStatusBanner(getString(R.string.playback_status_trying_stream), autoHideMs = 2_500L)
            switchSource(lowerRung)
            return true
        }

        // Auto-only master (or last labeled rung): drop the height cap and retry same URL.
        if (failedHeight != null && failedHeight > 720) {
            val nextCap = when {
                failedHeight > 1080 -> 1080
                failedHeight > 720 -> 720
                else -> 480
            }
            showStatusBanner(getString(R.string.playback_status_trying_stream), autoHideMs = 2_500L)
            selectedQualityResolution = nextCap.toString()
            playerAdapter.setMaxVideoHeight(nextCap)
            playerAdapter.reopenCurrentSource(
                positionMs = playerAdapter.currentPosition.coerceAtLeast(0L),
                uri = Uri.parse(currentUrl),
                headers = currentMovie.streamHeaders,
            )
            return true
        }

        // Only now treat the URL itself as dead and move to another provider/URL.
        failedSourceUrls.add(currentUrl)
        val remaining = currentMovie.videoSources.filter { source ->
            source.url != currentUrl &&
                source.url !in failedSourceUrls &&
                sourceKey(source) !in failedSourceKeys
        }
        if (remaining.isEmpty()) return false
        val sameProvider = remaining.filter { source ->
            failedProvider.isBlank() || source.provider.equals(failedProvider, ignoreCase = true)
        }
        val fallbackSource = sameProvider.maxByOrNull(::qualityRank)
            ?: remaining.maxByOrNull(::qualityRank)
            ?: return false

        showStatusBanner(getString(R.string.playback_status_trying_stream), autoHideMs = 2_500L)
        switchSource(fallbackSource)
        return true
    }

    private fun handlePlaybackFailure() {
        if (currentMovie.isLiveStream) {
            if (tryFawaProxyFallback()) return
            refreshLiveStreamAndResume()
            return
        }
        if (tryFallbackSource()) return
        refreshStreamAndResume(getString(R.string.playback_status_interrupted))
    }

    private fun handlePlaybackStalled() {
        if (currentMovie.isLiveStream) {
            if (tryFawaProxyFallback()) return
            refreshLiveStreamAndResume()
            return
        }
        reopenCurrentVodSource()
    }

    private fun reopenCurrentVodSource() {
        val url = currentMovie.videoUrl ?: return
        if (refreshStreamInProgress) return
        val now = System.currentTimeMillis()
        if (now - lastStreamRefreshAtMs < STREAM_REFRESH_COOLDOWN_MS) return
        lastStreamRefreshAtMs = now
        showStatusBanner(getString(R.string.playback_status_reconnecting))
        playerAdapter.reopenCurrentSource(
            positionMs = playerAdapter.currentPosition.coerceAtLeast(0L),
            uri = Uri.parse(url),
            headers = currentMovie.streamHeaders,
        )
    }

    private fun resolveFawaPlayback(): FawaClient.ResolvedPlayback? {
        val matchId = currentMovie.subjectId
        val refreshed = matchId?.let { id ->
            ScoreSwissClient.fetchMatches().firstOrNull { it.id == id }
        }
        return when {
            refreshed != null && FawaClient.isFawaMatch(refreshed) ->
                FawaClient.resolvePlayback(refreshed)
            else -> FawaClient.resolvePlayback(currentMovie)
        }
    }

    private fun applyFawaPlayback(resolved: FawaClient.ResolvedPlayback?) {
        if (resolved == null) return
        liveProxyFallbackUrl = resolved.fallbackUrl
        currentMovie.videoUrl = resolved.url
        currentMovie.streamHeaders = HashMap(resolved.headers)
    }

    private fun tryFawaProxyFallback(): Boolean {
        if (!FawaClient.isFawaMovie(currentMovie)) return false
        val fallback = liveProxyFallbackUrl?.trim().orEmpty()
        val current = currentMovie.videoUrl.orEmpty()
        if (fallback.isBlank() || fallback == current || FawaClient.isProxiedUrl(current)) {
            return false
        }
        liveProxyFallbackUrl = null
        showStatusBanner(getString(R.string.playback_status_trying_stream), autoHideMs = 2_500L)
        currentMovie.videoUrl = fallback
        playerAdapter.reopenCurrentSource(
            positionMs = 0L,
            uri = Uri.parse(fallback),
            headers = currentMovie.streamHeaders,
        )
        return true
    }

    private fun refreshLiveStreamAndResume() {
        if (refreshStreamInProgress) return
        val now = System.currentTimeMillis()
        if (now - lastStreamRefreshAtMs < STREAM_REFRESH_COOLDOWN_MS) return
        lastStreamRefreshAtMs = now
        refreshStreamInProgress = true
        showStatusBanner(getString(R.string.playback_status_reconnecting))
        lifecycleScope.launch {
            try {
                if (!isAdded) return@launch
                val sporty = if (SportyTvClient.isSportyMatch(currentMovie)) {
                    withContext(Dispatchers.IO) {
                        SportyTvClient.resolvePlayback(requireContext(), currentMovie)
                    }
                } else {
                    null
                }
                val fawa = if (sporty == null && FawaClient.isFawaMovie(currentMovie)) {
                    withContext(Dispatchers.IO) { resolveFawaPlayback() }
                } else {
                    null
                }
                if (!isAdded) return@launch
                when {
                    fawa != null -> {
                        applyFawaPlayback(fawa)
                        playerAdapter.reopenCurrentSource(
                            positionMs = 0L,
                            uri = Uri.parse(fawa.url),
                            headers = fawa.headers,
                        )
                    }
                    sporty != null -> {
                        currentMovie.videoUrl = sporty.url
                        currentMovie.streamHeaders = HashMap(sporty.headers)
                        playerAdapter.reopenCurrentSource(
                            positionMs = 0L,
                            uri = Uri.parse(sporty.url),
                            headers = sporty.headers,
                        )
                    }
                    else -> {
                        val fallbackUrl = liveProxyFallbackUrl ?: currentMovie.videoUrl
                        if (!fallbackUrl.isNullOrBlank()) {
                            currentMovie.videoUrl = fallbackUrl
                            playerAdapter.reopenCurrentSource(
                                positionMs = 0L,
                                uri = Uri.parse(fallbackUrl),
                                headers = currentMovie.streamHeaders,
                            )
                        } else {
                            showStatusBanner("Unable to resume live stream", autoHideMs = 3_000L)
                        }
                    }
                }
            } finally {
                refreshStreamInProgress = false
            }
        }
    }

    private fun refreshStreamAndResume(message: String) {
        if (currentMovie.isLiveStream || refreshStreamInProgress) return
        val now = System.currentTimeMillis()
        if (now - lastStreamRefreshAtMs < STREAM_REFRESH_COOLDOWN_MS) return
        lastStreamRefreshAtMs = now

        val resumePositionMs = playerAdapter.currentPosition.coerceAtLeast(0L)

        refreshStreamInProgress = true
        showStatusBanner(message)
        lifecycleScope.launch {
            try {
                val refreshed = HomeContentManager.fetchPlayableMovie(
                    requireContext(),
                    currentMovie,
                    preferredProvider = selectedQualityProvider,
                )
                if (refreshed == null || refreshed.videoUrl.isNullOrBlank()) {
                    showStatusBanner("Unable to resume playback", autoHideMs = 3_000L)
                    return@launch
                }

                failedSourceUrls.clear()
                failedSourceKeys.clear()
                val source = preferredPlaybackSource(refreshed)
                    ?: refreshed.videoSources.firstOrNull { it.url == refreshed.videoUrl }
                    ?: refreshed.videoSources.firstOrNull()
                currentMovie = refreshed.copy(
                    videoUrl = source?.url ?: refreshed.videoUrl,
                    streamHeaders = source?.headers?.let { HashMap(it) } ?: refreshed.streamHeaders,
                )
                rememberCurrentSourcePreference()
                val url = currentMovie.videoUrl!!
                playerAdapter.reopenCurrentSource(
                    positionMs = resumePositionMs,
                    uri = Uri.parse(url),
                    headers = source?.headers ?: refreshed.streamHeaders,
                )
                applyPreferredSubtitle()
                applyPreferredAudio()
                updateGlueMetadata()
                applyExpectedDuration()
                showEpisodeLoadingBanner(false)
                prefetchAlternateSources()
            } finally {
                refreshStreamInProgress = false
            }
        }
    }

    private fun applyExpectedDuration() {
        if (!::playerAdapter.isInitialized) return
        val isSeries = (currentMovie.subjectType ?: 1) != 1
        val fromMovieSeconds = if (isSeries) {
            // Show-level durationSeconds is not the episode length.
            currentMovie.watchDurationSeconds.takeIf { it > 0 }
        } else {
            listOfNotNull(
                currentMovie.durationSeconds?.takeIf { it > 0 },
                currentMovie.watchDurationSeconds.takeIf { it > 0 },
            ).maxOrNull()
        } ?: 0
        val fromPlayerSeconds = (playerAdapter.duration / 1000L).toInt().takeIf { it > 0 } ?: 0
        val expectedMs = maxOf(fromMovieSeconds, fromPlayerSeconds).toLong() * 1000L
        if (expectedMs > 0L) {
            playerAdapter.setExpectedDurationMs(expectedMs)
        } else {
            playerAdapter.setExpectedDurationMs(0L)
        }
    }

    private fun Movie.isCurrentSourceHls(): Boolean {
        val source = videoSources.firstOrNull { it.url == videoUrl }
        return source?.isM3u8 == true || urlLooksLikeHls(videoUrl.orEmpty())
    }

    private fun urlLooksLikeHls(url: String): Boolean {
        if (url.isBlank()) return false
        val decoded = try {
            java.net.URLDecoder.decode(url, Charsets.UTF_8.name())
        } catch (_: Exception) {
            url
        }.lowercase()
        return decoded.contains(".m3u8") ||
            decoded.contains("mpegurl") ||
            decoded.contains("application/x-mpegurl")
    }

    private fun rememberCurrentSourcePreference() {
        val source = currentMovie.videoSources.firstOrNull { it.url == currentMovie.videoUrl }
            ?: currentMovie.videoSources.firstOrNull()
            ?: return
        if (selectedQualityProvider.isNullOrBlank()) {
            selectedQualityProvider = source.provider.takeIf { it.isNotBlank() }
        }
        if (selectedQualityResolution.isNullOrBlank()) {
            selectedQualityResolution = source.resolution
        }
    }

    private fun preferredPlaybackSource(movie: Movie): MovieVideoSource? {
        return HomeContentManager.selectPreferredSource(
            movie.videoSources,
            selectedQualityProvider,
            selectedQualityResolution,
        )
    }

    private fun Movie.withPreferredPlaybackSource(): Movie {
        val source = preferredPlaybackSource(this) ?: return this
        return copy(
            videoUrl = source.url,
            streamHeaders = source.headers?.let { HashMap(it) },
        )
    }

    private fun Movie.plusAlternateSources(
        extras: HomeContentManager.AlternatePlaybackSources,
    ): Movie {
        if (extras.sources.isEmpty() && extras.captions.isEmpty()) return this
        val existingUrls = videoSources.map { it.url }.toSet()
        val newSources = extras.sources.filter { it.url !in existingUrls }
        if (newSources.isEmpty() && extras.captions.isEmpty()) return this
        val mergedCaptions = ArrayList(this.captions)
        val seen = mergedCaptions.map {
            it.url.ifBlank { "${it.language.lowercase()}|${it.languageName.lowercase()}" }
        }.toMutableSet()
        extras.captions.forEach { caption ->
            val key = caption.url.ifBlank {
                "${caption.language.lowercase()}|${caption.languageName.lowercase()}"
            }
            if (seen.add(key)) mergedCaptions.add(caption)
        }
        return copy(videoSources = ArrayList(videoSources + newSources), captions = mergedCaptions)
    }

    private fun playbackSourceKey(movie: Movie): String {
        return listOf(
            movie.subjectId.orEmpty(),
            movie.tmdbId?.toString().orEmpty(),
            movie.currentSeason.toString(),
            movie.currentEpisode.toString(),
        ).joinToString("|")
    }

    private fun prefetchAlternateSources() {
        if (!::currentMovie.isInitialized || currentMovie.isLiveStream) return
        val hasShegu = currentMovie.videoSources.any {
            it.provider.equals(MovieVideoSource.PROVIDER_SHEGU, ignoreCase = true)
        }
        val hasVixSrc = currentMovie.videoSources.any {
            it.provider.equals(MovieVideoSource.PROVIDER_VIXSRC, ignoreCase = true)
        }
        val hasVidNest = currentMovie.videoSources.any {
            it.provider.equals(MovieVideoSource.PROVIDER_VIDNEST, ignoreCase = true)
        }
        val hasMovieBox = currentMovie.videoSources.any {
            it.provider.equals(MovieVideoSource.PROVIDER_MOVIEBOX, ignoreCase = true)
        }
        if (hasShegu && hasVixSrc && hasVidNest && hasMovieBox && currentMovie.captions.isNotEmpty()) return

        val key = playbackSourceKey(currentMovie)
        if (alternateSourcesJob?.isActive == true && alternateSourcesKey == key) return
        alternateSourcesJob?.cancel()
        alternateSourcesKey = key
        val snapshot = currentMovie
        val appContext = requireContext().applicationContext
        alternateSourcesJob = lifecycleScope.launch {
            HomeContentManager.fetchAlternateSources(appContext, snapshot) { partial ->
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    if (playbackSourceKey(currentMovie) != key) return@withContext
                    applyAlternateSources(partial)
                }
            }
        }
    }

    private fun applyAlternateSources(extras: HomeContentManager.AlternatePlaybackSources) {
        if (extras.sources.isEmpty() && extras.captions.isEmpty()) return
        val existingUrls = currentMovie.videoSources.map { it.url }.toSet()
        val newSources = extras.sources.filter { it.url !in existingUrls }
        if (newSources.isEmpty() && extras.captions.isEmpty()) return

        val captions = ArrayList(currentMovie.captions)
        val seenCaptionKeys = captions.map {
            it.url.ifBlank { "${it.language.lowercase()}|${it.languageName.lowercase()}" }
        }.toMutableSet()
        extras.captions.forEach { caption ->
            val captionKey = caption.url.ifBlank {
                "${caption.language.lowercase()}|${caption.languageName.lowercase()}"
            }
            if (seenCaptionKeys.add(captionKey)) captions.add(caption)
        }

        currentMovie = currentMovie.copy(
            videoSources = ArrayList(currentMovie.videoSources + newSources),
            captions = captions,
        )
        if (::mTransportControlGlue.isInitialized) {
            mTransportControlGlue.updateTrackActions()
            updateGlueMetadata()
        }
        maybeApplyEnglishFromMergedCaptions()
    }

    private fun currentPlaybackProvider(): String {
        return selectedQualityProvider?.takeIf { it.isNotBlank() }
            ?: currentMovie.videoSources.firstOrNull { it.url == currentMovie.videoUrl }?.provider
            ?: currentMovie.videoSources.firstOrNull()?.provider.orEmpty()
    }

    private fun showQualitySelector() {
        val sources = currentMovie.videoSources.sortedWith(
            compareBy<MovieVideoSource> { MovieVideoSource.providerRank(it.provider) }
                .thenByDescending { source ->
                    if (source.resolution.equals("auto", ignoreCase = true)) 10_000
                    else source.qualityHeight() ?: 0
                }
                .thenByDescending { it.size },
        )
        if (sources.isEmpty()) return
        val selectedIndex = sources.indexOfFirst { source ->
            source.url == currentMovie.videoUrl &&
                (selectedQualityResolution.isNullOrBlank() ||
                    source.resolution.equals(selectedQualityResolution, ignoreCase = true)) &&
                (selectedQualityProvider.isNullOrBlank() ||
                    source.provider.equals(selectedQualityProvider, ignoreCase = true))
        }.let { match ->
            if (match >= 0) match else sources.indexOfFirst { it.url == currentMovie.videoUrl }
                .coerceAtLeast(0)
        }
        showPlayerOptionSheet(
            title = getString(R.string.playback_sheet_quality),
            options = sources.map { it.qualityLabel() },
            selectedIndex = selectedIndex,
        ) { index ->
            sources.getOrNull(index)?.let { switchSource(it) }
        }
    }

    private fun parseQualityHeight(resolution: String): Int? {
        if (resolution.equals("auto", ignoreCase = true)) return null
        val lower = resolution.lowercase()
        if (lower.contains("4k") || lower.contains("uhd")) return 2160
        return resolution.toIntOrNull()
            ?: Regex("(\\d{3,4})").find(resolution)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun showSubtitleSelector() {
        val provider = currentPlaybackProvider()
        val options = listOf<MovieCaption?>(null) + selectableCaptions()
        val labels = options.map { caption ->
            caption?.sheetLabel(provider) ?: getString(R.string.playback_subtitle_off)
        }
        val selectedIndex = options.indexOfFirst { option ->
            captionsMatch(option, currentCaption)
        }.let { if (it >= 0) it else 0 }

        showPlayerOptionSheet(
            title = getString(R.string.playback_sheet_subtitles),
            options = labels,
            selectedIndex = selectedIndex,
        ) { index ->
            currentCaption = options[index]
            preferredCaptionLanguage = currentCaption?.preferenceKey() ?: CAPTION_PREF_OFF
            loadSubtitleTrack(currentCaption)
            updateGlueMetadata()
        }
    }

    private fun selectableCaptions(): List<MovieCaption> {
        val provider = currentPlaybackProvider()
        val captions = currentMovie.captions
        val own = captions.filter { caption ->
            val sameProvider = caption.provider.isBlank() ||
                provider.isBlank() ||
                caption.provider.equals(provider, ignoreCase = true)
            val embeddedOk = !isEmbeddedHlsCaption(caption) ||
                provider.equals(MovieVideoSource.PROVIDER_VIXSRC, ignoreCase = true)
            sameProvider && embeddedOk
        }
        val extras = captions.filter { caption ->
            !isEmbeddedHlsCaption(caption) &&
                caption.provider.isNotBlank() &&
                !caption.provider.equals(provider, ignoreCase = true) &&
                own.none { existing -> sameCaptionLanguage(existing, caption) }
        }
        return (own + extras).sortedWith(
            compareBy<MovieCaption> { it.isForcedSubtitle() }
                .thenBy { it.languageName.lowercase() },
        )
    }

    private fun sameCaptionLanguage(left: MovieCaption, right: MovieCaption): Boolean {
        if (left.isEnglishSubtitle() && right.isEnglishSubtitle()) return true
        return left.language.equals(right.language, ignoreCase = true) && left.language.isNotBlank()
    }

    private fun MovieCaption.sheetLabel(currentProvider: String): String {
        val name = languageName.ifBlank { language.ifBlank { "Subtitle" } }
        val code = providerDisplayName()
        if (code != null &&
            currentProvider.isNotBlank() &&
            !provider.equals(currentProvider, ignoreCase = true)
        ) {
            return "$name · $code"
        }
        return name
    }

    private fun showAudioSelector() {
        val tracks = availableAudioTracks()
        if (tracks.size <= 1) {
            Toast.makeText(context, getString(R.string.playback_audio_unavailable), Toast.LENGTH_SHORT).show()
            return
        }
        val selected = currentAudioTrack
            ?: tracks.firstOrNull { it.isDefault }
            ?: tracks.firstOrNull { it.preferenceKey() == preferredAudioKey }
            ?: tracks.first()
        showPlayerOptionSheet(
            title = getString(R.string.playback_sheet_audio),
            options = tracks.map { it.languageName },
            selectedIndex = tracks.indexOfFirst { audioTracksMatch(it, selected) }.coerceAtLeast(0),
        ) { index ->
            selectAudioTrack(tracks[index])
        }
    }

    private fun availableAudioTracks(): List<MovieAudioTrack> {
        val fromPlayer = playerAdapter.getAudioTracks().map { track ->
            MovieAudioTrack(
                language = track.language,
                languageName = track.label,
                isDefault = track.selected,
            )
        }
        if (fromPlayer.isNotEmpty()) return fromPlayer
        val provider = currentPlaybackProvider()
        if (provider.isNotBlank() &&
            !provider.equals(MovieVideoSource.PROVIDER_VIXSRC, ignoreCase = true)
        ) {
            return emptyList()
        }
        return currentMovie.audioTracks
    }

    private fun selectAudioTrack(track: MovieAudioTrack) {
        currentAudioTrack = track
        preferredAudioKey = track.preferenceKey()
        playerAdapter.selectAudioTrack(track.language, track.languageName)
        updateGlueMetadata()
    }

    private fun syncCurrentAudioFromPlayer() {
        if (preferredAudioKey != null) {
            val preferred = availableAudioTracks().firstOrNull {
                it.preferenceKey().equals(preferredAudioKey, ignoreCase = true)
            }
            if (preferred != null) {
                currentAudioTrack = preferred
                return
            }
        }
        val selected = playerAdapter.getAudioTracks().firstOrNull { it.selected } ?: return
        currentAudioTrack = MovieAudioTrack(
            language = selected.language,
            languageName = selected.label,
            isDefault = true,
        )
        preferredAudioKey = currentAudioTrack?.preferenceKey()
    }

    private fun applyPreferredAudio() {
        val preferredKey = preferredAudioKey ?: return
        val track = availableAudioTracks().firstOrNull {
            it.preferenceKey().equals(preferredKey, ignoreCase = true)
        } ?: return
        selectAudioTrack(track)
    }

    private fun audioTracksMatch(option: MovieAudioTrack, selected: MovieAudioTrack?): Boolean {
        if (selected == null) return false
        return option.preferenceKey().equals(selected.preferenceKey(), ignoreCase = true) ||
            option.languageName.equals(selected.languageName, ignoreCase = true)
    }

    private fun MovieAudioTrack.preferenceKey(): String {
        return "${language.lowercase()}|${languageName.lowercase()}"
    }

    private fun showPlayerOptionSheet(
        title: String,
        options: List<String>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit,
    ) {
        ensurePlayerSheetInstalled()
        val sheet = playerSheetOverlay ?: return
        val list = playerSheetList ?: return
        playerSheetTitle?.text = title
        list.removeAllViews()
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val optionIds = IntArray(options.size) { View.generateViewId() }

        options.forEachIndexed { index, label ->
            val option = TextView(requireContext()).apply {
                id = optionIds[index]
                text = label
                isFocusable = true
                isFocusableInTouchMode = true
                isSelected = index == selectedIndex
                setTextColor(ContextCompat.getColor(requireContext(), R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.DEFAULT_BOLD
                background = ContextCompat.getDrawable(requireContext(), R.drawable.player_sheet_option_background)
                setPadding(dp(20), dp(14), dp(20), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(8)
                }
                // Keep D-pad navigation inside the sheet — never escape to the progress bar.
                nextFocusLeftId = id
                nextFocusRightId = id
                nextFocusUpId = if (index == 0) id else optionIds[index - 1]
                nextFocusDownId = if (index == options.lastIndex) id else optionIds[index + 1]
                setOnClickListener {
                    onSelected(index)
                    hidePlayerOptionSheet()
                }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                            hidePlayerOptionSheet()
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (index == 0) true else false
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (index == options.lastIndex) true else false
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                        else -> false
                    }
                }
            }
            list.addView(option)
        }

        hideControlsOverlay(false)
        sheet.alpha = 0f
        sheet.visibility = View.VISIBLE
        sheet.animate().alpha(1f).setDuration(180L).start()
        list.post {
            val focusIndex = selectedIndex.coerceIn(0, (list.childCount - 1).coerceAtLeast(0))
            list.getChildAt(focusIndex)?.requestFocus()
        }
    }

    private fun ensurePlayerSheetInstalled() {
        val container = view as? ViewGroup ?: return
        if (playerSheetOverlay != null) return
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val panel = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isFocusable = false
            isClickable = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            background = ContextCompat.getDrawable(requireContext(), R.drawable.player_sheet_background)
            setPadding(dp(28), dp(24), dp(28), dp(24))
            elevation = dp(10).toFloat()
        }
        playerSheetTitle = TextView(requireContext()).apply {
            setTextColor(ContextCompat.getColor(requireContext(), R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            isFocusable = false
            setPadding(0, 0, 0, dp(16))
        }
        val scroll = android.widget.ScrollView(requireContext()).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(320),
            )
        }
        playerSheetList = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        scroll.addView(
            playerSheetList,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        panel.addView(playerSheetTitle)
        panel.addView(scroll)
        container.addView(
            panel,
            FrameLayout.LayoutParams(
                dp(360),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        playerSheetOverlay = panel
    }

    private fun hidePlayerOptionSheet() {
        val sheet = playerSheetOverlay ?: return
        if (sheet.visibility != View.VISIBLE) return
        sheet.animate()
            .alpha(0f)
            .setDuration(140L)
            .withEndAction {
                sheet.visibility = View.GONE
                sheet.alpha = 1f
            }
            .start()
        view?.requestFocus()
    }

    private fun captionsMatch(option: MovieCaption?, selected: MovieCaption?): Boolean {
        if (option == null && selected == null) return true
        if (option == null || selected == null) return false
        if (option.url.isNotBlank() && option.url == selected.url) return true
        return option.preferenceKey().equals(selected.preferenceKey(), ignoreCase = true) ||
            option.languageName.equals(selected.languageName, ignoreCase = true)
    }

    private fun autoSelectEnglishSubtitle() {
        if (currentCaption != null || preferredCaptionLanguage != null) return
        val englishCaption = selectableCaptions().preferredEnglishCaption(currentPlaybackProvider())
            ?: currentMovie.captions.preferredEnglishCaption(currentPlaybackProvider())
        currentCaption = englishCaption
        preferredCaptionLanguage = englishCaption?.preferenceKey()
        loadSubtitleTrack(englishCaption)
        updateGlueMetadata()
    }

    private fun maybeApplyEnglishFromMergedCaptions() {
        val preferredLanguage = preferredCaptionLanguage
        if (preferredLanguage.equals(CAPTION_PREF_OFF, ignoreCase = true)) return
        if (currentCaption?.isEnglishSubtitle() == true) return
        if (currentCaption != null &&
            preferredLanguage != null &&
            !preferredLanguage.isEnglishLanguageKey()
        ) {
            return
        }
        val englishCaption = selectableCaptions().preferredEnglishCaption(currentPlaybackProvider())
            ?: currentMovie.captions.preferredEnglishCaption(currentPlaybackProvider())
            ?: return
        currentCaption = englishCaption
        if (preferredLanguage == null || preferredLanguage.isEnglishLanguageKey()) {
            preferredCaptionLanguage = englishCaption.preferenceKey()
        }
        loadSubtitleTrack(englishCaption)
        if (::mTransportControlGlue.isInitialized) {
            mTransportControlGlue.updateTrackActions()
            updateGlueMetadata()
        }
    }

    private fun applyPreferredSubtitle() {
        val preferredLanguage = preferredCaptionLanguage
        val pool = selectableCaptions().ifEmpty { currentMovie.captions }
        currentCaption = when {
            preferredLanguage == null -> null
            preferredLanguage.equals(CAPTION_PREF_OFF, ignoreCase = true) -> null
            else -> pool.firstOrNull {
                it.preferenceKey().equals(preferredLanguage, ignoreCase = true)
            } ?: if (preferredLanguage.isEnglishLanguageKey()) {
                pool.preferredEnglishCaption(currentPlaybackProvider())
                    ?: currentMovie.captions.preferredEnglishCaption(currentPlaybackProvider())
            } else {
                pool.firstOrNull {
                    it.language.equals(preferredLanguage, ignoreCase = true) ||
                        it.languageName.equals(preferredLanguage, ignoreCase = true)
                }
            }
        }
        loadSubtitleTrack(currentCaption)
    }

    private fun MovieCaption.isForcedSubtitle(): Boolean {
        return language.startsWith("forced", ignoreCase = true) ||
            languageName.contains("forced", ignoreCase = true)
    }

    private fun MovieCaption.isEnglishSubtitle(): Boolean {
        return language.equals("en", ignoreCase = true) ||
            language.equals("eng", ignoreCase = true) ||
            languageName.contains("english", ignoreCase = true)
    }

    private fun String.isEnglishLanguageKey(): Boolean {
        return equals("en", ignoreCase = true) ||
            equals("eng", ignoreCase = true) ||
            contains("english", ignoreCase = true)
    }

    private fun List<MovieCaption>.preferredEnglishCaption(currentProvider: String = ""): MovieCaption? {
        val englishTracks = filter { it.isEnglishSubtitle() }
        if (englishTracks.isEmpty()) return null
        val fromProvider = if (currentProvider.isNotBlank()) {
            englishTracks.filter {
                it.provider.equals(currentProvider, ignoreCase = true) || it.provider.isBlank()
            }
        } else {
            emptyList()
        }
        val sidecar = englishTracks.filterNot { isEmbeddedHlsCaption(it) }
        return fromProvider.firstOrNull { !it.isForcedSubtitle() }
            ?: sidecar.firstOrNull { !it.isForcedSubtitle() }
            ?: fromProvider.firstOrNull()
            ?: sidecar.firstOrNull()
            ?: englishTracks.firstOrNull { !it.isForcedSubtitle() }
            ?: englishTracks.firstOrNull()
    }

    private fun MovieCaption.preferenceKey(): String {
        if (isForcedSubtitle() && languageName.isNotBlank()) return languageName
        return language.takeIf { it.isNotBlank() } ?: languageName
    }

    private fun loadSubtitleTrack(caption: MovieCaption?) {
        playerAdapter.setSubtitleSource(null)
        subtitleCues = emptyList()
        showSubtitleText(null)

        if (caption == null) {
            playerAdapter.setPreferredSubtitleLanguage(null)
            return
        }

        if (isEmbeddedHlsCaption(caption)) {
            playerAdapter.selectSubtitleTrack(
                language = caption.language,
                label = caption.languageName,
                preferNonForced = !caption.isForcedSubtitle(),
            )
            return
        }

        val subtitleUrl = caption.url
        if (subtitleUrl.isBlank()) {
            playerAdapter.selectSubtitleTrack(
                language = caption.language,
                label = caption.languageName,
                preferNonForced = !caption.isForcedSubtitle(),
            )
            return
        }

        playerAdapter.setPreferredSubtitleLanguage(null)
        lifecycleScope.launch {
            val cues = withContext(Dispatchers.IO) {
                runCatching {
                    parseSubtitleCues(downloadSubtitleText(caption))
                }.getOrDefault(emptyList())
            }
            if (currentCaption?.url == subtitleUrl) {
                subtitleCues = cues
                renderSubtitleAt(playerAdapter.currentPosition)
            }
        }
    }

    private fun downloadSubtitleText(caption: MovieCaption): String {
        val url = caption.url
        if (caption.provider.equals(MovieVideoSource.PROVIDER_DULO, ignoreCase = true) ||
            url.contains("dulo.", ignoreCase = true)
        ) {
            return ""
        }
        return URL(url).readText()
    }

    private fun renderSubtitleAt(positionMs: Long) {
        if (currentCaption != null && isEmbeddedHlsCaption(currentCaption!!)) return
        val cue = subtitleCues.firstOrNull { positionMs in it.startMs..it.endMs }
        showSubtitleText(cue?.text)
    }

    private fun Movie.playbackSubtitles(): List<MovieCaption> {
        // HLS manifest subs are selected via ExoPlayer tracks.
        // Remote SRT/VTT (CJ etc.) must NOT be attached to MediaItem — ExoPlayer fetches them
        // during prepare and can hang forever; we render those via the overlay instead.
        return emptyList()
    }

    private fun isEmbeddedHlsCaption(caption: MovieCaption): Boolean {
        if (caption.provider.equals(MovieVideoSource.PROVIDER_VIXSRC, ignoreCase = true)) {
            return true
        }
        val url = caption.url.lowercase()
        return url.contains(".m3u8") ||
            url.contains("mpegurl") ||
            url.contains("vixsrc.to/playlist") ||
            url.contains("/playlist")
    }

    private fun parseSubtitleCues(rawText: String): List<SubtitleCue> {
        return rawText
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .split(Regex("\n{2,}"))
            .mapNotNull { block ->
                val lines = block.lines()
                    .map { it.trim() }
                    .filter { it.isNotBlank() && !it.equals("WEBVTT", ignoreCase = true) }
                val timeLineIndex = lines.indexOfFirst { it.contains("-->") }
                if (timeLineIndex == -1) return@mapNotNull null

                val timeParts = lines[timeLineIndex].split("-->")
                if (timeParts.size < 2) return@mapNotNull null

                val startMs = parseSubtitleTimestamp(timeParts[0])
                val endMs = parseSubtitleTimestamp(timeParts[1].trim().substringBefore(" "))
                val cueText = lines.drop(timeLineIndex + 1)
                    .joinToString("\n")
                    .replace(Regex("<[^>]+>"), "")
                    .trim()

                if (startMs == null || endMs == null || cueText.isBlank()) {
                    null
                } else {
                    SubtitleCue(startMs, endMs, cueText)
                }
            }
    }

    private fun parseSubtitleTimestamp(value: String): Long? {
        val parts = value.trim().replace(',', '.').split(":")
        if (parts.size < 2) return null

        val secondsParts = parts.last().split(".")
        val seconds = secondsParts.getOrNull(0)?.toLongOrNull() ?: return null
        val millis = secondsParts.getOrNull(1)
            ?.padEnd(3, '0')
            ?.take(3)
            ?.toLongOrNull() ?: 0L
        val minutes = parts.getOrNull(parts.size - 2)?.toLongOrNull() ?: return null
        val hours = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L

        return ((hours * 60 * 60) + (minutes * 60) + seconds) * 1000 + millis
    }

    private fun playAdjacentEpisode(delta: Int, showUnavailableMessage: Boolean = true) {
        val target = resolveAdjacentEpisode(delta)
        if (target == null) {
            return
        }
        playEpisode(target.season, target.episode)
    }

    private fun handlePlaybackCompleted() {
        if (autoAdvancingToNextEpisode || currentMovie.isLiveStream) return
        if ((currentMovie.subjectType ?: 1) == 1) return
        val target = resolveAdjacentEpisode(1)
        if (target == null) {
            return
        }
        // Queued ExoPlayer item handles the handoff via media-item transition.
        if (playerAdapter.hasQueuedNext() && prefetchedNext?.matches(target) == true) {
            autoAdvancingToNextEpisode = true
            syncWatchProgressIfNeeded(force = true)
            return
        }
        autoAdvancingToNextEpisode = true
        syncWatchProgressIfNeeded(force = true)
        playEpisode(target.season, target.episode, fromAutoAdvance = true)
    }

    private fun handleQueuedNextEpisodeStarted() {
        val prefetched = prefetchedNext ?: return
        // ExoPlayer already advanced to the queued item — only refresh metadata/subtitles.
        resetSkipNextForNewEpisode()
        currentCaption = null
        failedSourceUrls.clear()
        failedSourceKeys.clear()
        val preservedSeasons = currentMovie.seasons
        currentMovie = prefetched.movie.copy(
            seasons = prefetched.movie.seasons.takeIf { it.isNotEmpty() }
                ?: ArrayList(preservedSeasons),
        ).withPreferredPlaybackSource()
        rememberCurrentSourcePreference()
        lastProgressSyncSeconds = -1
        applyPreferredSubtitle()
        applyPreferredAudio()
        applyExpectedDuration()
        updateGlueMetadata()
        mTransportControlGlue.updateTrackActions()
        clearPrefetchState(keepQueuedPlayerItem = true)
        autoAdvancingToNextEpisode = false
        prefetchAlternateSources()
        view?.postDelayed({ maybePrefetchNextEpisode() }, 2_000L)
    }

    private fun playEpisode(season: Int, episode: Int, fromAutoAdvance: Boolean = false) {
        val target = EpisodeTarget(season, episode)
        val episodeCount = currentMovie.seasons
            .firstOrNull { it.season == season }
            ?.episodeCount

        val ready = takePrefetchIfMatches(target)
        if (ready != null) {
            playerAdapter.clearQueuedNext()
            applyPlayableEpisode(ready, showLoadingToast = false)
            autoAdvancingToNextEpisode = false
            return
        }

        if (!fromAutoAdvance) {
            showEpisodeLoadingBanner(true)
        }
        clearPrefetchState()
        lifecycleScope.launch {
            val nextMovie = currentMovie.copy(
                videoUrl = null,
                currentSeason = season,
                currentEpisode = episode,
                currentSeasonEpisodeCount = episodeCount,
                videoSources = arrayListOf(),
                captions = arrayListOf()
            )
            val playable = HomeContentManager.fetchPlayableMovie(
                requireContext(),
                nextMovie,
                preferredProvider = selectedQualityProvider,
            )
            val playableMovie = playable
            val playableUrl = playableMovie?.videoUrl
            if (playableMovie == null || playableUrl.isNullOrBlank()) {
                showEpisodeLoadingBanner(false)
                autoAdvancingToNextEpisode = false
                showStatusBanner("Episode unavailable", autoHideMs = 3_000L)
                return@launch
            }

            applyPlayableEpisode(playableMovie, showLoadingToast = false)
            showEpisodeLoadingBanner(false)
            autoAdvancingToNextEpisode = false
        }
    }

    private fun applyPlayableEpisode(playableMovie: Movie, showLoadingToast: Boolean) {
        if (playableMovie.videoUrl.isNullOrBlank() && playableMovie.videoSources.isEmpty()) return
        if (showLoadingToast) {
            showEpisodeLoadingBanner(true)
        }

        resetSkipNextForNewEpisode()
        currentCaption = null
        failedSourceUrls.clear()
        failedSourceKeys.clear()
        val preservedSeasons = currentMovie.seasons
        val ready = playableMovie.copy(
            seasons = playableMovie.seasons.takeIf { it.isNotEmpty() } ?: ArrayList(preservedSeasons),
        ).withPreferredPlaybackSource()
        val playableUrl = ready.videoUrl
        if (playableUrl.isNullOrBlank()) {
            showEpisodeLoadingBanner(false)
            return
        }
        currentMovie = ready
        rememberCurrentSourcePreference()
        lastProgressSyncSeconds = -1
        applyPreferredSubtitle()
        applyPreferredAudio()
        playerAdapter.setDataSource(
            Uri.parse(playableUrl),
            ready.streamHeaders,
            startPositionMs = 0L,
            playWhenPrepared = true,
            isLiveStream = playableMovie.isLiveStream,
            isHlsSource = currentMovie.isCurrentSourceHls(),
            subtitles = currentMovie.playbackSubtitles(),
        )
        applyExpectedDuration()
        updateGlueMetadata()
        mTransportControlGlue.updateTrackActions()
        showEpisodeLoadingBanner(false)
        prefetchAlternateSources()
    }

    private fun maybePrefetchNextEpisode() {
        if (!::currentMovie.isInitialized || !::playerAdapter.isInitialized) return
        if (currentMovie.isLiveStream || (currentMovie.subjectType ?: 1) == 1) return
        if (autoAdvancingToNextEpisode || refreshStreamInProgress) return

        val durationMs = playerAdapter.duration
        val positionMs = playerAdapter.currentPosition
        if (durationMs <= 0L || positionMs < 0L) return
        val remainingMs = durationMs - positionMs
        if (remainingMs > NEXT_EPISODE_PREFETCH_LEAD_MS) return

        val target = resolveAdjacentEpisode(1) ?: return
        if (prefetchedNext?.matches(target) == true) {
            if (!playerAdapter.hasQueuedNext()) {
                queuePrefetchedInPlayer(prefetchedNext!!)
            }
            return
        }
        if (prefetchInFlightTarget == target) return

        prefetchInFlightTarget = target
        prefetchJob?.cancel()
        val appContext = requireContext().applicationContext
        val episodeCount = currentMovie.seasons
            .firstOrNull { it.season == target.season }
            ?.episodeCount
        val seed = currentMovie.copy(
            videoUrl = null,
            currentSeason = target.season,
            currentEpisode = target.episode,
            currentSeasonEpisodeCount = episodeCount,
            videoSources = arrayListOf(),
            captions = arrayListOf(),
        )
        prefetchJob = lifecycleScope.launch {
            val playable = runCatching {
                HomeContentManager.fetchPlayableMovie(
                    appContext,
                    seed,
                    preferredProvider = selectedQualityProvider,
                )
            }.getOrNull()
            prefetchInFlightTarget = null
            val url = playable?.videoUrl
            if (playable == null || url.isNullOrBlank()) return@launch
            if (resolveAdjacentEpisode(1) != target) return@launch

            val preservedSeasons = currentMovie.seasons
            var ready = playable.copy(
                seasons = playable.seasons.takeIf { it.isNotEmpty() } ?: ArrayList(preservedSeasons),
            ).withPreferredPlaybackSource()
            prefetchedNext = PrefetchedEpisode(target, ready)
            queuePrefetchedInPlayer(ready)

            val extras = runCatching {
                HomeContentManager.fetchAlternateSources(appContext, ready)
            }.getOrNull()
            if (extras == null || resolveAdjacentEpisode(1) != target) return@launch
            ready = ready.plusAlternateSources(extras).withPreferredPlaybackSource()
            prefetchedNext = PrefetchedEpisode(target, ready)
            queuePrefetchedInPlayer(ready)
        }
    }

    private fun queuePrefetchedInPlayer(prefetched: PrefetchedEpisode) {
        queuePrefetchedInPlayer(prefetched.movie)
    }

    private fun queuePrefetchedInPlayer(movie: Movie) {
        val source = preferredPlaybackSource(movie)
        val url = source?.url ?: movie.videoUrl ?: return
        if (!::playerAdapter.isInitialized) return
        playerAdapter.queueNextDataSource(
            Uri.parse(url),
            source?.headers ?: movie.streamHeaders,
            isHlsSource = source?.isM3u8 == true || urlLooksLikeHls(url),
        )
    }

    private fun takePrefetchIfMatches(target: EpisodeTarget): Movie? {
        val ready = prefetchedNext?.takeIf { it.matches(target) }?.movie
        if (ready != null) {
            clearPrefetchState()
        }
        return ready
    }

    private fun clearPrefetchState(keepQueuedPlayerItem: Boolean = false) {
        prefetchJob?.cancel()
        prefetchJob = null
        prefetchInFlightTarget = null
        prefetchedNext = null
        if (!keepQueuedPlayerItem && ::playerAdapter.isInitialized) {
            playerAdapter.clearQueuedNext()
        }
    }

    private fun resolveAdjacentEpisode(delta: Int): EpisodeTarget? {
        if ((currentMovie.subjectType ?: 1) == 1 || currentMovie.seasons.isEmpty()) return null

        val sortedSeasons = currentMovie.seasons.sortedBy { it.season }
        val currentSeason = currentMovie.currentSeason.takeIf { it > 0 } ?: sortedSeasons.first().season
        val currentEpisode = currentMovie.currentEpisode.takeIf { it > 0 } ?: 1
        val seasonIndex = sortedSeasons.indexOfFirst { it.season == currentSeason }
            .takeIf { it >= 0 } ?: 0
        val season = sortedSeasons[seasonIndex]
        val nextEpisode = currentEpisode + delta

        if (nextEpisode in 1..season.episodeCount) {
            return EpisodeTarget(season.season, nextEpisode)
        }

        val nextSeason = sortedSeasons.getOrNull(seasonIndex + delta)
            ?: return null
        return if (delta > 0) {
            EpisodeTarget(nextSeason.season, 1)
        } else {
            EpisodeTarget(nextSeason.season, nextSeason.episodeCount)
        }
    }

    private fun showEpisodeSelector() {
        val seasons = currentMovie.seasons.sortedBy { it.season }
        if ((currentMovie.subjectType ?: 1) == 1 || seasons.isEmpty()) {
            return
        }

        if (seasons.size == 1) {
            showEpisodeList(seasons.first())
            return
        }

        AlertDialog.Builder(requireContext(), R.style.Theme_MovieMax_AlertDialog)
            .setTitle("Select Season")
            .setItems(seasons.map { "Season ${it.season} (${it.episodeCount} Episodes)" }.toTypedArray()) { _, index ->
                showEpisodeList(seasons[index])
            }
            .show()
    }

    private fun showEpisodeList(season: MovieSeason) {
        val labels = (1..season.episodeCount).map { episode ->
            if (currentMovie.currentSeason == season.season && currentMovie.currentEpisode == episode) {
                "Episode $episode - Playing"
            } else {
                "Episode $episode"
            }
        }
        AlertDialog.Builder(requireContext(), R.style.Theme_MovieMax_AlertDialog)
            .setTitle("Season ${season.season}")
            .setItems(labels.toTypedArray()) { _, index ->
                playEpisode(season.season, index + 1)
            }
            .show()
    }

    private fun syncWatchProgressIfNeeded(force: Boolean) {
        if (!::currentMovie.isInitialized || !::playerAdapter.isInitialized) return
        if (currentMovie.isLiveStream || currentMovie.isAuthAction) return
        val appContext = context?.applicationContext ?: return

        val progressSeconds = (playerAdapter.currentPosition / 1000L).toInt()
        val durationSeconds = (playerAdapter.duration / 1000L).toInt().coerceAtLeast(0)
        if (progressSeconds <= 0) return
        if (!force && lastProgressSyncSeconds >= 0 &&
            progressSeconds - lastProgressSyncSeconds < WATCH_PROGRESS_SYNC_DELTA_SECONDS
        ) {
            return
        }

        lastProgressSyncSeconds = progressSeconds
        applyExpectedDuration()
        val movieSnapshot = currentMovie.copy(
            watchProgressSeconds = progressSeconds,
            watchDurationSeconds = durationSeconds
        )
        if (!isAdded) return
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                LocalContentStore.upsertWatchHistory(
                    appContext,
                    movieSnapshot,
                    progressSeconds,
                    durationSeconds
                )
            }.onFailure { error ->
                android.util.Log.w("PlaybackVideoFragment", "Watch history sync failed", error)
            }
        }
    }

    private fun shouldHideControlsOnDpadDown(focusedView: View?): Boolean {
        val root = view ?: return true
        val focused = focusedView ?: activity?.currentFocus ?: return true
        val rootLocation = IntArray(2)
        val focusedLocation = IntArray(2)

        root.getLocationOnScreen(rootLocation)
        focused.getLocationOnScreen(focusedLocation)

        return focusedLocation[1] >= rootLocation[1] + (root.height / 2)
    }

    private class AudioTrackAction(context: android.content.Context) :
        PlaybackControlsRow.MultiAction(ACTION_AUDIO.toInt()) {

        init {
            val icon = ContextCompat.getDrawable(context, R.drawable.ic_audio)
            setDrawables(arrayOf(icon, icon))
            val label = context.getString(R.string.playback_sheet_audio)
            setLabels(arrayOf(label, label))
        }
    }

    private inner class MoviePlaybackGlue :
        PlaybackTransportControlGlue<HeaderMediaPlayerAdapter>(requireContext(), playerAdapter) {

        private val qualityAction = PlaybackControlsRow.HighQualityAction(requireContext())
        private val audioAction = AudioTrackAction(requireContext())
        private val subtitleAction = PlaybackControlsRow.ClosedCaptioningAction(requireContext())
        private val episodeAction = Action(ACTION_EPISODES, "Episodes").apply {
            icon = ContextCompat.getDrawable(requireContext(), R.drawable.ic_episodes)
        }
        private val previousAction = PlaybackControlsRow.SkipPreviousAction(requireContext())
        private val nextAction = PlaybackControlsRow.SkipNextAction(requireContext())

        override fun onCreatePrimaryActions(primaryActionsAdapter: ArrayObjectAdapter) {
            val isSeries = (currentMovie.subjectType ?: 1) != 1
            if (isSeries) primaryActionsAdapter.add(previousAction)
            super.onCreatePrimaryActions(primaryActionsAdapter)
            if (isSeries) primaryActionsAdapter.add(nextAction)
        }

        override fun onCreateSecondaryActions(secondaryActionsAdapter: ArrayObjectAdapter) {
            secondaryActionsAdapter.add(qualityAction)
            secondaryActionsAdapter.add(audioAction)
            secondaryActionsAdapter.add(subtitleAction)
            if ((currentMovie.subjectType ?: 1) != 1 && currentMovie.seasons.isNotEmpty()) {
                secondaryActionsAdapter.add(episodeAction)
            }
        }

        override fun onActionClicked(action: Action) {
            when (action) {
                qualityAction -> showQualitySelector()
                audioAction -> showAudioSelector()
                subtitleAction -> showSubtitleSelector()
                episodeAction -> showEpisodeSelector()
                is PlaybackControlsRow.RewindAction -> playerAdapter.rewind()
                is PlaybackControlsRow.FastForwardAction -> playerAdapter.fastForward()
                else -> super.onActionClicked(action)
            }
        }

        override fun onKey(v: View, keyCode: Int, event: KeyEvent): Boolean {
            if (event.action != KeyEvent.ACTION_DOWN) {
                return super.onKey(v, keyCode, event)
            }

            if (playerSheetOverlay?.visibility == View.VISIBLE) {
                when (keyCode) {
                    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                        hidePlayerOptionSheet()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_BUTTON_A -> {
                        // Options handle these; block Leanback controls/progress from taking focus.
                        return false
                    }
                    else -> return true
                }
            }

            if (skipNextOverlay?.visibility == View.VISIBLE) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_BUTTON_A,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (skipNextButton?.hasFocus() == true || skipNextButton?.isFocused == true) {
                            skipToNextEpisodeFromPrompt()
                            return true
                        }
                        // Prompt is up — steal OK even if focus briefly left the button.
                        skipNextButton?.requestFocus()
                        skipToNextEpisodeFromPrompt()
                        return true
                    }
                    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                        dismissSkipNextPrompt()
                        return true
                    }
                }
            }

            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (shouldHideControlsOnDpadDown(v)) {
                        hideControlsOverlay(true)
                        true
                    } else {
                        super.onKey(v, keyCode, event)
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    playerAdapter.play()
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    playerAdapter.pause()
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> {
                    if (playerAdapter.isPlaying) {
                        playerAdapter.pause()
                    } else {
                        playerAdapter.play()
                    }
                    true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    playerAdapter.rewind()
                    true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    playerAdapter.fastForward()
                    true
                }
                KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> {
                    playerAdapter.rewind()
                    true
                }
                KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> {
                    playerAdapter.fastForward()
                    true
                }
                KeyEvent.KEYCODE_BUTTON_L1 -> {
                    playerAdapter.rewind()
                    true
                }
                KeyEvent.KEYCODE_BUTTON_R1 -> {
                    playerAdapter.fastForward()
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    playAdjacentEpisode(-1)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    playAdjacentEpisode(1)
                    true
                }
                else -> super.onKey(v, keyCode, event)
            }
        }

        override fun next() {
            playAdjacentEpisode(1)
        }

        override fun previous() {
            playAdjacentEpisode(-1)
        }

        fun updateTrackActions() {
            qualityAction.index = if (currentMovie.videoSources.size > 1) {
                PlaybackControlsRow.HighQualityAction.INDEX_ON
            } else {
                PlaybackControlsRow.HighQualityAction.INDEX_OFF
            }
            audioAction.index = if (availableAudioTracks().size > 1) {
                PlaybackControlsRow.HighQualityAction.INDEX_ON
            } else {
                PlaybackControlsRow.HighQualityAction.INDEX_OFF
            }
            subtitleAction.index = if (currentCaption != null) {
                PlaybackControlsRow.ClosedCaptioningAction.INDEX_ON
            } else {
                PlaybackControlsRow.ClosedCaptioningAction.INDEX_OFF
            }
            host?.notifyPlaybackRowChanged()
        }
    }

    private data class SubtitleCue(
        val startMs: Long,
        val endMs: Long,
        val text: String
    )

    private data class EpisodeTarget(
        val season: Int,
        val episode: Int
    )

    private data class PrefetchedEpisode(
        val target: EpisodeTarget,
        val movie: Movie,
    ) {
        fun matches(other: EpisodeTarget): Boolean =
            target.season == other.season && target.episode == other.episode
    }

    companion object {
        private const val ACTION_EPISODES = 1001L
        private const val ACTION_AUDIO = 1002L
        private const val BUFFERING_CONTROLS_START_DELAY_MS = 750L
        private const val BUFFERING_CONTROLS_SUPPRESS_INTERVAL_MS = 500L
        private const val BUFFERING_CONTROLS_RECOVERY_HIDE_DELAY_MS = 1_000L
        private const val WATCH_PROGRESS_SYNC_INTERVAL_MS = 15_000L
        private const val WATCH_PROGRESS_SYNC_DELTA_SECONDS = 10
        private const val STREAM_REFRESH_COOLDOWN_MS = 15_000L
        private const val STATUS_BANNER_FALLBACK_HIDE_MS = 12_000L
        private const val NEXT_EPISODE_PREFETCH_LEAD_MS = 30_000L
        private const val NEXT_EPISODE_PREFETCH_CHECK_INTERVAL_MS = 2_000L
        private const val SKIP_NEXT_LAST_SECONDS_MS = 10_000L
        private const val SKIP_NEXT_AFTER_DIALOG_WINDOW_MS = 120_000L
        private const val CAPTION_PREF_OFF = "off"
    }
}
