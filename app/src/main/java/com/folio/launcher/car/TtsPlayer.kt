package com.folio.launcher.car

import android.content.Context
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope

/**
 * The "player" behind Folio's media session (brief aa-1): a [SimpleBasePlayer] whose playlist is a
 * tab of sessions. This half is the list's playback state only — the car gets its items, play and
 * pause, and next/previous as item moves in the tab; the reading aloud (TextToSpeech and audio
 * focus) is the next commit.
 *
 * No seeking is advertised: a session has no position to scrub, so [handleSeek] only ever moves
 * between items.
 */
class TtsPlayer(
    private val context: Context,
    private val scope: CoroutineScope,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private var items: List<MediaItem> = emptyList()
    private var currentIndex = 0
    private var playWhenReady = false
    private var playbackState = Player.STATE_IDLE
    private var loading = false
    private var released = false

    override fun getState(): State {
        val builder = State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (items.isEmpty()) Player.STATE_IDLE else playbackState)
            .setIsLoading(loading)
        if (items.isEmpty()) return builder.build()
        val playlist = items.mapIndexed { index, item ->
            MediaItemData.Builder("$index:${item.mediaId}")
                .setMediaItem(item)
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
        items = mediaItems.toList()
        currentIndex = if (startIndex in items.indices) startIndex else 0
        playbackState = if (items.isEmpty()) Player.STATE_IDLE else Player.STATE_READY
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        if (items.isNotEmpty() && playbackState == Player.STATE_IDLE) playbackState = Player.STATE_READY
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        if (items.isNotEmpty()) playbackState = Player.STATE_READY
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
        // Only item moves exist here; a position inside a session is not a thing to seek to.
        if (next == currentIndex) return Futures.immediateVoidFuture()
        currentIndex = next
        playbackState = Player.STATE_READY
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        playWhenReady = false
        playbackState = Player.STATE_IDLE
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        released = true
        items = emptyList()
        playWhenReady = false
        playbackState = Player.STATE_IDLE
        return Futures.immediateVoidFuture()
    }

    private companion object {
        /**
         * Everything the car needs and nothing to scrub with: no `COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM`
         * and no `COMMAND_SEEK_TO_MEDIA_ITEM` (behaviour 5), so no progress bar and no seek.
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
