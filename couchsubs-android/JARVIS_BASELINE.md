# JARVIS 2.0 — baseline checkpoint

Upstream: https://github.com/yorulmazsinan/couchsubs
Pinned upstream commit: `1eb4feb87d490fd6001b40d91ec9bde065d1c0a5`.
Upstream Android CI evidence: https://github.com/yorulmazsinan/couchsubs/actions/runs/49776932946 (JVM tests and native debug APK succeeded).
License: retain upstream AGPL-3.0 and all notices; honor third-party licenses.

## Gate 1: unchanged application baseline

Only this checkpoint document is added. No application code or upstream build configuration is changed. Run upstream `android-app` CI (JDK 17, Gradle 8.11.1, NDK 27.0.12077973, CMake 3.22.1) and record job results, APK checksum and ABI. The upstream workflow includes native Chiaki submodules and tests before APK packaging. Do not bypass failed tests or use a skip-native APK as Remote Play evidence.

The upstream private game-pack store is unavailable to this fork; do not supply, seek or copy private credentials. A debug build without those assets is acceptable only if explicitly documented. TV assets are fetched from upstream releases with checksum checks. No paid API calls, account tokens, private data, or personal voice samples belong in this public repository.

## Subsequent gates (not started)

- Independent Android application ID/signing identity before installing any modified APK alongside the official app. Never uninstall the existing official or private app to test this fork.
- Actual device test: PS5 connection, native video and sound, OCR, subtitle stability, and Turkish passthrough. Keep screen translation and dubbing separate. Collect local redacted timing and rejection diagnostics.
- Test translation against fixed reference cases; compare speed, meaning, OCR errors and duplication.
- Integrate professional dubbing only with explicit credit limits, approved voices, offline WAV reuse, and no automatic duplicate charges. Test with a mock provider first.
- Document all source changes and comply with AGPL distribution/source obligations.

No existing private project is modified by this branch. No secrets are included. Do not mark any gate complete from a successful build alone.

## CI activation

Fork Android workflow verified active on 2026-12-17. Trigger the first baseline run with this documentation-only commit on the existing Android feature branch. Keep the upstream application and workflow unchanged. Record the run result before any implementation changes.

## JARVIS 2.0 integration checkpoint

The Android fork uses `io.jarvis.dubbing.v2`. Device TTS stays available. Native Turkish mode bypasses the translation engine. The existing provider uses `gpt-6-luna` with `reasoning_effort=none` as its default OpenAI model. Both cloud translation and professional live generation start disabled.

Professional generation uses explicitly configured Voice IDs, a Keystore-protected API key, a session credit reservation and an app-private WAV archive. An ambiguous generation leaves a durable lock. Archive import accepts this archive format. The old JARVIS archive needs a compatibility check before migration. The provider metadata and dialogue endpoint still need account verification. No billable API requests were made.

The selected plain-JVM regression suite passed 111 tests. This used Android SDK compile stubs, the real subtitle and voice code, and a small Services test stand-in. The full Gradle suite and native packaging are CI gates. Cloud returned HTTP 403 on the Gradle distribution and GitHub Actions API.

The release workflow needs repository Actions secrets `JARVIS_ANDROID_KEYSTORE_BASE64`, `JARVIS_ANDROID_KEYSTORE_PASSWORD` and `JARVIS_ANDROID_KEY_ALIAS`. Keep an encrypted backup of the same key outside GitHub for future updates. The workflow checks the ARM64 Chiaki library and APK signature, then publishes the APK and SHA-256. The fork can build without upstream private game packs. The local game pack importer remains available.

Device acceptance starts with Remote Play video and sound, native Turkish mode using device TTS, and locally imported packs. A separately authorized paid session should then verify Luna, one new ElevenLabs replik, and playback of that same WAV after restarting the app with live generation disabled.

## Alpha 3 streaming candidate

Base: `1b17f9df8ddb32e960f1703bb0a3f6910fd401e2` (Alpha 2, preserved on feat/android-jarvis-baseline). Phone-only live playback uses incremental PCM from the existing WebSocket, a bounded sample-aligned buffer and the existing serial audio worker. A 40 ms prebuffer is a design target, not a measured latency. Provider completion and full PCM validation still gate the WAV archive. No change to paid request authorization, account quota checks, API/model selection, cache identity, signing, TV playback or translation. No provider requests were made. New local regression tests cover early chunks, atomic cache, partial errors and sample alignment; CI and phone performance remain to be verified. No socket reuse or speaking-rate changes in this candidate.

## Alpha 4 candidate

Preserves Alpha 3 (7031892249d10ae53c9218ce600fc56af135343c), phone streaming, archive identity, PSN/TV preferences and signing. Explicit user-reviewed recovery performs metadata-only validation, retains the lock on failure, and never starts a paid session or retries an ambiguous request automatically. API-key limit must be checked by the user at ElevenLabs. Native dubbing uses a 125 ms minimum scan interval at normal thermal level, limits identical-frame reuse and caps clean partial-line waiting at 100 ms; existing misread checks and thermal throttling remain. Optional native Turkish prompts use a small exact command list, two fresh OCR reads, repeat suppression, dialogue/menu guard, and the existing selected OCR region. No full-screen or arbitrary HUD recognition promised. Tests and real console verification pending; no external API requests.

## Alpha 5 candidate

Base Alpha 4 preserved. Restores normal 200 ms OCR interval and prior partial-line hold, enables 150 ms scans only with existing fast-detection option during dubbing, retains thermal protections and native fresh read reuse cap. New confidence guard requires independent fresh agreement for lower-confidence dialogue, leaves confident/empty frames on normal path; uncertain text can still be missed and confidence is not a spelling guarantee. Native prompt path strips supported controller glyphs only for recognised commands, supports a limited object-action suffix set, filters them from dialogue even when prompt dubbing is off; optional prompt path still requires two fresh readings. Phone streaming and cached WAV playback offer 100/105/110/115% speed at unchanged pitch, default 105%; unsupported playback speed falls back to normal. Provider requests, audio archive identity, credit recovery, TV output, connection settings unchanged. No API requests. CI and real PS5 tests pending.

## Alpha 6 candidate

Upstream main 41b6a343 unchanged; latest upstream changes are TV identification only. Default source reading cadence, reuse, and English filtering are restored to upstream behavior; optional extra Turkish OCR verification is off by default, with explicit warning. Native source path, optional HUD reader, voice streaming, archive and budget retained. Voice standard-rate confirmation uses documented GET /v2/voices exact ID + include_custom_rates=false; if only unfiltered list contains ID it is custom-rate, blocked until an authoritative account-specific multiplier is available. No assumption based on sharing.rate or missing fiat_rate. Standard voices of any accessible category may pass exact filtered lookup, no automatic add or paid request. API errors sanitized, session limit stored and active/previous budget labels separated, service stop reason visible. Three new mock tests; CI and real account/game test pending. No real API spending. References: https://elevenlabs.io/docs/api-reference/voices/search and https://elevenlabs.io/docs/help-center/product/voices/voice-library/what-are-custom-rates-and-credit-multipliers

## Alpha 7 candidate

Professional capture submits all accepted utterances to a bounded FIFO (24 pending preparation, 3 pending playback); no DiscardOldestPolicy. Backpressure on preparation only, and unsubmitted items expire at 20 s before provider access. Already generated audio is not deliberately evicted; explicit overflow/cancellation/error counters. Serial provider and budget/pending protection retained. Phone playback per-utterance adaptive speed from user base to 1.25x according to age/backlog, pitch preserved if device supports it, TV unchanged. Merge wrapped native subtitle rows into a single utterance, retain explicit speaker changes; narrow HUD exclusions from Dying Light test. Existing archive keys remain valid for identical text but newly merged text is a new request. Diagnostic counters are process lifetime, not independent OCR accuracy measurements, no real game timing verified. Five new tests, CI pending.

## Alpha 8 candidate — transport first, not parallel billing

Default live account verification: pessimistic 5-second / 4-quote allowance, refreshed earlier below 100 credits. No provider balance increase within the same session; preview always checks fresh. Existing durable pending flag, local session cap, standard-rate verification, no-overage verification, exact archive identity, and no automatic paid retry retained. The server-side API key cap must remain configured; external account changes during the short window are only visible on refresh. Optional experimental v4 Turbo Multi-Context transport: one independent context per utterance, explicit close_context and matching context_id/is_final, reuse socket between utterances, idle close after 12 s. Actual provider compatibility unverified; defaults off, no automatic fallback after text, old path remains. Serial generation deliberately retained pending a durable per-request ledger and actual provider validation. No OCR/translation engine changes. New mock tests and credit-window unit tests; CI pending.

Alpha 8 follow-up: metadata-only account priming at live-session start; a rejected quote consumes no local allowance. Debit occurs after the durable session reservation, and release only on a confirmed pre-text failure. Still no paid automatic retry.

Transport follow-up: experimental upgrade overlaps durable reservation. A confirmed pre-text upgrade failure falls back to the legacy socket using the same reservation and disables experimental mode for that live session; after text, no fallback/retry. Connection status shown in diagnostics. Idle connection closed at stop when no context is active.

Alpha 8 OCR follow-up: opt-in smart subtitle tracking. Dense exact two-polarity high-contrast stroke mask across selected ROI, no fuzzy acceptance or image rewriting. Only two independent identical confident OCR results establish a reusable anchor; max two skips, force new OCR once 400 ms from last real read at next eligible frame. Empty, uncertain, changed, oversized, menu, phone, card, guarded and hot cases fall back; original coarse path remains when disabled. Fast setting permits 150 ms normal thermal schedule, existing 200/500/1000 ms thermal protection unchanged. Diagnostics track smart real reads vs reused frames; synthetic tests are not proof of game recall or thermal improvement. No OCR model/translation engine replaced.

Recall-first correction (supersedes stroke-mask reuse): exact comparison of every luma pixel, including low contrast and punctuation changes; no coarse-signature fallback while enabled, even in special/uncertain scenes. Short (<12 letters per row), low-confidence, empty readings never reused; at most one reuse and force real OCR at next eligible frame after 250 ms. Default on for unset preference; existing explicit preference preserved. 150 ms normal fast cadence and existing thermal limits retained. Motion can cause more OCR, so previous CPU-savings estimates no longer apply. No capture guarantee for subtitles that appear/disappear between sampled frames or while OCR is busy. Synthetic regression tests updated; actual device recall, latency and heat remain unverified.

## Alpha 9 candidate — rapid capture and duration-aware playback

Separate branch from verified Alpha 8 commit 5f6f5bc. Default experimental rapid-dialogue option: 50 ms ROI sampling independently of OCR busy state, FIFO at most 5 samples, expiry 250 ms, exact duplicate coalescing only, chronological OCR submission at existing thermal cadence. Disable buffer in GTA 6 special phone/card path, menu, demo, full-screen and high/critical thermal cases; no unsupported frame metadata reuse. Original selected region and OCR engine unchanged. Samples are bounded; overload/expiry counters measure frames, not confirmed subtitle losses. Narrow single-fresh-frame fast acceptance after existing scene/HUD filters: OCR confidence >=.90, centered known short EN/TR dialogue or named complete short line; allow two-letter dialogue and bypass partial hold for accepted cases. Existing ambiguity and provider safeguards remain. Duration-aware speed uses estimated queued text lengths updated with finalized WAV duration; 1.25x cap and pitch preserved, no provider regeneration. Parallel paid synthesis and translation queue redesign deferred. New JVM regression tests; actual device results pending.

Alpha 9 follow-up: early unnamed speech restricted to centered lower subtitle area; bare 'Al' remains ambiguous with a UI prompt; 'Al!' accepted if confident. Narrow uppercase action-label exception only for trusted short dialogue. Professional rapid mode translation FIFO capacity raised from 4 to 12 with counters for capacity/expiry/cancel removals; preexisting stale deadlines and display-oriented result suppression remain. No parallel paid synthesis or translation engine replacement.

## Alpha 14 synchronization checkpoint

Source baseline is Alpha 13 at `899d4d25a83e13979cad5cbb9a644f779b637eb1`. The Alpha 14 branch targets `io.jarvis.dubbing.v2`, version `2.0.0-alpha.14`, version code `14`.

- Screen sharing converts the selected RGBA region directly to OCR luminance between previews. PS5 retains direct decoder-luma copying. Fast professional capture retains the latest eligible frame even while consuming the FIFO. The 100 ms OCR interval requires fast reading and rapid dialogue at normal thermal level.
- Native Turkish and pack matches can preload exact archived audio on a separate bounded worker. The 3 MiB WAV cache uses the same text, model, and Voice ID identity as the disk archive. Audio starts in acceptance order and uses one serial output worker. Pack tables store hashed lookup keys rather than playback order. Preparation uses observed subtitles, with no speculative TTS.
- The Android log reports P50, P95, and sample count per stage. Capture starts at the first observed candidate frame. Media command timestamps and the first reported output timestamps are separate. TV and Bluetooth acoustic onset and the actual first visible subtitle require external measurement.
- Opted-in Multi-Context opens a reusable socket after the live session balance check. Context and text frames still require the same model and a durable reservation. Paid generation stays serialized. The local PCM path reduces copying and requests a smaller start threshold on Android 12 or newer where supported.
- Release CI fetches the Alpha 13 APK and its `SHA256SUMS` from artifact `17282665720` in Actions run `50420542656` after checking the source commit and artifact digest. It checks the reference metadata and compares its signer with the pinned Alpha 12 baseline and the Alpha 14 signing key. Both the JVM suite and Android 14 capture instrumentation must pass before ARM64 packaging. The verified Alpha 14 build and SHA-256 would be uploaded together as `jarvis-android-arm64`.

Local checkpoint on `73d56ddd`: 95 distinct JVM tests passed. The local check compiled selected Android classes against API 34 signatures, with Services and session state stand-ins. Tests covered burst ordering, native Turkish, game-pack selection, late speaker labels, caption repeats, capture interruption, WebSocket fallback, credit protection, and WAV reuse. A separate check compiled the OCR reader against the ML Kit libraries and compared PS5 and screen-sharing crop output in both orientations. Provider tests used only a loopback mock server.

The Alpha 13 artifact archive ref was unavailable, and GitHub Actions API access returned HTTP 403. Full Gradle and Android instrumentation results, signed APK metadata, certificate continuity, physical latency, game footage, and phone/Bluetooth/TV playback remain pending.
