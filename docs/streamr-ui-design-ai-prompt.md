# STREAMR — UI Design AI Prompt (paste everything below the line)

---

Design a complete dark cinematic streaming app UI called **STREAMR**, in TWO layouts: a **mobile phone app (touch, portrait + landscape player)** and an **Android TV app (10-foot, D-pad remote)**. Same brand, same content, adapted controls. Design every screen and dialog listed below — nothing may be left as a placeholder.

## DESIGN SYSTEM

- **Background:** deep violet-abyss vertical gradient (`#060410` top → `#0E0822` bottom). Video surfaces are pure black.
- **Mobile palette:** ivory text `#F5F0E6`, muted lavender secondary `#A7A2B8`, rose accent `#E8B4B8`.
- **TV palette:** white text `#F5F5F5`, dim blue-grey `#98AFD5`, electric magenta primary `#FF00D0`, electric cyan `#00ECF7` for focus rings / LIVE badges / active states, gold `#FFB84D` for ratings.
- **Liquid glass cards:** frosted translucent white fill with a top-lit gloss (lighter at top, fading down), 1px semi-transparent white hairline border, corner radius 16–26dp, soft drop shadow.
- **Pills & chips:** fully rounded (24dp+) translucent pills; selected pill glows with the accent color; unselected pills are dim glass.
- **Typography:** extra-bold wide-tracked `STREAMR` wordmark header; bold 18–22sp section titles; 12–13sp dim metadata lines.
- **TV focus:** the focused card scales to ~1.06 with a springy ease, lifts with a shadow, and gets a **cyan core ring plus a soft outer halo glow** — selection must be unmistakable on any artwork. Unfocused rows dim slightly.
- **Motion:** backdrops crossfade with a slow push-in zoom; hero auto-rotates; live dots pulse.
- **States (mandatory on every list):** loading spinner → content, OR an honest empty/error card showing the reason plus a Retry button. Never a blank screen.

## MOBILE APP — 5 bottom tabs

Floating frosted-glass bottom bar with 5 tabs (icon over label, glowing accent pill behind the active one): **Home, Live, Movies, Series, Saved.**

### 1. Home tab
- Slim centered `STREAMR` wordmark header.
- **Hero card (tall, ~430dp, 22dp corners):** full-bleed movie backdrop art, bottom scrim, frosted info card pinned to the bottom with: movie/series title (bold 22sp, 2 lines max), metadata line (year · rating · genres), and 4 buttons: **▶ Play** (primary accent pill), **⬇ Download**, **📺 Cast**, **Details**. Rotates through 5 trending titles.
- **Rails below (horizontal poster carousels with bold section titles):** Continue Watching (with progress bars on posters), Top 10 Movies (big rank numerals), Trending Series, platform rails (Netflix, Prime Video, Disney+, Apple TV, Indian Cinema, Korean Dramas), genre rails (Action, Comedy, Thriller, Drama, Crime).

### 2. Live tab
- **Provider chips row:** All, TG, Jio, TATA, Portal, Portal 2, Xtream (lazy — tapping loads that provider).
- Search field + category filter dropdown.
- **Channel rows (full-width glass cards):** channel logo (rounded square), channel name (bold) + `provider · category` dim line, **▶ play button** and **📺 cast button** on the right.
- Empty state: `No Jio channels (reason).` + **↻ Retry** button.

### 3–4. Movies / Series tabs
- Genre chips + search field; 3-column poster grid; tapping opens the detail dialog.
- **Detail dialog (bottom sheet, frosted):** backdrop image, title, year · rating · genres, overview paragraph, **▶ Play / ⬇ Download / 📺 Cast** buttons; for series, an episode list where each row stacks the label (`S1 E1 · Episode name`) on top with **▶ Play / ⬇ / 📺** buttons below it.

### 5. Saved tab (downloads)
- Rows: file label, size, **▶ Play offline** + delete buttons; empty state invites downloading from Movies/Series.

### Mobile video player (landscape-immersive, edge-to-edge video)
- **Top watch header (frosted bar):** ‹ back button, title (bold) + context line (`🔴 LIVE · TG · Movies` for live, `S1 E2 · Episode name` for series, source label for movies, `Offline file` for downloads), and a `⇄ 2/5` source-count chip on the right.
- **Bottom control deck (frosted bar):** seekbar + `12:04 / 1:48:20` time (VOD only), button row: `−10s`, `⏸/▶`, `+10s`, `⇄` source, `☰ Eps` (series only), `💬` tracks, `⛶` rotate, `⧉` picture-in-picture.
- **Status pill:** small centered frosted pill for `Buffering…`, `Source 2 of 5 · 1080p · Hindi`, `Trying source 3…`.
- **Error box:** centered frosted card with the failure reason + **↻ Retry** and **⇄ Sources** buttons.
- **Source picker dialog:** list of labeled sources (`1080p · Hindi · ServerName`, live shows type), ✓ on the playing one.
- **Tracks dialog:** 4 options — Video quality / 🔊 Audio tracks / 💬 Subtitles / ⇄ Other source — each opening its track list (audio shows languages like Hindi/English with codec + Stereo/5.1; subtitles has an Off option).
- **Episode dialog:** full series episode list with ✓ on current; next episode auto-plays at the end.
- Single-tap toggles all overlay bars; double-tap left/right seeks ∓10s.

### Mobile small dialogs
- **Cast picker:** found-TV list + `Enter TV IP…` manual entry; a same-Wi-Fi hint when none found.
- **Update dialog:** new version notes + Download/Install.

## TV APP (1920×1080, D-pad focus everywhere)

- **Top nav rail:** sections — Live TV, Always on, JioTV, Movies, Series, TATA, maxTV, TG TV, OG & Platforms, StarShare, Fusion — plus search, notifications bell, profile. Each section shows a kicker (`LIVE, RIGHT NOW`) + big section title.
- **Home:** dual hero — narrow feature card left (badge, title, meta, chips, ▶ Play Live / Details) + wide next-feature card right; filter/sort chips row; poster rails below with visible cyan focus halo on the selected tile.
- **Live player overlay:** channel name + `🔴 LIVE` badge, `PLAYING · provider · server N · HLS` line, status (`Connecting… / Buffering… / Rejoining live…`), now/next programme strip, spinner on stalls.
- **Movie/Series player overlay (design in full — the flagship screen):**
  - Watch header: glass back circle, title, `S1 E2 · Episode name` line, time/runtime line, top+bottom cinematic gradient scrims.
  - **Source menu** (`Movie source / quality / language / server`): provider entries (Reload OG · Elfura, Try TG FROST, Try TG OUT) + numbered sources `1. TG FROST · VidCloud · 1080p · Hindi · HLS`, current marked.
  - **Audio menu** (`Audio track / language`): in-source tracks (`✓ Hindi · AAC · Stereo`) + 🌐 sibling-language entries below that switch source.
  - **Tracks menu** (`Native track controls`): Video quality (adaptive) / Audio tracks / Subtitles / Other source-language jump.
  - Subtitle picker, episode picker with ✓ + auto-next toggle.
- **Programme guide:** channel × time EPG grid with now-line; search screens per section; StarShare login (server URL + user + pass).

## DELIVERABLES

1. All mobile screens portrait (Home, Live, Movies, Series, Saved, Detail sheet) + landscape player + all 5 player dialogs.
2. All TV screens at 1080p (Home with dual hero + one catalogue section + guide) + live player + full VOD player with its 5 menus open as variants.
3. One component sheet: glass card, pills/chips, buttons, channel row, poster tile, rails, tab bar, focus ring + halo, spinner, status pill, error box, dialog.
4. Every list also shown in its loading and error/retry states.
