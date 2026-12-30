package com.aktv.app.remote

import android.view.KeyEvent

/**
 * Unified TV remote-control action router shared across:
 *   - Full TV App (tvArm32 / tvArm64: Live TV + Movies + Series + StarShare)
 *   - Movie-Only TV App ("STREAMR Cinema": cinemaArm32 / cinemaArm64)
 *
 * Preserves existing PlayerRemoteKeyPolicy / VodPlayerRemoteKeyPolicy precedence: whenever an
 * on-screen HUD action pill holds focus, DPAD navigation belongs to the focus ring; otherwise
 * quick shortcuts handle playback. Inside [Context.SYNC_DRAWER], LEFT/RIGHT emit +/-25 ms nudges.
 */
object CinemaRemoteKeyMap {

    const val AUDIO_SYNC_STEP_MS = 25L

    enum class Context {
        HOME_SHELF,
        LIVE_PLAYER_HIDDEN_HUD,
        LIVE_PLAYER_FOCUSED_HUD,
        VOD_PLAYER_HIDDEN_HUD,
        VOD_PLAYER_FOCUSED_HUD,
        SYNC_DRAWER,
        PROGRAMME_GUIDE,
        SEARCH_OVERLAY
    }

    sealed class Action {
        object PassThroughToFocus : Action()
        object PassThroughToSystem : Action()
        object ShowHud : Action()
        object DismissOrBack : Action()
        object TogglePlayPause : Action()
        data class SeekRelativeMs(val deltaMs: Long) : Action()
        data class AdjustAudioSyncMs(val deltaMs: Long) : Action()
        object ResetAudioSync : Action()
        object ChannelNext : Action()
        object ChannelPrev : Action()
        object OpenGuideDrawer : Action()
        object OpenProgrammeGuide : Action()
        object CycleServer : Action()
        object OpenAudioMenu : Action()
        object OpenSourceSettings : Action()
        object ShowPlaybackDiagnostics : Action()
        object TriggerVoiceSearch : Action()
        object ToggleMuteOverlay : Action()
        data class DirectNumberEntry(val digit: Int) : Action()
    }

    fun map(
        keyCode: Int,
        context: Context,
        firstHudActionFocused: Boolean = false,
        lastHudActionFocused: Boolean = false,
        isLongPress: Boolean = false
    ): Action {
        val isBackKey = keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE

        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return Action.PassThroughToSystem
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_MUTE || keyCode == KeyEvent.KEYCODE_MUTE) {
            return Action.ToggleMuteOverlay
        }
        if (keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST || keyCode == KeyEvent.KEYCODE_ASSIST) {
            return Action.TriggerVoiceSearch
        }
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 &&
            (context == Context.LIVE_PLAYER_HIDDEN_HUD ||
                context == Context.LIVE_PLAYER_FOCUSED_HUD ||
                context == Context.PROGRAMME_GUIDE)
        ) {
            return Action.DirectNumberEntry(keyCode - KeyEvent.KEYCODE_0)
        }

        return when (context) {
            Context.HOME_SHELF -> when {
                isBackKey -> Action.DismissOrBack
                keyCode == KeyEvent.KEYCODE_MENU -> Action.OpenSourceSettings
                keyCode == KeyEvent.KEYCODE_GUIDE -> Action.OpenProgrammeGuide
                keyCode == KeyEvent.KEYCODE_INFO -> Action.ShowPlaybackDiagnostics
                else -> Action.PassThroughToFocus
            }
            Context.LIVE_PLAYER_HIDDEN_HUD -> when {
                isBackKey -> Action.DismissOrBack
                keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_UP -> Action.ChannelPrev
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN -> Action.ChannelNext
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> Action.CycleServer
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> Action.OpenGuideDrawer
                keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER -> Action.ShowHud
                keyCode == KeyEvent.KEYCODE_GUIDE -> Action.OpenProgrammeGuide
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> Action.TogglePlayPause
                keyCode == KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> Action.OpenAudioMenu
                keyCode == KeyEvent.KEYCODE_MENU -> Action.OpenSourceSettings
                keyCode == KeyEvent.KEYCODE_INFO -> Action.ShowPlaybackDiagnostics
                else -> Action.PassThroughToSystem
            }
            Context.LIVE_PLAYER_FOCUSED_HUD -> when {
                isBackKey -> Action.DismissOrBack
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> if (firstHudActionFocused) Action.CycleServer else Action.PassThroughToFocus
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> if (lastHudActionFocused) Action.OpenGuideDrawer else Action.PassThroughToFocus
                keyCode == KeyEvent.KEYCODE_CHANNEL_UP -> Action.ChannelPrev
                keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN -> Action.ChannelNext
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> Action.TogglePlayPause
                keyCode == KeyEvent.KEYCODE_GUIDE -> Action.OpenProgrammeGuide
                keyCode == KeyEvent.KEYCODE_MENU -> Action.OpenSourceSettings
                keyCode == KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> Action.OpenAudioMenu
                keyCode == KeyEvent.KEYCODE_INFO -> Action.ShowPlaybackDiagnostics
                else -> Action.PassThroughToFocus
            }
            Context.VOD_PLAYER_HIDDEN_HUD -> when {
                isBackKey -> Action.DismissOrBack
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ->
                    Action.SeekRelativeMs(if (isLongPress) -30_000L else -10_000L)
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ->
                    Action.SeekRelativeMs(if (isLongPress) 30_000L else 10_000L)
                keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> Action.ShowHud
                keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                    Action.TogglePlayPause
                keyCode == KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> Action.OpenAudioMenu
                keyCode == KeyEvent.KEYCODE_MENU -> Action.OpenSourceSettings
                keyCode == KeyEvent.KEYCODE_INFO -> Action.ShowPlaybackDiagnostics
                else -> Action.PassThroughToSystem
            }
            Context.VOD_PLAYER_FOCUSED_HUD -> when {
                isBackKey -> Action.DismissOrBack
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> Action.TogglePlayPause
                keyCode == KeyEvent.KEYCODE_MEDIA_REWIND -> Action.SeekRelativeMs(-10_000L)
                keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> Action.SeekRelativeMs(10_000L)
                keyCode == KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> Action.OpenAudioMenu
                keyCode == KeyEvent.KEYCODE_MENU -> Action.OpenSourceSettings
                keyCode == KeyEvent.KEYCODE_INFO -> Action.ShowPlaybackDiagnostics
                else -> Action.PassThroughToFocus
            }
            Context.SYNC_DRAWER -> when {
                isBackKey -> Action.DismissOrBack
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> Action.AdjustAudioSyncMs(-AUDIO_SYNC_STEP_MS)
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> Action.AdjustAudioSyncMs(AUDIO_SYNC_STEP_MS)
                keyCode == KeyEvent.KEYCODE_0 -> Action.ResetAudioSync
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> Action.TogglePlayPause
                keyCode == KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> Action.OpenAudioMenu
                keyCode == KeyEvent.KEYCODE_INFO -> Action.ShowPlaybackDiagnostics
                else -> Action.PassThroughToFocus
            }
            Context.PROGRAMME_GUIDE -> when {
                isBackKey || keyCode == KeyEvent.KEYCODE_GUIDE -> Action.DismissOrBack
                keyCode == KeyEvent.KEYCODE_CHANNEL_UP -> Action.ChannelPrev
                keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN -> Action.ChannelNext
                else -> Action.PassThroughToFocus
            }
            Context.SEARCH_OVERLAY -> when {
                isBackKey -> Action.DismissOrBack
                else -> Action.PassThroughToFocus
            }
        }
    }
}
