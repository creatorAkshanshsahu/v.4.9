package com.aktv.app.remote

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class CinemaRemoteKeyMapTest {

    @Test
    fun `volume mute and voice search work across contexts`() {
        for (ctx in CinemaRemoteKeyMap.Context.values()) {
            assertEquals(CinemaRemoteKeyMap.Action.PassThroughToSystem, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_VOLUME_UP, ctx))
            assertEquals(CinemaRemoteKeyMap.Action.PassThroughToSystem, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_VOLUME_DOWN, ctx))
            assertEquals(CinemaRemoteKeyMap.Action.ToggleMuteOverlay, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_VOLUME_MUTE, ctx))
            assertEquals(CinemaRemoteKeyMap.Action.TriggerVoiceSearch, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_SEARCH, ctx))
            assertEquals(CinemaRemoteKeyMap.Action.TriggerVoiceSearch, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_VOICE_ASSIST, ctx))
        }
    }

    @Test
    fun `SYNC_DRAWER maps DPAD left right to minus and plus 25ms and zero to reset`() {
        assertEquals(
            CinemaRemoteKeyMap.Action.AdjustAudioSyncMs(-25L),
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_LEFT, CinemaRemoteKeyMap.Context.SYNC_DRAWER)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.AdjustAudioSyncMs(25L),
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_RIGHT, CinemaRemoteKeyMap.Context.SYNC_DRAWER)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.ResetAudioSync,
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_0, CinemaRemoteKeyMap.Context.SYNC_DRAWER)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.DismissOrBack,
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_BACK, CinemaRemoteKeyMap.Context.SYNC_DRAWER)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.TogglePlayPause,
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, CinemaRemoteKeyMap.Context.SYNC_DRAWER)
        )
    }

    @Test
    fun `HOME_SHELF handles back menu guide info and delegates DPAD to focus ring`() {
        assertEquals(CinemaRemoteKeyMap.Action.DismissOrBack, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_BACK, CinemaRemoteKeyMap.Context.HOME_SHELF))
        assertEquals(CinemaRemoteKeyMap.Action.OpenSourceSettings, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_MENU, CinemaRemoteKeyMap.Context.HOME_SHELF))
        assertEquals(CinemaRemoteKeyMap.Action.OpenProgrammeGuide, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_GUIDE, CinemaRemoteKeyMap.Context.HOME_SHELF))
        assertEquals(CinemaRemoteKeyMap.Action.ShowPlaybackDiagnostics, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_INFO, CinemaRemoteKeyMap.Context.HOME_SHELF))
        assertEquals(CinemaRemoteKeyMap.Action.PassThroughToFocus, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_RIGHT, CinemaRemoteKeyMap.Context.HOME_SHELF))
    }

    @Test
    fun `VOD_PLAYER_HIDDEN_HUD supports short and long press seek and audio menu`() {
        assertEquals(
            CinemaRemoteKeyMap.Action.SeekRelativeMs(-10_000L),
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_LEFT, CinemaRemoteKeyMap.Context.VOD_PLAYER_HIDDEN_HUD)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.SeekRelativeMs(30_000L),
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_RIGHT, CinemaRemoteKeyMap.Context.VOD_PLAYER_HIDDEN_HUD, isLongPress = true)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.ShowHud,
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_UP, CinemaRemoteKeyMap.Context.VOD_PLAYER_HIDDEN_HUD)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.OpenAudioMenu,
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK, CinemaRemoteKeyMap.Context.VOD_PLAYER_HIDDEN_HUD)
        )
    }

    @Test
    fun `LIVE_PLAYER_FOCUSED_HUD preserves edge server cycle and guide drawer shortcuts`() {
        assertEquals(
            CinemaRemoteKeyMap.Action.CycleServer,
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_LEFT, CinemaRemoteKeyMap.Context.LIVE_PLAYER_FOCUSED_HUD, firstHudActionFocused = true)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.PassThroughToFocus,
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_LEFT, CinemaRemoteKeyMap.Context.LIVE_PLAYER_FOCUSED_HUD, firstHudActionFocused = false)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.OpenGuideDrawer,
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_DPAD_RIGHT, CinemaRemoteKeyMap.Context.LIVE_PLAYER_FOCUSED_HUD, lastHudActionFocused = true)
        )
        assertEquals(
            CinemaRemoteKeyMap.Action.DirectNumberEntry(7),
            CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_7, CinemaRemoteKeyMap.Context.LIVE_PLAYER_HIDDEN_HUD)
        )
    }

    @Test
    fun `PROGRAMME_GUIDE and SEARCH_OVERLAY dismiss on back`() {
        assertEquals(CinemaRemoteKeyMap.Action.DismissOrBack, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_GUIDE, CinemaRemoteKeyMap.Context.PROGRAMME_GUIDE))
        assertEquals(CinemaRemoteKeyMap.Action.DismissOrBack, CinemaRemoteKeyMap.map(KeyEvent.KEYCODE_ESCAPE, CinemaRemoteKeyMap.Context.SEARCH_OVERLAY))
    }
}
