# LiteHU

A lightweight **wireless Android Auto receiver** for Android head units. It's built for slow
CPUs and low memory, and puts responsiveness first.

**Download:** type **is.gd/litehu** into the head unit's browser, or use [LiteHU.apk (latest release)](../../releases/latest/download/LiteHU.apk).
that link in the head unit's browser and install it.

> Unofficial and not affiliated with Google. Android Auto is a trademark of Google LLC.

## How it stays fast on weak hardware

- **No libraries.** It uses plain Android framework code with a hand-written protobuf codec.
  The APK is small and starts quickly.
- **Low-latency video.** Hardware H.264 decoding runs in asynchronous mode. Each frame goes
  straight from the network into the decoder and is shown as soon as it's decoded. There's no
  frame pacing or buffering queue, and `KEY_LOW_LATENCY` is used where the decoder supports it.
- **Lag can't build up.** If the decoder falls behind, the backlog is dropped and decoding
  resumes at the next keyframe.
- **Fast touch.** Touch input is sent on a dedicated high-priority thread, and drag events are
  merged so only the newest position is ever waiting to be sent.
- **No CPU spent on scaling.** The display compositor scales the video, which is sized so the
  Android Auto UI fills the screen exactly without black bars.
- **Low-latency Wi-Fi.** A Wi-Fi low-latency lock is held during a session, and TCP_NODELAY and
  DSCP EF are set on the socket.
- **30 fps by default** with 720p or smaller video, chosen to match the screen. 60 fps is
  optional.

## How it connects quickly

The service starts at boot and gets everything ready before the phone looks for it: the
hotspot, the TCP listener, the Bluetooth service and the TLS context. When it starts, it
prompts the last phone that connected first, then other paired phones, and it re-prompts
after a disconnect.

Wireless flow: the head unit and phone are paired over Bluetooth. The phone connects to the
app's Android Auto Wireless Bluetooth service and receives the hotspot's name, password and
IP. It then joins the hotspot and opens TCP port 5288.

## Setup

1. Install the APK, open **LiteHU**, and grant the permissions.
2. If the APK wasn't built with a certificate, tap **Import certificate** and pick your PEM
   certificate and private key (one file containing both, or two files).
3. Pair your phone with the head unit in Android's Bluetooth settings, then tap **Connect now**.
4. Optional: tap **Allow auto-open** so projection opens by itself when the phone connects.

### Direct Wi-Fi (when a built-in Android Auto app keeps taking over)

Tick **Direct Wi-Fi** under **Wi-Fi** and save. LiteHU then leaves Bluetooth alone and connects to
the phone's own head unit server on port 5277:

1. On the phone, open Android Auto settings and tap the version repeatedly to unlock developer
   settings. Turn off wireless Android Auto.
2. Put both on the same Wi-Fi: the phone on the head unit's hotspot, or the head unit on the phone's.
3. On the phone, choose **Start head unit server** from the Android Auto settings menu.

If something fails, tap **Copy log** or **Share log**.

### Certificate

Android Auto phones only talk to head units that present a certificate signed by Google.
**This repository contains no certificate or key.** To bundle one into release builds, add
these repository secrets:

| Secret | Contents |
| --- | --- |
| `AA_CERT` | PEM certificate (`-----BEGIN CERTIFICATE-----` ...) |
| `AA_KEY` | PEM private key (PKCS#8 or PKCS#1) |

Anything bundled this way is inside the published APK.

### Requirements and limits

- The head unit's Bluetooth must be available to apps through Android's Bluetooth stack. Some
  units use a separate Bluetooth module, which apps can't reach.
- The head unit must support a local-only hotspot. Otherwise, turn on its hotspot manually and
  enter the details under **Wi-Fi**. 5 GHz gives the best results.
- This first version supports wireless only, not wired USB.

## Building

Push a tag such as `v0.1.0` and GitHub Actions builds a signed APK and attaches it to a
release. To build locally, run `gradle :app:assembleRelease` (requires Gradle 8.11 and the
Android SDK).

## License

GPL-3.0
