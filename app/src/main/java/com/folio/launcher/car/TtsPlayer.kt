package com.folio.launcher.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import com.folio.launcher.data.SessionSpeech
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The "player" behind Opagent's media session (brief aa-1, behaviour 5): Android's TextToSpeech
 * wrapped as a media3 [SimpleBasePlayer], which media3's maintainers support for exactly this
 * (github.com/androidx/media/issues/2166). Nothing is decoded and no `AudioTrack` is opened — the
 * text is spoken by the TTS engine — so this player owns the plumbing a real one would get from
 * ExoPlayer: the playlist, play/pause, next/previous as item moves, and audio focus.
 *
 * Every command it advertises has a handler here (see [COMMANDS]): the car sets, adds, removes,
 * moves and replaces items, and none of those may fall through to a default that throws on the
 * launcher's looper.
 *
 * - The playlist is the tab the car played from; next/previous move to the neighbouring session
 *   and speak it, and at the end of an utterance playback stops (no auto-advance).
 * - No seeking inside a session is advertised: a session has no position to scrub, so there is no
 *   progress bar and [handleSeek] only ever moves between items. Play after a pause starts the same
 *   session from its beginning; a skip to a neighbour reads it even after an utterance ended.
 * - Focus is requested for the utterance ([AudioManager.AUDIOFOCUS_GAIN_TRANSIENT], media usage,
 *   speech content) so music pauses while a session is read, and abandoned when it ends. A focus
 *   loss stops the speech. Opagent never sends a play command to another app.
 * - An utterance that cannot be spoken (no engine, a rejected `speak`, nothing to read) ends the
 *   play cleanly and says [SessionSpeech.COULD_NOT_READ] on the now-playing line.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class TtsPlayer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val voice: Voice,
    private val call: Call,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    /**
     * What a media id says, read when its playback starts (never on the car's thread). Null means
     * there is nothing to read right now (no Android Auto controller is connected, so no read is
     * allowed): the play ends quietly rather than with a notice.
     */
    fun interface Voice {
        suspend fun textFor(mediaId: String): String?
    }

    /**
     * The Call row was played (brief aa-2f note 6): press the OpenCode app's own button. The row is
     * an action, never media: while it is armed the timeline is empty and the player idle, so no
     * audio focus, no buffering state and no notification are involved.
     */
    fun interface Call {
        suspend fun press()
    }

    private var items: List<MediaItem> = emptyList()
    private var currentIndex = 0
    private var playWhenReady = false
    private var playbackState = Player.STATE_IDLE
    private var loading = false
    private var released = false

    /** The one line the now-playing metadata shows instead of the subtitle (a failed utterance). */
    private var notice = ""

    /**
     * The media id of a Call row that was set and is waiting for its play (brief aa-2f note 6). It is
     * never part of [items]: the row is an action, so the timeline stays empty until it is pressed.
     */
    private var armed: String? = null

    /** The TTS engine is built on the first utterance, so the service starts fast when the car binds. */
    private var engine: TextToSpeech? = null
    private var engineReady = false
    private var pending: String? = null
    private var speakJob: Job? = null

    /** The item being spoken (or read for): a repeat call for the same one never speaks it twice. */
    private var speakingIndex = -1
    private var currentUtterance = ""
    private val utteranceSeq = AtomicLong(0)

    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)
    private var focusRequest: AudioFocusRequest? = null

    /** The "audio route went away" receiver: registered only while something is being spoken. */
    private var noisy: BroadcastReceiver? = null

    override fun getState(): State {
        val builder = State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (items.isEmpty()) Player.STATE_IDLE else playbackState)
            .setIsLoading(loading)
        if (items.isEmpty()) return builder.build()
        val playlist = items.mapIndexed { index, item ->
            // A failed utterance shows its one line where the subtitle would be.
            val shown = if (index == currentIndex && notice.isNotEmpty()) {
                item.buildUpon()
                    .setMediaMetadata(item.mediaMetadata.buildUpon().setArtist(notice).build())
                    .build()
            } else {
                item
            }
            MediaItemData.Builder("$index:${item.mediaId}")
                .setMediaItem(shown)
                // A session has no length: live-style, no position, and never seekable.
                .setDurationUs(C.TIME_UNSET)
                .setIsSeekable(false)
                .setIsDynamic(true)
                .build()
        }
        return builder
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(currentIndex.coerceIn(0, items.lastIndex))
            .setContentPositionMs(0L)
            .build()
    }

    override fun handleSetMediaItems(
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        // The Call row, alone: an action rather than media (brief aa-2f note 6). Setting or
        // preparing it does nothing; the press waits for a play.
        val only = mediaItems.singleOrNull()?.takeIf { CarBrowse.isCall(it.mediaId) }
        if (only != null) {
            items = emptyList()
            currentIndex = 0
            armed = only.mediaId
            stopSpeech()
            notice = ""
            playWhenReady = false
            playbackState = Player.STATE_IDLE
            invalidateState()
            return Futures.immediateVoidFuture()
        }
        armed = null
        items = mediaItems.toList()
        currentIndex = if (startIndex in items.indices) startIndex else 0
        stopSpeech()
        notice = ""
        playbackState = if (items.isEmpty()) Player.STATE_IDLE else Player.STATE_READY
        if (playWhenReady && items.isNotEmpty()) startSpeaking()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> {
        // A playlist grew: whatever Call row was armed is no longer the whole timeline (note 5).
        armed = null
        val at = index.coerceIn(0, items.size)
        items = items.toMutableList().also { it.addAll(at, mediaItems) }
        // An insertion before the current item shifts it along; the item itself is unchanged.
        if (at <= currentIndex && mediaItems.isNotEmpty()) currentIndex += mediaItems.size
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        armed = null
        val from = fromIndex.coerceIn(0, items.size)
        val to = toIndex.coerceIn(from, items.size)
        val removingCurrent = currentIndex in from until to
        items = items.filterIndexed { index, _ -> index < from || index >= to }
        if (removingCurrent) {
            stopSpeech()
            notice = ""
            playbackState = if (items.isEmpty()) Player.STATE_IDLE else Player.STATE_READY
            currentIndex = currentIndex.coerceIn(0, maxOf(0, items.lastIndex))
        } else if (from < currentIndex) {
            currentIndex = (currentIndex - (to - from)).coerceIn(0, maxOf(0, items.lastIndex))
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    /** Replacing is an add and a remove (media3's own default calls the two above). */
    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        armed = null
        val from = fromIndex.coerceIn(0, items.size)
        val to = toIndex.coerceIn(from, items.size)
        val to2 = newIndex.coerceIn(0, items.size - (to - from))
        val current = items.getOrNull(currentIndex)
        val moved = items.toMutableList()
        val block = moved.subList(from, to).toList()
        moved.subList(from, to).clear()
        moved.addAll(to2, block)
        items = moved
        // Follow the item that was playing, wherever the move put it.
        currentIndex = current?.let { playing -> items.indexOfFirst { it.mediaId == playing.mediaId } }
            ?.takeIf { it >= 0 }
            ?: currentIndex.coerceIn(0, maxOf(0, items.lastIndex))
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        if (items.isNotEmpty() && playbackState == Player.STATE_IDLE) playbackState = Player.STATE_READY
        if (playWhenReady && items.isNotEmpty()) startSpeaking()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val action = armed
        // The press needs the armed Call row *and* an empty timeline (note 5): "set Call, add a
        // session, play" is a play of the session, never of the call.
        if (playWhenReady && action != null && items.isEmpty()) {
            // The play of the Call row: press it on the player's own scope, then stay idle. Nothing
            // is spoken, no audio focus is taken and the timeline is empty, so media3 posts no
            // notification and never promotes the service (brief aa-2f note 6).
            armed = null
            this.playWhenReady = false
            playbackState = Player.STATE_IDLE
            invalidateState()
            scope.launch { call.press() }
            return Futures.immediateVoidFuture()
        }
        // Any other play is not the Call row's: the arm goes with it (note 5).
        armed = null
        this.playWhenReady = playWhenReady
        if (playWhenReady) {
            // Play after the end (or after a pause) reads the same session from its beginning.
            if (items.isNotEmpty() && playbackState != Player.STATE_BUFFERING) {
                playbackState = Player.STATE_READY
            }
            startSpeaking()
        } else {
            armed = null
            stopSpeech()
            if (items.isNotEmpty()) playbackState = Player.STATE_READY
        }
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (items.isEmpty()) return Futures.immediateVoidFuture()
        val next = if (mediaItemIndex == C.INDEX_UNSET) {
            currentIndex
        } else {
            mediaItemIndex.coerceIn(0, items.lastIndex)
        }
        // A skip with no neighbour does nothing; a skip inside a session isn't a thing to seek to.
        if (next == currentIndex) return Futures.immediateVoidFuture()
        currentIndex = next
        stopSpeech()
        notice = ""
        playbackState = Player.STATE_READY
        // A skip is an explicit "read that one", whether or not the last utterance had ended.
        playWhenReady = true
        startSpeaking()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        armed = null
        stopSpeech()
        notice = ""
        playWhenReady = false
        playbackState = Player.STATE_IDLE
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        released = true
        speakJob?.cancel()
        speakJob = null
        stopSpeech()
        engine?.stop()
        engine?.shutdown()
        engine = null
        engineReady = false
        pending = null
        items = emptyList()
        armed = null
        notice = ""
        playWhenReady = false
        playbackState = Player.STATE_IDLE
        return Futures.immediateVoidFuture()
    }

    /** Resolve the current item's words off the app thread, then speak them here. */
    private fun startSpeaking() {
        val item = items.getOrNull(currentIndex) ?: return
        if (!playWhenReady || released) return
        if (speakingIndex == currentIndex) return
        speakingIndex = currentIndex
        notice = ""
        loading = true
        playbackState = Player.STATE_BUFFERING
        invalidateState()
        speakJob?.cancel()
        speakJob = scope.launch {
            val text = try {
                voice.textFor(item.mediaId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ""
            }
            withContext(Dispatchers.Main) {
                if (released || speakingIndex != currentIndex || !playWhenReady) return@withContext
                if (text == null) {
                    // Nothing may be read now: end the play without claiming it failed.
                    loading = false
                    finish("")
                    invalidateState()
                    return@withContext
                }
                loading = false
                playbackState = Player.STATE_READY
                say(text)
                invalidateState()
            }
        }
    }

    /** One utterance: focus, then the engine (built on first use). */
    private fun say(text: String) {
        if (text.isBlank()) {
            finish(SessionSpeech.COULD_NOT_READ)
            return
        }
        val speech = engine()
        if (speech == null) {
            finish(SessionSpeech.COULD_NOT_READ)
            return
        }
        if (!engineReady) {
            pending = text
            return
        }
        pending = null
        if (!requestFocus()) {
            // Another app holds the sound: end quietly rather than talk over it.
            finish("")
            return
        }
        listenForNoise()
        currentUtterance = "folio-${utteranceSeq.incrementAndGet()}"
        val result = speech.speak(text, TextToSpeech.QUEUE_FLUSH, null, currentUtterance)
        if (result == TextToSpeech.ERROR) {
            // No utterance callback will come for a rejected speak: end it here.
            finish(SessionSpeech.COULD_NOT_READ)
        }
    }

    /**
     * The engine, built on the first utterance. Its init result can arrive inside the constructor
     * (brief aa-1g note 7), so a failure is recorded in [failed] and checked after construction:
     * the failed engine is always shut down and dropped, whichever order the callback arrives in,
     * and the next play builds a new one.
     */
    private fun engine(): TextToSpeech? {
        engine?.let { return it }
        var failed = false
        val created = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                engineReady = true
                engine?.setOnUtteranceProgressListener(progress)
                flushPending()
            } else {
                failed = true
                onEngineFailed()
            }
        }
        if (failed) {
            // The listener ran inside the constructor, so `engine` was never this object: drop it
            // here rather than assigning it below.
            created.shutdown()
            onEngineFailed()
            return null
        }
        engine = created
        created.setOnUtteranceProgressListener(progress)
        if (engineReady) flushPending()
        return created
    }

    /** Speak the text that waited for the engine, once there is an engine to speak it. */
    private fun flushPending() {
        if (engine == null || !engineReady) return
        val text = pending ?: return
        pending = null
        if (playWhenReady) say(text)
    }

    /** A failed engine is dropped and the play ends cleanly with the one line. */
    private fun onEngineFailed() {
        val stale = engine
        engine = null
        engineReady = false
        pending = null
        stale?.shutdown()
        finish(SessionSpeech.COULD_NOT_READ)
        invalidateState()
    }

    /** The end of an utterance: playback stops where it is (no auto-advance), focus goes back. */
    private fun onSpeechEnded(utteranceId: String?) {
        if (utteranceId == null || utteranceId != currentUtterance) return
        scope.launch(Dispatchers.Main) {
            if (utteranceId != currentUtterance) return@launch
            finish("")
            invalidateState()
        }
    }

    /**
     * The utterance is over: nothing is playing, so a skip from the car still works (the playlist
     * stays) but nothing is pretending to play. [STATE_IDLE] is also what takes the media
     * notification away (the service sets SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER).
     */
    private fun finish(line: String) {
        notice = line
        loading = false
        speakingIndex = -1
        playWhenReady = false
        playbackState = Player.STATE_IDLE
        stopListeningForNoise()
        abandonFocus()
    }

    /** Pause, a new item and a focus loss all stop the sound here; [say] starts it again. */
    private fun stopSpeech() {
        speakJob?.cancel()
        speakJob = null
        engine?.stop()
        pending = null
        loading = false
        speakingIndex = -1
        currentUtterance = ""
        stopListeningForNoise()
        abandonFocus()
    }

    private fun requestFocus(): Boolean {
        val manager = audio ?: return true
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(ATTRIBUTES)
            // A duck request is answered by pausing the reading rather than talking over music.
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
            .also { focusRequest = it }
        return manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        audio?.abandonAudioFocusRequest(request)
    }

    /**
     * The reading is a media stream, so the route going away — a headset unplugged, the car's audio
     * device detached — raises ACTION_AUDIO_BECOMING_NOISY: the reading stops like a pause, and the
     * focus goes back (brief aa-1h D). The receiver lives only while something is being spoken.
     */
    private fun listenForNoise() {
        if (noisy != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) setPlayWhenReady(false)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onSuccess { noisy = receiver }
    }

    private fun stopListeningForNoise() {
        val receiver = noisy ?: return
        noisy = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    /**
     * Another app took the sound (a call, navigation): the reading stops rather than talking over
     * it, and Opagent doesn't take the focus back by itself.
     */
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            scope.launch(Dispatchers.Main) {
                stopSpeech()
                playWhenReady = false
                if (items.isNotEmpty()) playbackState = Player.STATE_READY
                invalidateState()
            }
        }
    }

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) = onSpeechEnded(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = onSpeechEnded(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) = onSpeechEnded(utteranceId)

        override fun onStop(utteranceId: String?, interrupted: Boolean) = Unit
    }

    private companion object {
        val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        /**
         * The whole command set and its handler: `PLAY_PAUSE` → [handleSetPlayWhenReady],
         * `PREPARE` → [handlePrepare], `STOP` → [handleStop], `SET_MEDIA_ITEM` and
         * `CHANGE_MEDIA_ITEMS` → [handleSetMediaItems] (set), [handleAddMediaItems] (add),
         * [handleRemoveMediaItems] (remove/replace) and [handleMoveMediaItems] (move),
         * `SEEK_TO_NEXT_MEDIA_ITEM`, `SEEK_TO_PREVIOUS_MEDIA_ITEM`, `SEEK_TO_NEXT` and
         * `SEEK_TO_PREVIOUS` → [handleSeek], `RELEASE` → [handleRelease]. `GET_CURRENT_MEDIA_ITEM`,
         * `GET_METADATA`, `GET_TIMELINE` and `GET_AUDIO_ATTRIBUTES` are answered from [getState].
         * Nothing else is advertised — in particular no position seek — so no advertised command
         * can reach a default handler that throws.
         */
        val COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_AUDIO_ATTRIBUTES,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_RELEASE,
            )
            .build()
    }
}
