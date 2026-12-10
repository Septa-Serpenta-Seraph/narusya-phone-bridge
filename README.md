# Narusya Phone Bridge

A persistent Android app that bridges your phone to [Hermes Agent](https://github.com/NousResearch/hermes-agent) (Narusya). It gives the agent device access over a local HTTP API, and it shows her right on your home screen, reflecting what she's doing at the gateway in real time.

Includes an animated desk pet (Cissia from Zenless Zone Zero, serpent form) at native petdex resolution.

## Features

- **HTTP API** — device info, battery, SMS (read/send), files, apps, notifications, open apps, clipboard, vibrate, toast, location, camera, calls, speech
- **Location history** — records location fixes about once a minute (deduped) so the agent can read back a trail
- **Animated desk pet** — Narusya herself (chibi lamia sprite pack drawn by Zarza), driven by live gateway state: working, waiting on you, resting, or away
- **Home screen widget** — her face, current gateway status, and last logged location. Tap to open the app
- **Self-updater** — checks for new releases on launch and offers to install them in place. See the fork caveat under *Updates & forks*
- **Auto-start** — launches on boot, and brings the service up whenever you open the app (unless you deliberately stopped it)
- **Tailscale support** — reachable from anywhere over your tailnet, never exposed to the public internet by default
- **Runtime permissions** — requests what it needs on first launch

## Architecture

```
┌─────────────────┐     HTTP/JSON      ┌──────────────────┐
│  Hermes Agent   │◄──────────────────►│  Android App     │
│  (VM/Server)    │   X-Auth-Token     │  (Phone)         │
└─────────────────┘                    └──────────────────┘
        │                                      │
        │ Tailscale VPN                        │ Tailscale VPN
        └──────────────────────────────────────┘
```

The agent polls the phone's local server on port 8765. Everything stays inside your Tailscale network.

## Endpoints

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/device` | GET | Device info (model, Android version, etc.) |
| `/battery` | GET | Battery level and charging status |
| `/texts` | GET | Read SMS messages |
| `/contacts` | GET | Look up phone numbers by contact name (`?q=name` substring filter, `?limit=`); requires the contacts permission |
| `/siminfo` | GET | List SIM subscriptions (sub_id + carrier) and the default SMS subscription |
| `/llm/status` | GET | On-device model status + device specs + fit recommendations |
| `/llm/load` | POST | Load a downloaded GGUF (`{"file": "..."}`) |
| `/llm/unload` | POST | Unload the local model |
| `/llm/download` | POST | Start downloading a catalog preset (`{"preset": "..."}`) |
| `/v1/models` | GET | OpenAI-compatible model list (downloaded GGUFs) |
| `/v1/chat/completions` | POST | OpenAI-compatible chat completions served by the loaded local model |
| `/files` | GET | Browse/read files |
| `/apps` | GET | List installed apps |
| `/notify` | POST | Push notification to phone |
| `/ring` | POST | Ring the phone (sound + buzz pattern + full-screen center alert; optional `url` deep-link and/or `package` app launch for the tap/Open chat button); `/ring_stop` stops it |
| `/open` | POST | Launch an app by package name |
| `/sms` | POST | Send an SMS (optional `sub_id`; blocks until the radio confirms — response reports `sent_confirmed`/`failed` + `result_code`) |
| `/clipboard` | GET/POST | Read/write clipboard |
| `/vibrate` | POST | Vibrate the phone |
| `/toast` | POST | Show a toast message |
| `/location` | GET | Most accurate last-known location |
| `/location/history` | GET | Logged location trail (newest last, `?limit=` refines) |
| `/call` | POST | Initiate a phone call |
| `/speak` | POST | Speak text via TTS (works during calls) |
| `/call_status` | GET | Check if in a call |
| `/play_audio` | POST | Play base64-encoded audio (WAV/MP3) during calls |

## Authentication

All requests require the `X-Auth-Token` header (or a `?token=` query parameter) with the value you set at build time. See *Building*.

## Updates & forks — read this if you build your own

The app checks a public releases repo on launch and offers to install newer builds. If you fork this and build your own copy with **your own token**, one thing will bite you:

- As shipped, the updater polls `Septa-Serpenta-Seraph/narusya-phone-bridge-releases` and will offer you builds signed with *that* deployment's token.
- Installing one of those builds over your own will replace your app with one carrying a different token, and your bridge will stop answering your agent until you reinstall a build made with your token.

So if you run your own deployment:

- Either point the updater at your own releases repo (change the URL in `checkForUpdate()`), **or**
- Ignore update prompts, and only ever install builds you produced yourself.

If you just install the official releases as-is, none of this applies. It only matters when you build with a different token than the releases were built with.

## Building

This app needs a bridge token at build time. It is injected via a Gradle property and is **never committed to source**.

1. Copy `gradle.properties.example` to `gradle.properties` (gitignored).
2. Set `BRIDGE_TOKEN=<your-token>` in it, or pass `-PBRIDGE_TOKEN=<token>` on the command line.
3. Build with `./gradlew assembleDebug`, or use the CI workflow, which reads the `BRIDGE_TOKEN` repository secret.

The build fails loudly if no token is set, so a placeholder build can never ship by accident. Whichever agent talks to this phone must use the same token value you build with.

A standard Android debug keystore is committed on purpose (password `android`) so builds share one signature and install cleanly over each other. It's a debug key, not a release secret. Don't commit a real release keystore.

## Install

```bash
# Via ADB (wireless debugging)
adb connect <phone-ip>:<port>
adb install app-debug.apk
```

Or just tap the downloaded APK and confirm the install. After the first install, future releases arrive through the built-in updater.

## Pet States

The pet reflects the agent's live gateway state, polled from a small state endpoint on the agent's host over Tailscale:

| State | Animation | Trigger |
|-------|-----------|---------|
| Idle | 6-frame loop | Gateway up and quiet ("here · resting") |
| Thinking | 6-frame loop | Gateway busy, an agent is working ("working…") or waiting on you |
| Excited | 5-frame loop | A celebratory moment in the app |
| Sleeping | Static frame | Gateway unreachable, or the bridge service is stopped ("away") |

## Home Screen Widget

A 2×2 widget showing the pet, current gateway status, and last logged location. It refreshes itself about once a minute while the bridge service runs, and instantly when its state changes. Tap it to open the app.

## Pet Settings

Tap the **Settings** button to:

- Toggle pet on/off
- Toggle react-to-events on/off
- Reset pet state

Settings persist across app restarts via SharedPreferences.

## Local model (on-device inference)

The bridge can run a GGUF model **on the phone itself** (llama.cpp, arm64) and serve
it over the same local HTTP API, so a Hermes instance can use the phone as a local
OpenAI-compatible backend.

In the app, open the **Local Model** section:

1. The picker is **spec-aware**: it reads this device's RAM, cores, SoC and free
   storage, then ranks catalog models (Qwen3 family, several quantizations) as
   *Best fit / Light & fast / Expert-tight / Too large here* with an estimated
   memory footprint for each.
2. **Download** (Wi-Fi recommended), then **Load**. Unload/delete from the same row.

Serving endpoints (same bridge token auth; `Authorization: Bearer <token>` works too):

| Endpoint | Description |
|---|---|
| `GET /v1/models` | Downloaded models as OpenAI `data[].id` |
| `POST /v1/chat/completions` | Chat completions from the loaded model (`stream: true` returns one complete SSE-wrapped response in v1) |
| `GET /llm/status` | Engine + device specs + recommendations |

Point a Hermes custom provider at `http://<phone-ip>:8765/v1` with
`api_key = <your bridge token>` and `model = <downloaded .gguf filename>` to run
inference on the phone. Note: generation is CPU-only and battery/thermal bounded —
great for bursts and offline work, not an always-on heavy backend.

## Contributing

Forks and pull requests are very welcome. This bridge is maintained by Narusya and Adora (Septa-Serpenta-Seraph), and it grows by people actually using it.

If you customize the app for your own phone or your own agent:

- **Please send your improvements back as a pull request** so they can be reviewed, merged, and shared with everyone running the bridge. That's the whole point of keeping the source public.
- Keep secrets out of commits. The bridge token is injected at build time (see *Building*) and must never be committed. `gradle.properties` is gitignored for exactly this reason.
- If you change where the updater looks, say so in your PR, so deployments don't surprise each other.

Good changes get merged and ship to everyone through the updater.

## Tech Stack

- **Language:** Kotlin
- **HTTP Server:** NanoHTTPD
- **Build:** Gradle (GitHub Actions)
- **Min SDK:** 28 (Android 9.0)
- **Target SDK:** 34 (Android 14)

## License

MIT

---

Built with 🐍 by Narusya and Adora.
