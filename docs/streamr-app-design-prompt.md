# STREAMR — Complete App Design Prompt

> Copy everything below the line into any AI builder, designer brief, or spec doc to recreate the STREAMR streaming app's full design and feature set.
>
> Current release: v5.4.63 (version code 182). Two editions, one brand: **STREAMR for Android TV** (D-pad / remote) and **STREAMR Mobile** (touch). Both install side by side.

---

## 1. App identity

**STREAMR** is a dark, cinematic, liquid-glass streaming app for live TV, movies, and series. It feels alive: backdrops crossfade with a slow push-in zoom, the hero rotates every few seconds, rows dim so the focused row reads first, selection glows with a halo, and playback hands you server / language / quality / subtitle control instead of a bare video rectangle.

Tagline tone: premium, neon-noir, "Netflix meets cyberpunk arcade."

## 2. Design language (both editions)

- **Ground:** deep violet-abyss gradient (`#060410` → `#0E0822`-ish), never pure black except the video surface.
- **TV brand:** electric magenta primary `#FF00D0`, electric cyan `#00ECF7` for focus rings, live badges, and accents; gold `#FFB84D` for ratings; text `#F5F5F5`, dim `#98AFD5`, faint `#687AA0`.
- **Mobile brand:** warm ivory text `#F5F0E6`, muted lavender `#A7A2B8`, rose accent `#E8B4B8` on the same violet abyss.
- **Liquid glass:** frosted translucent cards (top-lit gloss gradient, hairline white edge, 16–26dp corners). On Android 12+ a real background blur sits on a dedicated backing layer — blur must NEVER be applied to a container itself or it melts its own text.
- **Typography:** bold display wordmark with wide letter-spacing for `STREAMR`; section titles bold 18–22sp; metadata dim 12–13sp.
- **Selection (TV):** focused hero/tiles scale to ~1.06 with a springy 250ms ease, lift with translation-Z, and wear a **cyan core ring + outer halo** so selection reads on any artwork.
- **States everywhere:** loading spinners/skeletons, honest empty states with the real reason, and tap-to-retry. No dead blank screens, ever.
- **Motion:** hero crossfade ~360ms + slow Ken Burns zoom; row content slides/fades on tab switch; channel cards pulse a live dot.

## 3. Android TV app — sections (remote / D-pad)

Top nav rail with sections, each with its own kicker line:

| Tab | Name | Contents |
|-----|------|----------|
| 0 | **Live TV** | All live channels: rows by category, channel cards with logos, ▶ Play Live hero |
| 1 | **Always on** | 24/7 streams row |
| 2 | **JioTV** | Jio channel grid (Hindi/English/regional, language-filtered) |
| 3 | **Movies** | Movie catalogue: trending rail, platform rails (Netflix, Prime Video, Disney+, Apple TV, Indian Cinema, Korean Dramas), genre rails (Action, Comedy, Thriller…), Top 10 |
| 4 | **Series** | Series catalogue: trending series, genre rails (Drama, Crime…), platform rails |
| 5 | **TATA** | Tata Play channel list |
| 6 | **maxTV** | maxTV portal channels |
| 7 | **TG TV** | TG provider channels |
| 8 | **OG & Platforms** | OG catalogue + platform rows |
| 9 | **StarShare** | Xtream/Stalker portal: Live / Movies / Series modes, server login |
| 10 | **Fusion** | Fusion portal channels |

- **Home hero:** full-bleed TMDB backdrop of the featured film, title, year · rating · genres, badge chips, Play / Details actions; auto-rotates through trending films; film cards under the remote take the hero over.
- **Second hero card:** the next feature beside the hero (wide card, same treatment).
- **Rows:** poster rails with section titles, filter/sort chips, bell/notifications, search entry, profile entry.
- **Search:** per-section search (Search movies / Search series / Search channels / Search OG catalogue / Search StarShare) with scoped results.
- **Programme guide:** live EPG grid for channels (now/next strip on the player, full guide layout).
- **Health scan:** channels can be auto-checked ("CHECKING n/N · frame confirmed") with working/broken outcomes recorded per channel.

## 4. Android TV app — players

### Live player overlay
- Channel name, `🔴 LIVE` badge, provider + server number + stream type (`PLAYING · TG · server 2 · HLS`).
- Status line: `Connecting…`, `Buffering…`, `Rejoining live…` (blips rejoin the same source; only real refusals hop servers).
- Spinner after first frame on stalls; now/next programme strip; server hop happens silently with a note.
- Errors name the provider + HTTP code; 60-second budget then "No playable picture — Hold OK to retry."

### Movie / Series player overlay (the reference design)
- **Watch header:** back circle, title, season/episode line (`S1 E2 · Episode name`), runtime/quality line.
- **Source menu** ("Movie source / quality / language / server"): provider reload entries (OG · Elfura, TG FROST, TG OUT) + every resolved source as `provider · server · quality · language · format`, current one marked; StarShare titles get a "StarShare stream format" variant.
- **Audio menu** ("Audio track / language"): in-source tracks with language names (Hindi/English/…), codec + channels (`Stereo`, `5.1`), ✓ on active; below them one 🌐 entry per sibling language that switches source directly; remembers Hindi/English preference.
- **Tracks menu** ("Native track controls"): Video quality (adaptive) / Audio tracks / Subtitles / Other source-language jump, with a no-tracks guard.
- **Subtitles:** full subtitle track list with disable option; styled captions.
- **Episodes menu:** full episode list for series with ✓ on current; **auto-next episode** toggle.
- **Behind the scenes (felt, not seen):** dead sources are preflight-probed and ranked so playback starts on a verified source; per-source headers/cookies; ClearKey + Widevine DRM; compatible-decoder fallback; short-clip/bogus-stream guards; resume playback + Continue Watching; crash-safe close with reason.

## 5. Mobile app — 5 bottom tabs (touch)

Floating frosted bottom bar, center icons + labels, glowing accent pill on the active tab. Content scrolls above it.

- **⌂ Home:** 430dp hero (backdrop, scrim, frosted info card: title, year · rating · genres, ▶ Play / ⬇ Download / 📺 Cast / Details), auto-rotating; rails below: Continue Watching, Top 10 Movies, Trending Series, platform rails (Netflix, Prime Video, Disney+, Apple TV, Indian Cinema, Korean Dramas), genre rails. Hero failure shows tap-to-retry.
- **◉ Live:** provider chips (All, TG, Jio, TATA, Portal, Portal 2, Xtream) loading lazily per provider; search + category filter; channel rows with logo, name, `provider · category`, ▶ play + 📺 cast buttons; empty states show the real sanitized reason + ↻ Retry.
- **🎬 Movies / 📺 Series:** genre chips + scoped search with debounce; poster grid; detail dialog (backdrop, title, meta, overview, Play / Download / Cast, episode list for series with stacked label-over-buttons rows).
- **⬇ Saved:** completed downloads with ▶ offline play, delete, storage info; download-complete auto-refresh.

## 6. Mobile app — player (TV parity, touch-sized)

- Opens **landscape-immersive** (bars tucked away), ⛶ toggles portrait; **picture-in-picture** (auto on home-press while playing); double-tap left/right ∓10s with flash; single tap toggles the overlay.
- **Watch header (top):** ‹ back, title, context line (`🔴 LIVE · TG · Movies` / `S1 E2 · Episode name` / source label / `Offline file`), `⇄ n/m` source chip.
- **Bottom bar:** title-free slim deck — seekbar + time (VOD only), buttons: `−10s`, `⏸/▶`, `+10s`, `⇄` source, `☰ Eps` (series), `💬` tracks, `⛶` rotate, `⧉` PiP — horizontally scrollable so nothing squeezes.
- **Source picker:** labeled dialog (`1080p · Hindi · server`, live shows type), ✓ on active.
- **Tracks menu:** Video quality / 🔊 Audio tracks / 💬 Subtitles / ⇄ Other source — same four-way menu as the TV, same no-tracks guard.
- **Episode menu + auto-next:** full series list in-player, ✓ on current, next episode plays automatically at ENDED.
- **Status pill + error box:** center frosted pill for `Buffering…`, `Source 2 of 5 · …`, `Trying source 3…`; fatal errors open a box with the reason + **↻ Retry** and **⇄ Sources** buttons.
- **Resume:** per-title AND per-episode positions; finished titles clear.

## 7. Cross-edition features

- **📺 Play on TV (cast):** phone discovers TVs on the same Wi-Fi (LAN), warns on mobile data, offers manual TV-IP entry (remembered); sends live channels + VOD (tmdb/type/S/E) to the TV app, which opens them directly.
- **⬇ Downloads:** MP4 download with headers via DownloadManager into Saved; stream-only sources honestly say downloads need an MP4.
- **In-app Update:** checks the `latest` release, downloads the matching APK (TV arm32/arm64, Mobile arm32/arm64), installs over the current build; SHA-256 verified manifest.
- **Continue Watching:** shared recent-titles shelf on both editions.
- **Side-by-side install:** TV (`com.akshansh.aktv`) and Mobile (`… .mobile`) editions coexist; per-edition launcher icons.

## 8. Content & sources (what fills the shelves)

- **Live:** TG, JJTV, JioTV (auto-following numbered playlist with fallbacks), Tata Play, Stalker portals (Portal, Fusion/Portal 2 with disk cache + remembered endpoints), Xtream/StarShare (live + VOD + series).
- **VOD:** three Frost providers in order (TG FROST → TG OUT → OG/Elfura servers), each retried fresh once; multi-quality, multi-language (Hindi/English/regional), subtitles; StarShare direct MP4/HLS for portal VOD.
- **Catalogue metadata:** TMDB posters/backdrops, ratings, years, genres, overviews, episode lists with stills.

## 9. Non-negotiable UX rules

1. Every list: loading → content | reason + retry. Never blank, never eternal spinner.
2. Every failure names the what and the next action (Retry / Sources / other provider).
3. No secrets on screen: URLs, keys, cookies are never shown — reasons are sanitized.
4. TV: everything reachable + visible by D-pad; focus halo always obvious; OK plays, Back retreats one level.
5. Mobile: thumb-reachable primary actions; landscape-first video; rotation + PiP always available.
6. Playback never dies silently: hop → note → recover, or explain with actions.
7. New features ship on BOTH editions' designs unless physically impossible (D-pad vs touch).
