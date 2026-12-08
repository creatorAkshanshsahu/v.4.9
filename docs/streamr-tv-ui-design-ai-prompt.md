# STREAMR TV — UI Design AI Prompt (paste everything below the line)

---

Design the complete **STREAMR** streaming app UI for **Android TV at 1920×1080**, remote/D-pad driven, 10-foot viewing distance. Dark cinematic neon-noir: "Netflix meets cyberpunk arcade." Design every screen and open-menu variant listed below — no placeholders.

## DESIGN SYSTEM

- **Background:** deep violet-abyss vertical gradient (`#060410` top → `#0E0822` bottom). Video surfaces are pure black. Subtle aurora/orb glow washes in magenta and cyan behind content.
- **Palette:** white text `#F5F5F5`, dim blue-grey `#98AFD5`, faint `#687AA0`; electric magenta primary `#FF00D0`; electric cyan `#00ECF7` for focus rings, LIVE badges, active states; gold `#FFB84D` for ratings.
- **Liquid glass cards:** frosted translucent fill with a top-lit gloss (lighter at top, fading down), 1px semi-transparent white hairline border, 16–22dp corners, soft shadow.
- **Pills & chips:** fully rounded translucent pills; selected pill glows cyan/magenta; unselected are dim glass.
- **Typography:** extra-bold wide-tracked `STREAMR` wordmark; bold 24–32sp section titles; 14–16sp dim metadata.
- **Focus (critical):** the focused card scales to ~1.06 with a springy ease, lifts with a shadow, and wears a **cyan core ring plus a soft outer halo glow** — selection must be unmistakable on any artwork. Unfocused rows dim slightly so the active row reads first.
- **Motion:** hero backdrops crossfade with a slow push-in zoom; hero auto-rotates; live dots pulse; tab switches slide/fade rows.
- **States (mandatory on every list):** loading spinner → content, OR an honest empty/error card showing the reason plus a Retry button. Never a blank screen.

## SCREENS

### 1. Home (the flagship screen)
- **Top nav rail:** section tabs — Live TV, Always on, JioTV, Movies, Series, TATA, maxTV, TG TV, OG & Platforms, StarShare, Fusion — plus search icon, notifications bell with badge, profile avatar. Active tab glows.
- **Section header:** kicker line (`LIVE, RIGHT NOW`) + big section title + filter/sort chips row.
- **Dual hero:** narrow feature card LEFT (live badge or film badge, big title, year · rating · genres meta, genre chips, **▶ Play Live** + Details buttons, full-bleed backdrop with bottom scrim) + wide next-feature card RIGHT (same treatment, no buttons).
- **Poster rails below:** bold section titles (Trending, Top 10 with big rank numerals, platform/genre rails), poster tiles with rounded corners, cyan halo on the focused tile.

### 2. Catalogue section (Movies)
- Same nav + header; dense poster grid with titles, ratings, and quality badges; genre/platform filter chips applied; focused tile scaled with halo.

### 3. Live TV section + programme guide
- Channel rows: logo, name, `provider · category`, ▶ Play.
- **EPG grid:** channels down the left, time slots across, now-line indicator, now/next detail panel for the focused cell.

### 4. Live player overlay (over full-bleed video)
- Channel name + pulsing `🔴 LIVE` badge; `PLAYING · provider · server N · HLS` info line; status line (`Connecting… / Buffering… / Rejoining live…`); now/next programme strip; spinner on stalls; server-hop toast variant.

### 5. Movie/Series player overlay (design in full — flagship player)
- Full-bleed video with cinematic top + bottom gradient scrims.
- **Watch header:** glass back circle, title (bold), `S1 E2 · Episode name` line for series, time/runtime line; action buttons row: **Sources, Audio, Tracks, Episodes, Subtitles**.
- **Source menu open** (`Movie source / quality / language / server`): provider entries (Reload OG · Elfura, Try TG FROST, Try TG OUT) + numbered sources (`1. TG FROST · VidCloud · 1080p · Hindi · HLS`), ✓/highlight on current.
- **Audio menu open** (`Audio track / language`): in-source tracks (`✓ Hindi · AAC · Stereo`) + 🌐 sibling-language entries below that switch source.
- **Tracks menu open** (`Native track controls`): Video quality (adaptive) / Audio tracks / Subtitles / Other source-language jump.
- **Subtitle picker open:** track list with Off option. **Episode picker open:** full episode list with ✓ on current + auto-next toggle.
- Error variant: reason + Retry / Sources buttons.

### 6. Small screens
- Search with scoped results; StarShare login (server URL + user + password); notifications panel; update dialog (version notes + Download/Install).

## DELIVERABLES

1. Home, Movies section, Live TV + EPG, search, login — at 1080p.
2. Live player overlay + full VOD player with all 5 menus as open-state variants + error variant.
3. One component sheet: glass card, pills/chips, buttons, channel row, poster tile, rails, nav rail, focus ring + halo, spinner, status line, error box, dialog.
4. Every list also shown in loading and error/retry states.
