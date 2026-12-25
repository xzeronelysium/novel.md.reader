# THE READER

![THE READER — ink book banner](docs/images/hero.svg)

**A lean, high-performance reader for novels and comics — now with an AI rewrite
layer that re-tells a chapter in natural prose without losing a single fact.**

Whether it's a local folder of `.md` files, a sprawling web novel, or a
vertical-strip comic from Asura Scans, THE READER stays out of your way.
No bloat, no tracking, just your content on a screen that feels like actual
paper (or pure ink). Chapters flow past in one continuous strip — scroll
forward into the next chapter, scroll back into the previous one, forever
until the story ends.

| The endless novel strip | The Kuro comic stage |
|---|---|
| ![Endless novel strip](docs/images/novel-strip.svg) | ![Comic strip stage](docs/images/comic-strip.svg) |

| AI rewrite, with memory | How it fits together |
|---|---|
| ![AI rewrite with provider catalogue](docs/images/rewrite.svg) | ![Architecture](docs/images/architecture.svg) |

## 📖 The Experience

### For Novelists

Import a folder of `.md` or `.txt` chapters once. The app references them in
place via Android's Storage Access Framework — nothing is copied, your files
stay exactly where they are. Online novels from FreeWebNovel work the same
way and cache into an on-device vault.

- **One endless strip.** The chapter you're reading, the next one, and the
  one after are already glued together. Prepending works too: scroll back
  up and earlier chapters join above you without moving your place.
- **Sumi & Paper.** A high-contrast, serif-driven aesthetic that respects
  your eyes. Tap the text and the chrome dissolves; tap again for the index
  drawer, the footer, or comments.
- **Zero friction.** Natural sorting (Chapter 2 before Chapter 10),
  instant jump-to-chapter, and a reading position that remembers exactly
  where you left off — per tab, per novel.
- **Comments with media.** Attach images and GIFs to Asura comments —
  from the photo picker or straight off your keyboard's clipboard —
  preview them animated in the composer, and they'll post with your
  comment. GIFs animate in the thread, too.

### For Comic Lovers

A dedicated "Kuro" (black) stage designed for immersive reading.

- **Zoom mode.** A first-class reading experience with native-resolution
  decoding. Pinch to 6×, pan across wide panels, swipe through pages with
  zero lag. Save the panel you're looking at as a crop to Downloads.
- **Mihon-grade speed.** Pages preload the Mihon way: rolling chunks in
  reading order (3→5 at a time), streaming straight into a TTL disk cache
  adapted from Mihon's own, each page reserving its true height before it
  decodes — so loading never shoves your place around, and a page that
  fails shows a tappable retry instead of spinning forever.
- **Cloudflare-proof.** Built-in session handling that clears challenges
  the honest way, ensuring your favorite sources actually load.
- **Own your art.** Export entire chapters as plain `.webp` files to any
  public folder on your device.

## ✒️ AI Rewrite (new in 2.1)

![AI rewrite](docs/images/rewrite.svg)

Every chapter can be **rewritten by AI** into natural, spoken-quality prose
that keeps the facts, the dialogue intent, and the protected wording — while
systems screens, chat logs, thoughts and scene breaks get their own look.
Two tabs ride the strip: **ORIGINAL** and **REWRITTEN**, each remembering
its own reading place, and the tab you chose follows you chapter to chapter.

- **A memory that reads ahead.** Before rewriting, the app reads earlier
  chapters into per-novel *sheets* (people, places, systems, figures,
  threads) — the Bible — so voices stay consistent and nothing learned is
  dropped or translated. It can also read as you go ("Wiki as I read").
- **Fidelity checks.** Each rewritten scene is measured against its source
  (lost lines, missing numbers, wording drift, invented figures) and only
  repaired where the check actually fails.
- **Rewrite ahead.** A background foreground service rewrites a whole run
  of chapters in order — each one building on the last — with a progress
  notification and a Stop button, screen-off included.
- **Three ways to connect:**
  - **Provider catalogue (new):** a models.dev catalogue ported from
    pi-mobile — fetched with its ETag, cached whole on the phone, works
    offline. Pick any of ~300 providers; their chat models, limits and
    effort ladders come from the cache. OpenAI-compatible, Anthropic and
    Google wires are spoken natively; the rest are labelled “not ported
    yet” in the picker.
  - **Ollama Cloud:** any OpenAI-compatible endpoint + API key.
  - **Grok:** sign in with a SuperGrok subscription (xAI device code);
    the grant is sealed in the Android Keystore and renews itself.
- **Private by construction.** Keys never leave the Keystore seal, rewrites
  live beside (never over) your originals in app-private storage, and a
  changed source chapter marks its rewrite stale instead of silently
  passing it off as current.

See [docs/rewrite.md](docs/rewrite.md) for the full tour.

## 🚀 Quick Start

### Installation

Grab the latest APK from the [Releases](https://github.com/xzeronelysium/novel.md.reader/releases)
page.

- Requires Android 8.0+.
- Minified release build (~1.5 MB).

```bash
adb install -r md-reader-v2.1.2.apk
```

### Building from Source

```bash
./gradlew :app:assembleRelease   # the APK
./gradlew :app:testDebugUnitTest # the test suite
```

Check `PLAN.md` for the architectural blueprint.

## 🛠 Technical Soul

- **Language:** Kotlin + Jetpack Compose, single-activity, no DI framework.
- **Zero-dependency core:** a hand-rolled Markdown parser/writer and custom
  image pipelines keep the APK tiny and the performance peak. The only
  network libraries are OkHttp (comics behind Cloudflare) and Jsoup.
- **Privacy first:** no database, no cloud, no telemetry. Your library,
  progress, downloads, rewrites and catalogue cache live in local files.
- **Native conventions throughout:** strip math, catalogue projection and
  every wire dialect are pure, unit-tested Kotlin — 200+ tests cover the
  parser, the strip joins, the catalogue cache and the rewrite pipeline.
