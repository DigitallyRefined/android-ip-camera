# Android IP Camera

[![GitHub Actions Workflow Status](https://img.shields.io/github/actions/workflow/status/DigitallyRefined/android-ip-camera/reproducible-build.yml)](https://github.com/DigitallyRefined/android-ip-camera/actions/workflows/reproducible-build.yml)
[![downloads](https://img.shields.io/github/downloads/DigitallyRefined/android-ip-camera/total.svg)](https://github.com/DigitallyRefined/android-ip-camera/releases)
[![downloads](https://img.shields.io/github/downloads/DigitallyRefined/android-ip-camera/latest/total.svg)](https://github.com/DigitallyRefined/android-ip-camera/releases/latest)
[![Sponsor](https://img.shields.io/badge/Sponsor-gray?logo=githubsponsors&logoColor=FF69B4)](https://github.com/sponsors/DigitallyRefined)

Turn your Android device into a remote security IP camera

[![Screenshot](screenshot.webp)](https://github.com/DigitallyRefined/android-ip-camera/tree/main/fastlane/metadata/android/en-US/images/phoneScreenshots)

## 📲 Install

<div align="center">
<a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.github.digitallyrefined.androidipcamera%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FDigitallyRefined%2Fandroid-ip-camera%22%2C%22author%22%3A%22DigitallyRefined%22%2C%22name%22%3A%22Android%20IP%20Camera%22%7D" target="_blank">
<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/refs/heads/main/assets/graphics/badge_obtainium.png"
alt="Get it on Obtainium" align="center" height="70" /></a>

<a href="https://github.com/DigitallyRefined/android-ip-camera/releases/latest">
<img src="https://user-images.githubusercontent.com/69304392/148696068-0cfea65d-b18f-4685-82b5-329a330b1c0d.png"
alt="Get it on GitHub" align="center" height="70" /></a>

<a href="https://f-droid.org/en/packages/com.github.digitallyrefined.androidipcamera/" target="_blank">
<img src="https://f-droid.org/badge/get-it-on.png"
alt="Get it on F-Droid" align="center" height="70" /></a>
</div>

## Features

* 🌎 Built-in MJPEG/H.264 server for browsers, video apps and NVRs, with [Frigate](https://github.com/blakeblackshear/frigate) and [Home Assistant](https://www.home-assistant.io/) support.
* 🎛️ Remote web control panel for live view, camera, image, recording and zoom controls.
* 🎙️ Live microphone audio and two-way push-to-talk in the web interface.
* ☁️ Optional [OpenTunnel](https://github.com/anomalyco/opentunnel) remote access (can be [self-hosted](https://github.com/DigitallyRefined/android-ip-camera/tree/main/opentunnel-server)).
* 🤳 Main and selfie cameras.
* 🏃 Motion detection, notifications, event and continuous recording, with automatic cleanup.
* 🎯 Motion zones and recording schedules.
* 🧠 Optional on-device person, animal and vehicle detection with ONVIF object events.
* 🔊 Optional adaptive sound detection and YAMNet classification with ONVIF sound events.
* 🚨 Web-controlled siren and multi-level torch brightness.
* 🕶️ Blackout and blur privacy masks for streams, snapshots and recordings.
* 💾 Manual recordings with web playback, download and delete.
* ⏰ Scheduled recording by daily time window and day of week.
* ☁️ Optional FTP/FTPS upload of finished recordings.
* 🔋 Eco frame rate reduces load when idle and during continuous recording.
* 📡 Optional RTSP (H.264 + AAC) with a lighter sub stream.
* 🛰️ Optional ONVIF camera mode for UniFi Protect, Home Assistant and other NVRs.
* 🔐 Username and password protection, with automatic or custom TLS certificates for HTTPS and RTSPS.
* 🧩 HTTP control API for automation and integrations.
* ⚙️ Configurable streaming, RTSP and ONVIF ports and listen interface.
* 🖼️ Adjustable quality and frame rate, with automatic pause at a configurable battery temperature.
* 🌙 Night-sight stills streamed as live video.
* 🌗 Automatic night mode by GPS, light, schedule or auto-exposure, with grayscale, night lens and torch options.
* 📝 Optional burned-in text overlay.
* ✂️ Crop controls for live streams and snapshots.
* 📴 Turn the display off while streaming.
* 🥾 Optional start on boot.

## ⚠️ Warning

If you are planning to run this 24/7, please make sure that your phone does not stay at 100% charge. Doing so may damage the battery and cause it to swell up, which could cause it to explode.

Some models include an option to only charge to 80%, make sure this is enabled where possible.

Note: running at a higher image quality may cause some phones to over heat, which can also damage the battery.

Continuous streaming - whether from an always-on camera mode (**Camera always on**, **Record on event** or **Continuous recording**), a browser or an NVR - can cause some devices to over heat and power off. Use **Pause streaming at battery temperature** under **Stream → Device Safety** to protect the device. It is enabled by default at 45 °C and can be adjusted or set to 0 to disable it. The same guard pauses automatic recording and releases the camera; recording resumes after the battery cools by 3 °C. **Eco frame rate** reduces continuous recording to 5 fps while nobody is watching (also on a charger), and is enabled automatically when **Camera always on** or **Scheduled recording** is selected so lower encoder load can prevent overheating.

## 🔋 Background Usage

The app runs as a foreground service with a persistent notification, so it won't be closed while streaming. For reliable 24/7 operation:

* **Unrestricted battery usage:** Open **Settings > Apps > Android IP Camera > Battery** and select **Unrestricted** (or **Don't optimise**) so Android doesn't sleep the app.
* **Don't swipe the app away** from recent apps - force-stopping it terminates the server.
* Don't dismiss the persistent notification or the server may get stopped.
* The display can be safely turned off while streaming.
* **Black screen mode for restrictive phones:** if your phones OEM software still force-stops background apps despite the foreground service and unrestricted battery setting, tap the **Toggle Preview** button on the main screen. The app hides the preview and all controls, fills the display with black, enters fullscreen and keeps the screen awake. Leaving the app in this mode keeps its activity in the foreground, which stops aggressive battery managers on some phones from killing the streaming service. Swipe back to exit black screen mode.
* **Updates attempt to restart the app automatically:** Installing an update still replaces the running process, so any active recordings are interrupted. If the app was running, its HTTP, RTSP and ONVIF servers restart immediately; on Android 14 and newer the camera foreground service can only be restored once the app is visible again, so it posts a high-priority notification that reopens the app. Allow **Full-screen notifications** under **Settings > Startup** so this happens automatically on a locked or screen-off device. The grant survives updates installed through Obtainium's built-in installer, but installing by opening the APK with the system installer (Files) resets it to denied; in that case, tap the notification to resume the camera (the app will offer the full-screen setting again), or allow it again under **Settings > Startup**. Auto-update in Obtainium/F-Droid or another updater can therefore stay enabled; disable automatic updates if recordings cannot be interrupted & update manually.
* Enable **Start on Boot** in the app settings for unattended setups. On Android 14 and newer, Android does not allow the camera/microphone foreground service to start from the background, so the app posts a notification after boot; tap it to open the app and start streaming.
* **Viewers that fail to connect while the phone is idle:** open **Stream > App log** afterwards. A `Process did not run … while the device was awake` line means the system paused the app; check the battery settings above.

## 🎛️ Web control panel

Open `https://[ip_address]:4444` (or `http://` when TLS is disabled) and use the three tabs.

### Camera

Choose the lens and adjust the picture, night mode and framing.

* **Quick controls:** switch between the main and selfie camera, torch, mute audio, push-to-talk, start a recording and take a snapshot.
* **Siren:** trigger a web-controlled two-tone siren, optionally with an auto-stop duration.
* **Torch brightness:** API 33+ multi-level flash brightness, with a binary fallback on older devices.
* **Lens:** zoom, focus, exposure compensation (with the slider bounded to the sensor's own EV range) and contrast.
* **Low light:** a frame rate floor that lets auto-exposure lengthen the exposure in the dark.
* **Night Vision:** night-sight stills, night exposure/ISO and grayscale.
* **Automatic night mode:** switch night-sight, grayscale, the lens and the torch automatically from GPS, ambient light, a schedule or the camera's own exposure.
* **Framing & orientation:** rotation, mirror, output scale and crop.
* **Privacy masks:** blackout or blur up to 8 regions in the stream, snapshots and recordings, next to the crop controls.
* **Snapshot settings:** choose the snapshot resolution and an optional countdown.

### Stream

Tune the live video, audio and device safety.

* **Browser Playback:** choose H.264 or MJPEG for this browser.
* **Main stream:** quality, bandwidth, keyframes and noise reduction.
* **Text overlay:** burn time, date, battery, Wi-Fi, temperature and the camera name into the video.
* **RTSP substream:** a lighter stream for slow links.
* **Device Safety:** pause streaming when the battery gets too hot.
* **Eco frame rate:** drop to 5 fps during continuous recording without viewers (even on a charger) or when unplugged and idle.

### Recordings

Choose when the camera runs and how clips are recorded.

* **On demand**, **Camera always on**, **Record on event**, **Continuous recording** or **Scheduled recording**.
* Motion notifications, sensitivity, zones, schedule, cooldown, stop delay, clip length and automatic cleanup are configured here.
* **Detection notifications:** independent **Notify on motion**, **People**, **Animals** and **Vehicles** switches. Defaults to motion-only alerts; the class switches are opt-in and also publish ONVIF object events.
* **Sound detection:** optional RMS trigger, adaptive noise floor, YAMNet classification and ONVIF sound events.
* **FTP upload:** send each finished clip to an FTP/FTPS server in the background, with automatic retries.

See **Web control panel settings** for defaults and the full technical behaviour, and **Server API Reference** for the remote-control API and every parameter.

<details>
<summary>Web control panel settings reference</summary>

### Camera tab

* **Low-light FPS floor** sits next to the exposure control: in a dark scene auto-exposure may slow the camera down to this rate so it can lengthen the exposure and brighten the picture. It is the floor of the camera's `CONTROL_AE_TARGET_FPS_RANGE`, not an encoder setting; the stream frame rate itself is in the **Stream** tab. The list shows only the ranges the camera actually advertises as max/min pairs (e.g. `30/5` = up to 30 fps, may drop to 5 in the dark; equal numbers keep the rate fixed); a stored floor the camera cannot offer is displayed as the range the server picks for it.
* **Low-light exposure** is for cameras that stay dark even at the FPS floor. When auto-exposure is at its limit and the picture is still dark, live video uses the chosen exposure time (for example 250 ms, about 4 fps) and returns to auto-exposure when there is enough light. It keeps a steady video stream, unlike night-sight stills. While active it sets the sensor frame duration directly, so it overrides the FPS floor. Night-sight mode stops the live camera and uses stills instead; Auto Night-sight can still switch to stills when its trigger says dark, so turn it off to keep the live low-light stream.
* **Night-sight mode** replaces live video with night-sight stills. Expect a much lower frame rate and a pause while each photo is captured.
* Cameras without manual night exposure can produce slow stills without getting brighter; normal video with grayscale may look better.
* If the still pipeline keeps timing out (some legacy HALs hang on `takePicture` while preview runs), Night-sight mode stays selected but the stream automatically falls back to normal live video, keeping grayscale and the automatic night decision active.
* **Night exposure** and **Night ISO** set the still shutter time and sensor sensitivity with auto-exposure off. Night exposure defaults to 50% of the camera's usable range. Higher values brighten a dark room; very long exposures blur movement.
* **Grayscale Night Mode** removes colour noise from live video and night stills on both MJPEG and H.264. It does not change exposure or ISO.
* **Framing & orientation:** rotation, mirror and output scale. **Crop** is available from a desktop browser; drag a rectangle over the preview to set it. **Privacy masks** sit in the same section, immediately below the crop buttons, and apply blackout or blur to up to 8 regions; add a mask or choose **Select area** and drag over the preview to place it.
* **Snapshot settings:** choose stream/full-sensor resolution and an optional countdown before the snapshot (0 = instant).

#### Automatic night mode

Choose `Schedule`, `GPS`, `LUX`, `GPS or LUX` or `Camera AE`.

* GPS follows civil twilight (−6° sun elevation); the offset shifts both transitions later (positive) or earlier (negative). Location access is requested only when a GPS mode is selected, not at first launch.
* LUX switches night on below the threshold and day at or above it.
* Schedule uses the phone's local time and may cross midnight.
* Camera AE uses the camera's ISO/exposure telemetry with a frame-luma fallback. Metering always comes from a day-referenced video/preview/analysis stream; brightened night stills are never used. Lower the threshold to switch earlier (default 90%). **Camera AE day exit luma** (default 60, range 45–200) is the frame brightness needed to leave night mode; lower it for dim indoor rooms whose fully lit frames stay below 60. Entry needs 15 seconds of continuous darkness; exit normally needs 60 seconds of brightness, or 10 seconds for a nearly pure-white frame. On cameras whose night mode only exists as an OEM extension there is no day-referenced stream while night-sight owns the camera, so the decision latches until that night session ends.
* **Auto Night-sight mode** turns the selected trigger into an actual night-sight switch. It is independent of Auto grayscale and the torch: any combination can be selected. The manual Night-sight checkbox stays enabled; toggling it while automation owns the switch creates a temporary override until the next night/day transition.
* **Auto grayscale** follows the trigger's dark/light decision independently of Night-sight mode, so grayscale can turn on while the stream stays live video. The manual Grayscale Night Mode checkbox stays enabled; toggling it while Auto grayscale is active creates a temporary override until the next night/day transition. With no trigger selected, the manual setting applies normally.
* **Night lens** switches to another lens while the trigger says dark and back to the previous lens when it is light, for phones where one lens flares, glows or is too dim at night (for example through a window). The switch happens only on night/day transitions, so a lens picked by hand at night is kept until the next transition. Camera AE meters whichever lens is active, so its thresholds may need tuning after a switch.
* **Torch:** `On motion` lights the torch on motion after dark (needs an always-on mode with motion notifications). `On while dark` keeps the torch lit while the trigger says dark; in On demand it runs only while the camera session is active (viewer, recording, snapshot or preview) and turns off when the camera is released. Camera AE can use it in On demand because the dark decision is latched for that session (LUX is also latched while the torch is on, since its sensor can see the torch); in always-on modes Camera AE cannot be combined with it because the torch would blind the meter. **While any torch is lit, Night-sight and grayscale are paused without clearing their selections or temporary overrides, then restored when the torch turns off.**

### Stream tab

* **Frame Rate (fps):** the output frame rate of the stream (and the ceiling for the AE target range picked when the camera starts). Encoder pacing follows it immediately; the camera session picks the new range up on its next restart.
* **Browser Playback:** H.264 needs HTTPS/TLS and a browser with WebCodecs; MJPEG works everywhere. The choice is per browser. Both players reconnect automatically if the stream ends or stops producing frames, for example after the phone app restarts.
* **Target bitrate:** Auto scales about 0.2 bits per pixel per frame with resolution and frame rate. A manual value stays fixed and is clamped to what the device encoder supports.
* **Bitrate mode:** VBR favours quality; CBR favours steadier bandwidth. CBR falls back to VBR when unsupported. Android 12+ applies a VBR quality floor, so a low target can still produce a higher average bitrate.
* **Keyframe interval:** longer intervals reduce average bandwidth for 24/7 recording; new viewers request a keyframe when they connect.
* **Noise reduction** applies only to the rear camera's GPU H.264 path; the GPU load scales with the level.
* **Microphone:** when more than one input is available (for example a built-in and a USB microphone), select the one used for streaming and recording. The choice is remembered and falls back to the built-in microphone if the selected device is unplugged.
* **Audio gain** applies to the camera microphone output, including RTSP audio.
* **Text overlay (OSD):** burns time, date, battery, Wi-Fi, temperature and camera name into the video. Leave the camera name blank to use the selected lens.
* **RTSP substream:** a smaller stream for slow links. Keep its bitrate around half the viewer's connection speed so dips do not stall it. Changes apply the next time an RTSP viewer connects.
* **Device Safety:** pause streaming and automatic recording at a chosen battery temperature. Defaults to 45 °C when no value has been set; `0` disables the guard. Streaming and recording resume after the battery cools by 3 °C. Continuous streaming from an always-on mode, browser or NVR can overheat some devices.
* **Eco frame rate:** drops the pipeline to 5 fps while continuous or scheduled recording runs with no live viewer (including while charging, to reduce heat) and while idle on battery. Selecting **Camera always on** or **Scheduled recording** enables it by default; a connected viewer restores the full frame rate.
* **App log:** recent server, RTSP, ONVIF and camera messages for the admin login, kept across app restarts (about the last 5,000 lines). The files are stored in the app cache, so clearing the app cache removes them. `Pause` lines show when the phone did not run the app while it was awake, or was in deep sleep. Passwords, tokens and URL credentials are removed before a line is saved. Close the section while waiting for a problem, because reading the log keeps the app active. **Download log** saves it as a text file.

### Recordings tab

* **On demand** starts the camera for a viewer and releases it when the last viewer leaves. The on-phone preview also keeps it running while shown.
* **Scheduled recording** sits beside On demand: it records segmented clips only inside its daily window. Outside the window the camera behaves like On demand, and all detection and notifications, including sound notifications, are paused.
* **Camera always on** keeps the camera ready for fast connections and continuous Camera AE. **Notify on event** adds ONVIF motion and object events and phone notifications.
* **Notify on event** is independent of the camera mode and can be set or cleared while **Scheduled recording** is selected. In Scheduled mode it only delivers inside the configured window.
* **No automatic recording**, **Record on event** and **Continuous recording** choose whether clips are written. Record on event shows Video/Audio sources with Any motion/sound, Person, Vehicle and Animal types; at least one source and one type stay selected. Selecting **Camera always on** or **Scheduled recording** turns on the eco frame rate by default (change it under Stream → Device Safety), and any recording failure reported by `status.record.lastError` is shown above the recordings list.
* Motion sensitivity, stop delay, continuous clip length and storage cleanup are configured here. Motion zones are drawn on the live preview, like crop and privacy-mask regions. **Record video with audio** (on by default) includes microphone audio in local recordings; uncheck it to save video without sound. Event delivery, clip timing defaults and storage paths are described in **Server API Reference**.

</details>

<details>
<summary>🌙 Camera exposure and night mode guide</summary>

> **Most Android phones are not infrared night-vision cameras.** Unlike real CCTV cameras, most Android devices do not include an infrared (IR) night camera and IR illuminator. A phone's normal camera cannot see in complete darkness, so a pitch-black room will usually produce a black image no matter which exposure or night setting is used. These settings make the most of whatever visible light is available; for usable night footage, add a lamp, use window or ambient light, or enable the phone's torch. Some phones have better low-light sensors or an OEM night mode, but they still need at least some light.

The **Camera** tab has several exposure and night controls that solve different problems. Some keep the live video stream running, while **Night-sight** replaces video with individual still photos. Start with **Low-light FPS floor** for normal dim rooms, then try **Low-light exposure** if the live video stays dark, and use **Night-sight** for the darkest stationary scenes when a slow slideshow of bright stills is acceptable.

| Setting | What it does | How it helps and when to use it |
|---|---|---|
| **Exposure compensation** (`exposure`) | Shifts the camera's auto-exposure brighter or darker in EV steps within the range the sensor reports (usually about ±4 EV), while leaving auto-exposure on. | Use for mildly dark or over-bright scenes, backlit windows, or to fine-tune brightness. It cannot create light in a very dark room because auto-exposure still has its normal limits. |
| **Low-light FPS floor** (`fps_min`) | Sets the lowest frame rate auto-exposure may drop to in the dark, such as `30/5` (up to 30 fps, may fall to 5 in dim light). This asks the camera driver to lengthen its exposure time automatically. | First choice for dim rooms when you want live video. Lower the floor or pick a lower advertised ratio to brighten the picture; setting it equal to the stream FPS keeps a fixed frame rate. Some drivers ignore the lower range, in which case the image stays dark. Changing it restarts the camera. |
| **Low-light exposure** (`low_light_exposure`) | A CameraX-only live-video fallback for cameras that ignore the FPS floor. After auto-exposure has been at its limit and the scene stays dark for 3 seconds, it turns auto-exposure off and uses the chosen exposure time (for example 250 ms = about 4 fps), trimming ISO and post-raw boost to keep brightness usable. It returns to auto-exposure when the scene brightens or the torch is lit. | Use when the FPS floor does not brighten live video but the camera supports manual sensor control. Start with **250 ms** (~4 fps); use **125–166 ms** for more motion detail or **333–500 ms** (~2–3 fps) for a darker stationary scene. Moving subjects blur more. It overrides the FPS floor while active and pauses while the torch is on. It does not replace Night-sight: Night-sight stops the live camera, and Auto Night-sight (Camera AE) can still switch to stills after its trigger dwell unless Auto Night-sight is off. Hidden on Camera1 and cameras without manual sensor control. |
| **Night-sight mode** (`night_mode`) | Replaces live video with a loop of night-sight still photos. It uses manual Camera2 long exposure when available, otherwise an OEM camera extension, night scene mode, or low-light boost. Each still pauses while the photo is captured, so the stream becomes a slow slideshow. | Use for the darkest scenes when maximum brightness matters more than smooth motion, especially for stationary subjects. Not suitable for fast movement. If the still pipeline times out on a legacy camera, the stream automatically falls back to live video while keeping the night profile active. |
| **Night exposure** (`night_exposure`) | Manual shutter time in milliseconds for Night-sight stills, with auto-exposure off. The default is 50% of the camera's usable range; longer exposures let in more light. | Only shown when the camera supports manual night exposure. Increase gradually for a dark room; very long exposures blur moving subjects and may need a steady mount. Lower it if highlights wash out or motion blur is too strong. |
| **Night ISO** (`night_iso`) | Manual sensor sensitivity for Night-sight stills, with auto-exposure off. Higher ISO brightens the photo but adds noise. | Use with Night exposure to reach a usable brightness. Raise ISO when the still is still dark after lengthening exposure; lower it when there is enough light to reduce noise. |
| **Grayscale Night Mode** (`night_grayscale`) | Removes colour from live video and Night-sight stills, keeping luminance (brightness) and detail. It does not change exposure or ISO. | Use when low light produces distracting coloured noise. It works on both MJPEG and H.264 without restarting the stream and is often a good match for dim live video or long-exposure stills. |
| **Automatic night mode** (`auto_night_mode`) | Chooses a day/night trigger: `GPS` follows civil twilight, `LUX` uses the ambient light sensor, `GPS or LUX` uses either, `Schedule` uses fixed local times, and `Camera AE` uses camera ISO/exposure telemetry with frame brightness as fallback. The trigger drives Auto grayscale, Night lens and the Night torch profile; it only switches Night-sight itself when **Auto Night-sight mode** is also on. | Enable it when you want the night profile to turn on and off automatically. Use GPS or LUX for predictable outdoor/indoor schedules, Schedule for fixed hours, or Camera AE when location and a light sensor are unavailable. GPS asks for location permission only when selected. |
| **Camera AE tuning** (`auto_night_camera_ae_threshold`, `auto_night_camera_ae_exit_luma`) | For the Camera AE trigger, sets the ISO/exposure threshold used to enter night mode (default 90%) and the frame brightness needed to leave it (default 60, range 45–200). Entry needs 15 seconds of continuous darkness; exit normally needs 60 seconds of brightness, or 10 seconds for a nearly pure-white frame. | Lower the entry threshold to switch later or raise it to switch earlier. Lower the exit luma for dim indoor rooms whose fully lit frames stay below 60 so the camera can return to day mode. |
| **Auto Night-sight mode** (`auto_night_switching`) | When enabled, the selected automatic trigger is allowed to switch Night-sight stills on and off. It is independent of Auto grayscale and the torch profile and is off by default. | Enable it only if you want the camera to switch to still-photo Night-sight automatically. Leave it off when you want live video with auto grayscale, Night lens, or torch instead. While manual **Low-light exposure** is active, Camera AE still treats the scene as dark, so Auto Night-sight can switch to stills after its dwell; turn Auto Night-sight off to keep the live low-light stream. |
| **Auto grayscale** (`night_grayscale_follow`) | Makes Grayscale Night Mode follow the automatic trigger's dark/light decision, independently of whether Night-sight is enabled. | Use with live video to strip colour noise at night without switching to stills. The manual Grayscale checkbox remains available and can create a temporary override until the next day/night transition. |
| **Night lens** (`night_lens`) | Switches to a chosen camera lens while the automatic trigger says dark, and back to the previous lens when it says light. | Use on phones with a second lens that handles night better, or where the main lens flares or is too dim through a window. The switch only happens on day/night transitions, so a lens picked by hand at night is kept until the next transition. |
| **Night torch** (`night_torch_mode`) | Controls the LED while the automatic trigger says dark: `Off`, `On motion`, or `On while dark`. `On motion` requires an always-on mode with motion notifications; `On while dark` keeps the torch lit during the dark period. | Use the torch when there is no IR illuminator and you can add visible light, but expect battery drain, heat, glare and reflections. While any torch is lit, Night-sight, grayscale and Low-light exposure pause without clearing the selections. In always-on modes Camera AE cannot be combined with `On while dark` because the torch would blind the light meter. |
| **Torch brightness** (`torch_strength`) and **Torch** quick control | Manually turns the LED on/off; on Android 13+ (`torch_strength`, 0–8) it can also set the flash brightness level. | Use as a temporary visible-light source when framing a dark scene, or leave a low level on when using the camera as a night light. High brightness causes heat and battery drain and can wash out nearby subjects. |

</details>

## 🌐 Remote access with OpenTunnel

The app can publish its local web server through [OpenTunnel](https://github.com/anomalyco/opentunnel) as a public HTTPS URL, without opening a port on your router. OpenTunnel is a blind TLS tunnel: the certificate's private key stays on the phone.

1. Set a **Username** and **Password** in the app settings and keep **Enable Authentication** on. The tunnel refuses to start without both, because its URL is public.
2. In **Settings > Remote Access (OpenTunnel)**, leave the server at `https://opentunnel.xyz` or enter a [self-hosted OpenTunnel server](https://github.com/DigitallyRefined/android-ip-camera/tree/main/opentunnel-server).
3. Optionally change **Tunnel Name**. This is the OpenTunnel route name: a subdomain label placed in front of the tunnel's assigned hostname. Set it to `@` to serve the camera on the root hostname, `https://<tunnel-id>.<server>`, or use a custom name such as `cam-7f3a9c` for `https://cam-7f3a9c.<tunnel-id>.<server>`. Use `@`, or lowercase letters, numbers and hyphens (up to 63 characters, not starting or ending with a hyphen); leaving the field empty resets it to `@`.
4. Tap **Register**. The first run creates the tunnel identity and waits for a certificate; this can take a minute or two. The main screen shows one line of progress while it happens.
5. Once connected, the main screen shows the public `https://…` URL. Tap it to open the camera in a browser.

The tunnel name is a useful extra layer of security. Every tunnel certificate is published in public Certificate Transparency logs, and bots continuously scrape those logs for new tunnel hostnames and probe the root hostname and common readable labels. Because `@` and readable names are easy to guess, choose a custom, hard-to-guess name so the camera is reachable only at a hostname label the scanners do not know. This is not a replacement for the username and password (OpenTunnel will not start without them), but it keeps automated certificate-scraping bots and opportunistic scanners away from the login page.

**Disconnect & disassociate** removes the tunnel from the server and deletes the saved identity, certificates and route config; the URL cannot be recovered afterwards. A registered tunnel reconnects automatically while the app is running. The OpenTunnel client is built into the APK for **arm64-v8a** and **armeabi-v7a**.

<details>
<summary>🎥 Frigate config</summary>

### Using the HTTPS streams

Use the example config below to add your phone's camera to [Frigate](https://github.com/blakeblackshear/frigate) & update the URLs. The `android-cam` composite stream additionally wires up **two-way talk / push-to-talk** from the Frigate live view (it needs a `GO2RTC_ALLOW_ARBITRARY_EXEC=true` environment variable set).

### Settings > Configuration Editor

```yaml
go2rtc:
  streams:
    android-cam-video:
      # For example: https://test:Testing123@192.168.0.5:4444/video/h264
      # Or use to use a .env file:
      # https://{ANDROID_CAM_USER}:{ANDROID_CAM_PASSWORD}@[ip_address]:4444/video/h264
      - "https://[username]:[password]@[ip_address]:4444/video/h264"
    android-cam-audio:
      - "https://[username]:[password]@[ip_address]:4444/audio"
    android-cam:
      # Video
      - ffmpeg:android-cam-video#video=copy
      # Phone audio
      - ffmpeg:android-cam-audio#audio=copy
      # Push-to-talk (from Frigate, requires GO2RTC_ALLOW_ARBITRARY_EXEC=true)
      - "exec:/usr/lib/ffmpeg/8.0/bin/ffmpeg -hide_banner -v error -f alaw -ar 8000 -ac 1 -i - -ar 44100 -ac 1 -c:a pcm_s16le -f s16le -method POST -tls_verify 0 https://[username]:[password]@[ip_address]:4444/audio/upload#backchannel=1#audio=alaw/8000"

cameras:
  android-cam:
    enabled: true
    ffmpeg:
      inputs:
        - path: rtsp://127.0.0.1:8554/android-cam # "android-cam-video" can be used if just the video is required
          input_args: preset-rtsp-restream
          roles:
            - detect
            - record
            - audio

  webrtc:
    candidates:
      - 127.0.0.1:8555
```

**Note:** if your username or password contains special characters, you'll need to URL encode them via:  
`python3 -c 'import urllib.parse; print(urllib.parse.quote(input(), safe=""))'`

### Using the RTSP stream

With the RTSP server enabled in the app settings, use the following config in Frigate:

```yaml
go2rtc:
  streams:
    android-cam:
      - "rtsps://[username]:[password]@[ip_address]:8554/live"
    android-cam-sub:
      - "rtsps://[username]:[password]@[ip_address]:8554/live/sub"

cameras:
  android-cam:
    enabled: true
    ffmpeg:
      inputs:
        - path: rtsp://127.0.0.1:8554/android-cam
          input_args: preset-rtsp-restream
          roles:
            - record
            - audio
        # Detect on the lighter sub stream (or drop this input and add `detect` above)
        - path: rtsp://127.0.0.1:8554/android-cam-sub
          input_args: preset-rtsp-restream
          roles:
            - detect
```

</details>

## 📡 RTSP stream

<details>
<summary>RTSP endpoints, streams and playback</summary>

The app can serve the camera over RTSP, the protocol most NVRs, home automation systems and video players expect from an IP camera. It is off by default: enable it in **Settings > RTSP / ONVIF > Enable RTSP**. The address is then shown on the main screen:

```
rtsps://[username]:[password]@[ip_address]:8554/live
```

> **Note:** VLC does not reliably handle self-signed TLS certificates for RTSPS streams. Use **mpv** or **ffplay** to play, or use a trusted certificate. Disabling TLS may work with VLC, at the risk of sending your username/password in plaintext.

* **Endpoints:** `/live` is the main H.264 stream and `/live/sub` is the optional smaller stream (use `rtsp://` when TLS is disabled).
* **Video:** the same hardware H.264 stream as `/video/h264` (resolution, frame rate, target bitrate, bitrate mode, keyframe interval, rotation, mirror and noise reduction follow the web controls; noise reduction only affects the GPU H.264 path). Each client starts at a keyframe.
* **Sub stream:** a smaller version of the same picture for slow links such as 4G, watchable alongside the main stream. Choose its size (240p to 720p), frame rate and bitrate (300 to 2000 kbps, 500 by default), and whether to include audio, under **Substream** on the web interface's **Settings** tab (shown when RTSP is enabled). Changes apply the next time a viewer connects. The phone encodes it only while someone watches it; where the picture does not go through the GPU path, the sub stream carries the main stream instead.
* **Audio:** the microphone as AAC-LC (44.1 kHz mono), honouring the `audio_gain` control. It can be turned off with **Include Audio** and is left out when microphone permission is not granted.
* **Transport:** RTP over UDP or interleaved in the RTSP TCP connection (`-rtsp_transport tcp`), whichever the client asks for. Audio and video carry RTCP sender reports so players keep them in sync.
* **Authentication:** the same username and password as the web server, using RTSP Digest authentication (Basic is accepted when a client sends it up front).
* **Port:** `8554` by default, configurable with **RTSP Port** (it must differ from the streaming and ONVIF ports).
* **Lifecycle:** the camera starts when a client connects and is released when the last one leaves, as with the web streams. `/control/stop` also disconnects RTSP clients and refuses new ones until `/control/start`.
* **TLS:** when enabled, RTSP is served over TLS (`rtsps://`) using the same certificate as the web server and ONVIF, so the control connection and credentials are encrypted. With TLS disabled it is plain `rtsp://`, so only use it on a trusted network (or through a VPN) in that case.

Examples:

* **mpv:** `mpv "rtsps://[username]:[password]@[ip_address]:8554/live"`
* **ffplay:** `ffplay -rtsp_transport tcp "rtsps://[username]:[password]@[ip_address]:8554/live"`

</details>

<details>
<summary>🛰️ ONVIF camera</summary>

ONVIF lets NVRs and home automation systems discover and control the camera as a standard IP camera. It is off by default; enable **Settings > RTSP / ONVIF > Enable ONVIF** (it also needs RTSP, Scheduled recording or an always-on camera mode), or simply enable **RTSP** or **Notify on event**, which turn it on automatically.

* **ONVIF:** `https://[ip_address]:8000/onvif/device_service` (Profile S device, media and media2 services, WS-Discovery), or `http://` on the same port when TLS is disabled. The port is `8000` by default and configurable with **ONVIF Port**.
* **Snapshot:** `https://[ip_address]:8000/onvif/snapshot.jpg` (or `http://` without TLS)
* **RTSP:** `rtsps://[username]:[password]@[ip_address]:8554/live`, or `rtsps://` on the same port when TLS is enabled
* **Motion events:** **Notify on event** publishes ONVIF motion events through both PullPoint and WS-BaseNotification, so polling clients and hardware NVRs both see motion. It is independently selectable in every always-on mode and in **Scheduled recording**, where events are only published inside the scheduled window. When it is off, the detector still runs for **Record on event** but no motion events are published. **Camera always on** without notifications keeps the stream ready for NVRs without motion detection. Recording modes, event delivery and notification details are in **Server URL Paths & Remote Control API** below.
* **Object and sound events:** when class notifications or object-detecting recording events are enabled, the same ONVIF event service publishes `tns1:RuleEngine/ObjectDetector/ObjectDetected` (`ObjectType`, `Confidence`, `IsMotion`) and `tns1:RuleEngine/SoundDetector/SoundDetected` (`SoundType`, `Confidence`, `IsSound`, `Level`). It also publishes the Home Assistant-compatible `tns1:RuleEngine/MyRuleDetector/PeopleDetect`, `DogCatDetect` and `VehicleDetect` topics, plus `tns1:AudioAnalytics/Audio/DetectedSound`. Object class topics stay active while the class remains visible and clear after a short grace period; sound events are momentary. In **Scheduled recording**, object and sound events are only published inside the window. Standard motion topics remain `tns1:RuleEngine/CellMotionDetector/Motion` and `tns1:VideoSource/MotionAlarm`. Enabling **Notify on event** turns ONVIF on automatically; otherwise enable the ONVIF switch manually. RTSP is optional for event-only use. See **🎯 Detection events in Home Assistant &amp; Frigate** below for entity and automation examples.

#### UniFi Protect

1. If the phone is on the same network as the console, it shows up under third-party cameras. Otherwise, use **UniFi Devices > ? > Try advanced adoption** and enter `[ip_address]:8000` with the app's username and password.
2. In the camera's Protect settings, turn **off audio recording** if audio is disabled in the app.
3. Protect needs a motion zone for third-party cameras before it creates motion events. If none exists, add a full-frame one through the Protect API (the settings UI doesn't offer zones for third-party cameras).

#### Home Assistant

Add the phone with the **ONVIF** integration (host `https://[phone-ip]`, port `8000`), or adopt it in UniFi Protect and use the Protect integration. Both expose the camera and a motion binary sensor.

</details>

<details>
<summary>🎯 Detection events in Home Assistant &amp; Frigate</summary>

The app publishes detections as ONVIF events. Home Assistant's stock **ONVIF** integration consumes the relevant topics directly; no extra broker or integration is required. Events contain metadata only (no video or audio clip); use `/video/snapshot` when an automation needs a still image.

| Detection | ONVIF topic | Home Assistant entity | Event data |
|---|---|---|---|
| Motion alarm | `tns1:VideoSource/MotionAlarm` | Motion Alarm (`binary_sensor`, motion) | `State` |
| Cell motion | `tns1:RuleEngine/CellMotionDetector/Motion` | Cell Motion Detection (`binary_sensor`, motion) | `IsMotion` |
| Person | `tns1:RuleEngine/MyRuleDetector/PeopleDetect` | Person Detection (`binary_sensor`, motion) | `IsMotion`, `ObjectType`, `Confidence` |
| Pet | `tns1:RuleEngine/MyRuleDetector/DogCatDetect` | Pet Detection (`binary_sensor`, motion) | `IsMotion`, `ObjectType`, `Confidence` |
| Vehicle | `tns1:RuleEngine/MyRuleDetector/VehicleDetect` | Vehicle Detection (`binary_sensor`, motion) | `IsMotion`, `ObjectType`, `Confidence` |
| Sound | `tns1:AudioAnalytics/Audio/DetectedSound` | Detected Sound (`binary_sensor`, sound) | `IsSound`, `SoundType`, `Confidence`, `Level` |

The app also publishes the generic `tns1:RuleEngine/ObjectDetector/ObjectDetected` and `tns1:RuleEngine/SoundDetector/SoundDetected` topics for other ONVIF clients. Home Assistant uses the class-specific topics above.

> **Why `MyRuleDetector`?** It is the ONVIF event family that Home Assistant's stock ONVIF integration recognises for people, pets and vehicles. The name is a wire-level compatibility requirement, not the app's internal detection name. The app's internal constants are named by meaning (`TOPIC_PERSON`, `TOPIC_PET`, `TOPIC_VEHICLE`), and the generic `ObjectDetector/ObjectDetected` topic remains available for ONVIF clients that prefer a real-time object-detection topic.

Object labels are the COCO names produced by the on-device model:

* **People:** `person` → **Person Detection**
* **Animals:** `cat`, `dog`, `bird`, `horse`, `sheep`, `cow` → **Pet Detection**
* **Vehicles:** `bicycle`, `car`, `motorcycle`, `bus`, `truck` → **Vehicle Detection**

`Confidence` is 0–100. Sound `SoundType` is a YAMNet label (for example `Dog`, `Bark`, `Glass`, `Shatter`, `Smoke detector, smoke alarm`, `Siren`, `Gunshot, gunfire`) when **Classify sounds** is enabled; otherwise it is `Sound`. Home Assistant's stock Detected Sound sensor is a single on/off sensor; the exact `SoundType` is in the ONVIF payload for clients that consume it.

### Enable the events

1. Set **Recordings → Camera mode** to **Camera always on**, **Record on event**, **Continuous recording** or **Scheduled recording**. On-demand mode releases the camera when nobody is watching, so detection cannot run. Scheduled recording behaves like On demand outside its window and pauses all notifications, including sound.
2. Enable **Notify on event**.
3. Under **Detection notifications**, enable any of **Notify on motion**, **People**, **Animals** or **Vehicles**. Each switch is independent: **Notify on motion** alerts for any motion without waiting for the model, while the class switches alert only when that class is detected and publish the matching ONVIF object event. Switches only deliver while **Notify on event** is on. The model downloads automatically when a class switch is enabled. Person/Vehicle/Animal video event recording uses the same detector.
4. Optionally enable **Sound detection** and **Classify sounds**. Audio Person/Vehicle/Animal event recording needs classification; Any sound works from the RMS trigger alone.
5. Enabling **Notify on event** turns ONVIF on automatically; otherwise enable the ONVIF switch manually. Keep the ONVIF port (default `8000`) reachable from Home Assistant. RTSP is optional for event-only use.

Motion stays active while the detector keeps seeing movement and clears about five seconds after the last motion frame, on the same hold used by object classes; the **Event cooldown** only groups notifications and recording sessions. Object class events stay active while the model keeps detecting the class and clear about five seconds after the last detection. Sound events remain momentary: the app sends the `true` edge and a paired `false` edge about two seconds later.

### Home Assistant

Add the camera with the **ONVIF** integration (host `https://[phone-ip]`, port `8000`; use `http://` when TLS is disabled). Home Assistant discovers the supported entities automatically from the ONVIF event service. The exact entity IDs depend on the device name you chose; check **Settings → Devices &amp; services → ONVIF → Entities** and adjust the examples below.

```yaml
automation:
  - alias: Person at the Android camera
    trigger:
      - platform: state
        entity_id: binary_sensor.android_camera_person_detection
        to: "on"
    action:
      - service: notify.mobile_app_phone
        data:
          title: Person detected
          message: The Android camera detected a person

  - alias: Pet at the Android camera
    trigger:
      - platform: state
        entity_id: binary_sensor.android_camera_pet_detection
        to: "on"
    action:
      - service: light.turn_on
        target:
          entity_id: light.yard

  - alias: Vehicle at the Android camera
    trigger:
      - platform: state
        entity_id: binary_sensor.android_camera_vehicle_detection
        to: "on"
    action:
      - service: notify.mobile_app_phone
        data:
          message: A vehicle arrived

  - alias: Sound at the Android camera
    trigger:
      - platform: state
        entity_id: binary_sensor.android_camera_detected_sound
        to: "on"
    action:
      - service: notify.mobile_app_phone
        data:
          message: The Android camera detected a sound

  - alias: Android camera motion
    trigger:
      - platform: state
        entity_id: binary_sensor.android_camera_motion_alarm
        to: "on"
    action:
      - service: light.turn_on
        target:
          entity_id: light.porch
```

The class-specific sensors make it possible to run different automations for people, pets and vehicles without any extra broker. The Pet Detection sensor covers every animal class; if you need cat-versus-dog branching, the exact `ObjectType` is present in the raw ONVIF event payload.

### Frigate

Frigate does **not** subscribe to the phone's ONVIF analytics events; it watches the RTSP stream and runs its own object and audio detection. Point Frigate at the RTSP endpoints and enable only the Frigate detector/recorder features you need:

```yaml
go2rtc:
  streams:
    android-cam:
      - "rtsps://[username]:[password]@[ip_address]:8554/live"
    android-cam-sub:
      - "rtsps://[username]:[password]@[ip_address]:8554/live/sub"

cameras:
  android_cam:
    ffmpeg:
      inputs:
        - path: rtsp://127.0.0.1:8554/android-cam
          input_args: preset-rtsp-restream
          roles:
            - record
            - audio
        - path: rtsp://127.0.0.1:8554/android-cam-sub
          input_args: preset-rtsp-restream
          roles:
            - detect
    detect:
      enabled: true
    objects:
      track:
        - person
        - cat
        - dog
        - bird
        - car
        - truck
        - bus
        - motorcycle
        - bicycle
    record:
      enabled: true
    audio:
      enabled: true
      listen:
        - audio
```

That gives Frigate its own person/animal/vehicle recording and events. The phone's ONVIF person/pet/vehicle/sound events remain available to Home Assistant and other ONVIF clients in parallel. If you want the phone to be the only detector, disable Frigate's `detect` role and use continuous recording; Frigate will not produce its own object events in that setup.

### Notes

* ONVIF events contain metadata only; a notification consumer never receives the video or audio itself.
* Object notifications only run when a motion session opens and **Notify on event** is on. If the model is missing, still downloading, or fails, class alerts cannot fire; enable **Notify on motion** if you also want an unconditional motion alert.
* The app clears motion and object events about five seconds after the last detection; its motion-session cooldown only groups notifications and recordings. Frigate has its own cooldown and event lifecycle.
* Home Assistant's stock ONVIF integration exposes one Pet Detection sensor and one Detected Sound sensor. Use the raw ONVIF event data if you need to branch on the exact animal or sound class.

</details>

## 🔐 HTTPS/TLS certificates

To protect the stream and the password from being sent in plain-text, a certificate can be used to start the web stream over HTTPS.

When TLS is enabled, the **same certificate** is also used by the RTSP (`rtsps://`) and ONVIF (`https://`) endpoints. If the certificate cannot be loaded, those servers refuse to start rather than falling back to plaintext.

The app will automatically generate a self-signed certificate on first launch, but if you have your own domain you can use [Let's Encrypt](https://letsencrypt.org) to generate a trusted certificate and skip the self-signed security warning message, by changing the TLS certificate in the settings.

To generate a new self-signed certificate, clear the app settings and restart or clone this repo and run `./scripts/generate-certificate.sh` then use the certificate `personal_certificate.p12` file it generates.

## 🔓 Why open source

Other similar IP camera apps exist, but most are closed source. You cannot verify that they keep video on the device, that they never send recordings to someone else, or that security issues get fixed. With this app you can.

This app is open source so you do not have to take its privacy claims on trust. The code that controls the camera, encodes video and handles logins is in this repository. You can read it, build it and compare it with the APK you install.

The F-Droid release is built from this same source, and the [reproducible build workflow](https://github.com/DigitallyRefined/android-ip-camera/actions/workflows/reproducible-build.yml) checks a clean rebuild against it.

### Privacy

Privacy is not a setting in this app; it is the default behaviour.

* **Local by default.** By default, video stays on your local network. The phone serves the stream and the recordings directly to the clients you point at it, and recordings are written to the phone, not uploaded anywhere.
* **Optional remote access.** Nothing leaves your network unless you enable the optional [OpenTunnel](https://opentunnel.xyz#privacy) service for remote access. It is a blind TLS tunnel, so the relay only forwards the encrypted stream and never sees your video.
* **No tracking.** The app contains no analytics, telemetry, crash reporting, advertising or account system.
* **Local diagnostic log.** The app keeps a short diagnostic log on the phone (at most 1 MiB, stored in the app cache and excluded from backups, so clearing the app cache removes it). It is never uploaded, and with **Enable Authentication** on (the default) only the admin login can read it; passwords and tokens are removed before a line is saved.
* **Optional models.** Object detection and sound classification download EfficientDet-Lite0 and YAMNet from Google's TensorFlow model storage only when you ask, verify them with a pinned SHA-256 digest, and never upload video or audio. Detection runs entirely on the phone.
* **Authenticated and encrypted.** Logins and streams are protected by username and password authentication across the web, RTSP and ONVIF endpoints. When TLS is enabled, the same certificate encrypts all three.
* **Verifiable, not just claimed.** You can check how credentials, certificates and network access are handled in the source instead of trusting a privacy policy.

### Why is this app not in the Play Store?

This app is not published on the Google Play Store for a few reasons:

* **Address display requirements.** Most major app stores now require government-issued identification, and [newer rules](https://www.androidheadlines.com/2026/11/google-play-force-developers-publish-home-addresses.html) mean solo developers' full addresses are displayed next to their apps on the public store page. Publishing a free camera app should not require you to hand over government-issued identification to a private company and trust that it will not be leaked or stolen, or to put your home address on the internet.
* **Upfront publishing costs.** Most app stores also charge a registration or publishing fee, and often a yearly renewal, just to list an app. This project is free and open source, with no advertising, no in-app purchases, no subscriptions and no paid features, so it is not planned to make any money. Asking a volunteer developer to pay store fees out of pocket so a free app can be listed does not fit that model.
* **No commercial incentives.** There are no ads or paid tiers to recover fees from, and no business selling user data behind the app. Keeping distribution free avoids tying the project to a paid store account or a monetisation plan it does not need.

Instead, the app is distributed directly from [GitHub](https://github.com/DigitallyRefined/android-ip-camera/releases/latest) and [F-Droid](https://f-droid.org/en/packages/com.github.digitallyrefined.androidipcamera/), so you can install it without a store account and verify that the build matches the open source code. The F-Droid listing is built from this same source and covered by the reproducible build workflow above.

## 🤖 AI generated code disclaimer

Some of the code in this repository may be generated with the assistance of AI tools. All changes are reviewed and tested on a real device with a human in the loop before being released.

<details>
<summary>Server URL Paths & Remote Control API</summary>

When the streaming server is running (default port `4444`, via `https://` or `http://` depending on TLS configuration), you can access the following endpoints. The streaming port can be changed under **Settings > Startup > Streaming Port**, and the interface all servers bind to under **Listen Interface**.

### 📺 Streams and Interfaces

* **Web Control Panel (`/`, GET)**
  * **Usage:** Open `https://[ip_address]:[port]/` (or `http://...`) in any web browser.
  * **Description:** Serves the built-in control panel, which plays the rear or front camera video stream and allows muting/unmuting audio. Remote controls include: camera selection, image rotation, manual video recording, audio/video sync, flashlight toggle, resolution, frame rate and low-light frame-rate floor, zoom, exposure compensation, contrast and optional GPU noise reduction.
* **Motion JPEG Video Stream (`/video/mjpeg`, GET)**
  * **Usage:** Open directly in a web browser or configure in external home automation tools (e.g. Home Assistant MJPEG IP Camera).
  * **Format:** `multipart/x-mixed-replace; boundary=frame`
* **Raw H.264 Video Stream (`/video/h264`, GET)**
  * **Usage:** Play in media players that support raw Annex-B H.264 stream demuxing.
    * **mpv:** Run `mpv "https://[ip_address]:[port]/video/h264"`
* **RTSP stream**
  * **Usage:** The RTSP endpoints, sub stream, audio, transport, authentication, lifecycle and TLS are documented in **📡 RTSP stream** above.
* **Live Audio Stream (`/audio`, GET)**
  * **Usage:** Listen to the live microphone audio.
  * **Format:** `audio/wav` chunked transfer-encoding (WAV container, 16-bit PCM mono, 44.1kHz).
    * **mpv:** Run `mpv "https://[ip_address]:[port]/audio"`
* **Raw Audio Stream (`/audio/raw`, GET)**
  * **Usage:** Listen to the raw (unprocessed) microphone source, bypassing any system audio processing (e.g. noise suppression, echo cancellation, AGC). On Android 7.0+ (API 24+) this uses the `UNPROCESSED` audio source; on older devices it falls back to the standard microphone.
  * **Format:** `audio/wav` chunked transfer-encoding (WAV container, 16-bit PCM mono, 44.1kHz).
    * **mpv:** Run `mpv "https://[ip_address]:[port]/audio/raw"`
* **Two-Way Audio Upload (`/audio/upload`, POST)**
  * **Usage:** Send raw audio to the phone, whose speaker plays it live. Used by the built-in web control panel's push-to-talk button and by go2rtc/Frigate two-way talk (see the Frigate config above).
  * **Body:** Raw 16-bit PCM mono 44.1kHz. Accepts `Content-Length`, `chunked` transfer-encoding and `Expect: 100-continue`.
  * **Responses:** `200 OK` per complete body; `503 Service Unavailable` if streaming is disabled.
* **Still Snapshot (`/video/snapshot`, GET)**
  * **Usage:** Fetch a single high-resolution image.
  * **Format:** `image/jpeg`
  * **Query Parameter:** `?camera=<id|front|back|toggle>` to query a specific camera sensor.
    * *Example:* `https://[ip_address]:[port]/video/snapshot?camera=back`
* **Device Info and Capabilities JSON (`/info.json`, GET)**
  * **Usage:** Query available camera sensors, their supported resolutions (for the output path that lens actually uses), the live `status` object (recording state and device battery percentage, whether it is charging (`charging`), battery temperature in degrees Celsius (`temperatureC`), Wi-Fi signal strength, and whether Android battery optimization is enabled for the app (`isBatteryOptimizationEnabled`)), individual camera lens settings, the burned-in overlay settings (`osd`) and the overheat-pause threshold (`overheatPauseC`), plus the current main-stream encoder settings, including the negotiated `effectiveResolution` and `streamDenoise`.
  * **Format:** `application/json` - `status.record` is the same object returned by `/record/status`; the other `status` fields are `batteryPercent`, `charging`, `wifiStrength`, `temperatureC` (null when unavailable) and `isBatteryOptimizationEnabled` (true while the app is being battery optimized). `microphones` lists available inputs (`id`, `label`, `type`, `builtIn`) alongside `cameras` when microphone permission is granted (otherwise it is empty), and `settings.microphoneId` is the selected input.
* **Start Recording (`/record/start`, POST)**
  * **Usage:** Start recording the live camera feed to a local MP4 file. The camera and H.264 encoder are started on demand if not already running. Manual recordings are saved under `YYYY/MM/DD/YYYY-MM-DD-HHMMSS-manual.mp4` inside the recordings folder. Recordings started by **Record on event** use the same folder layout with a `-motion.mp4` suffix; detected event types are inserted before `.mp4` (for example `-motion-video-person.mp4`, `-motion-video-vehicle-audio-person.mp4` or `-motion-audio-sound.mp4`). **Continuous recording** segments use `-continuous.mp4`.
  * **Responses:**
    * `201 Created`: Recording started; returns the recording status JSON.
    * `409 Conflict`: `{"error":"already_recording", ...}` - a recording is already in progress.
    * `503 Service Unavailable`: `{"error":"no_encoder", ...}` - failed to initialize the H.264 encoder.
    * `500 Internal Server Error`: `{"error":"start_failed", ...}` - recording failed to start.
* **Stop Recording (`/record/stop`, POST)**
  * **Usage:** Stop the in-progress local MP4 recording and finalize the file.
  * **Responses:**
    * `200 OK`: Recording stopped; returns the final recording status JSON.
    * `409 Conflict`: `{"error":"not_recording", ...}` - no recording is in progress.
    * `500 Internal Server Error`: `{"error":"stop_failed", ...}` - failed to finalize the recording.
* **Recording Status (`/record/status`, GET)**
  * **Usage:** Query whether a local MP4 recording is currently active. The same object is embedded as `status.record` in `/info.json`, so the web UI only needs to poll `/info.json`.
  * **Format:** `application/json` - `{"recording":<bool>, "uri":<string>, "durationMs":<long>, "width":<int>, "height":<int>, "mode":<string>, "notifyOnMotion":<bool>, "recordingScheduleActive":<bool>, "lastError":<string|null>}` (or `{"recording":false, "mode":<string>, "lastError":<string|null>}` when idle). `mode` is `off`, `notify`, `motion` or `continuous`. `lastError` explains the latest continuous-recording failure (full storage, missing encoder, camera restart loop) until a clip starts again.
* **Recordings Index (`/files`, GET)**
  * **Usage:** Open `https://[ip_address]:[port]/files` in a web browser for a folder browser of the recordings stored on the device (`Movies/AndroidIPCamera`). Folders can be opened from the list or via the breadcrumb.
  * **Format:** `text/html` - static page shell that loads the current folder listing from `/files.json?dir=<relative path>`, renders folders as navigation links, and renders every entry with emoji-only 💾 **Download** and 🗑️ **Delete** buttons (the Delete button asks for confirmation and issues a `DELETE /files/<relative path>` request). File names open the recording in the browser's video player. Deleting a folder removes the folder and all of its contents.
* **Recordings List JSON (`/files.json`, GET)**
  * **Usage:** Query a recordings folder listing programmatically or feed custom front-ends. Use `?dir=2026/11/09` to list a subfolder; omit `dir` for the recordings root.
  * **Format:** `application/json` - `{"folder":<string>, "path":<string>, "entries":[{"name":<string>, "isDirectory":<bool>, "sizeBytes":<long>, "lastModifiedMs":<long>}, ...]}`
* **Play or Download Recording (`/files/<relative path>`, GET or HEAD)**
  * **Usage:** Open a recorded MP4 in the browser's native video player, which starts streaming immediately and keeps working while the file is being read (MP4s are served as `video/mp4` with `Content-Disposition: inline`). Other files download as before. Use the 💾 **Download** button in the recordings list to save a copy; the player's own save/download control also works. Path segments include recording folders, e.g. `/files/2026/11/09/2026-11-09-093000-manual.mp4`. Supports a single `Range: bytes=...` request (including open-ended and suffix forms) so browsers can seek and stream progressively; the response advertises `Accept-Ranges: bytes`.
  * **Responses:** `200 OK` with the file bytes (or headers only for `HEAD`), `206 Partial Content` with `Content-Range` for a range request, `416 Range Not Satisfiable` for a range outside the file, `404 Not Found` if the file does not exist, `400 Bad Request` for invalid paths.
* **Delete Recording (`/files/<relative path>`, DELETE)**
  * **Usage:** Permanently delete a recorded MP4, or delete a folder and everything below it. The recordings root itself cannot be deleted.
  * **Responses:**
    * `200 OK`: `{"deleted":true}` - file or folder deleted.
    * `404 Not Found`: `{"error":"not_found"}` - no such file or folder in the recordings folder.
    * `500 Internal Server Error`: `{"error":"delete_failed"}` - the entry exists but could not be deleted.
* **Enable Streaming (`/control/start`, GET or POST)**
  * **Usage:** Re-enable the media routes after `/control/stop` (e.g. from a home-automation system). This only opens the streaming gate; it does not start the camera.
  * **On-demand behaviour:** when the app is in **On demand** mode (`recording_mode=off`) and no viewers are connected, `/control/start` leaves the server and its media routes available but keeps the camera and encoders released, so no video is captured or encoded until a viewer connects. The camera starts when the next HTTP or RTSP viewer connects and is released again about 300 ms after the last viewer disconnects. The on-phone preview, an active recording, a snapshot or a torch-held session still keeps the camera running. `/control/start` does not reconnect RTSP clients disconnected by `/control/stop`; they must reconnect themselves.
  * **Format:** `application/json` - the status object described under **Streaming Status** below, with `streamingEnabled` and the deprecated `streaming` alias set to `true`.
* **Disable Streaming (`/control/stop`, GET or POST)**
  * **Usage:** Stop serving the media routes (`/video/*`, `/audio*`, and the RTSP stream when enabled) without closing the listening port, and force-close any MJPEG, H.264, audio or RTSP viewers that are currently connected. The `/control/*` endpoints remain reachable so streaming can be turned back on remotely. When disabled, media routes return `503 Service Unavailable` with a hint to POST `/control/start`, and RTSP requests are refused. In **On demand** mode the camera is released once the last HTTP or RTSP stream connection is force-closed; a viewer that reconnects while streaming is disabled is refused.
  * **Format:** `application/json` - the status object described under **Streaming Status** below, with `streamingEnabled` and the deprecated `streaming` alias set to `false`.
* **Scheduled Streaming (`streaming_schedule_enabled`, `streaming_schedule_start`, `streaming_schedule_end`, `streaming_schedule_days`, GET query parameters)**
  * **Usage:** Scheduled streaming (default off; default window 08:00–18:00 every day). While enabled, the app automatically opens the streaming gate (`/control/start`) inside the daily window and closes it (`/control/stop`) outside it, disconnecting connected HTTP/RTSP viewers so an On demand camera can release and sleep. Days use bit 0 = Monday … bit 6 = Sunday (127 = every day), and the window may cross midnight. Turning the schedule off restores streaming. Overheat protection still takes precedence.
  * **Format:** `streaming_schedule_enabled=true|false`, `streaming_schedule_start=HH:mm`, `streaming_schedule_end=HH:mm`, `streaming_schedule_days=0..127` as query parameters. `/info.json` reports `settings.streamingScheduleEnabled`, `streamingScheduleStart`, `streamingScheduleEnd`, `streamingScheduleDays` and `streamingScheduleActive`.
* **Streaming Status (`/control/status`, GET)**
  * **Usage:** Query whether the media routes are enabled and what the camera is doing. `streamingEnabled` only means the routes accept connections; use `cameraActive` and `viewers` to see live activity. In **On demand** mode with no viewers, `streamingEnabled` is `true` while `cameraActive` is `false`.
  * **Format:** `application/json`
    ```json
    {
      "streamingEnabled": true,
      "streaming": true,
      "cameraActive": false,
      "viewers": {
        "mjpeg": 0,
        "h264": 0,
        "audio": 0,
        "rtsp": 0,
        "total": 0
      },
      "recording": false,
      "mode": "off"
    }
    ```
  * **Fields:**
    * `streamingEnabled`: The `/control/start` vs `/control/stop` gate. It is also `false` while overheat protection has paused streaming. It does not mean the camera is currently capturing.
    * `streaming`: **Deprecated** legacy alias that mirrors `streamingEnabled`. It will be removed in a future release; use `streamingEnabled` instead.
    * `cameraActive`: The camera is open and producing frames, whether because of a viewer, the on-phone preview, a recording, a snapshot, the torch or an always-on mode. It is sampled when the request is handled, so it may briefly remain `true` after `/control/stop` while the camera closes.
    * `viewers`: Connected consumers: `mjpeg`, `h264`, `audio` and `rtsp` counts, plus `total`. RTSP counts sessions that have requested video.
    * `recording`: A local MP4 recording is currently active.
    * `mode`: Camera/recording mode: `off` (On demand), `always_on`, `motion` or `continuous`.
* **App Log (`/log`, GET)**
  * **Usage:** Read the app's recent diagnostic messages (server, RTSP, ONVIF, camera, recording and `Pause` lines), including the lines kept from before the last app restart. Saved lines live in the app cache, so clearing the app cache removes them. Admin login only while **Enable Authentication** is on (the default); with it off, anyone on the network can read it, like every other admin route. The web control panel shows the same log under **Stream > App log**.
  * **Query:** `after=<n>` returns only the lines recorded after line `n` of the current app session. Omit it to read every line kept in memory, earlier app sessions first.
  * **Format:** `text/plain; charset=utf-8`, one line per entry: `yyyy-MM-dd HH:mm:ss.SSS [Source] message` in the phone's time zone, e.g. `2026-12-12 03:14:07.123 [RTSP] RTSP client 192.168.1.20 playing (video over TCP)`.
  * **Headers:** `X-Log-Session` changes when the app restarts; read the log again without `after` when it does. `X-Log-Last-Sequence` is the value to pass as `after` on the next read. Every response carries `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`.
  * **Responses:**
    * `200 OK`: the log lines.
    * `400 Bad Request`: `after` is not a whole number of 0 or more.
    * `401 Unauthorized`: missing or wrong credentials.
    * `403 Forbidden`: a view-only login.
    * `405 Method Not Allowed`: any method other than GET.
    * `503 Service Unavailable` with `Retry-After: 2`: a read without `after` arrived while the lines from before the last restart were still loading. Read again.

### 🎛️ Remote Control Commands

Settings can be changed dynamically by passing query parameters in HTTP GET requests (e.g., to the root path `/` or any control endpoint).

* **Parameters:**
  * `camera=<id|front|back|toggle>`: Switches the active camera sensor (supports logical:physical ids).
  * `resolution=<low|medium|high|auto|max|WxH>`: Change capture/stream resolution. Use `low|medium|high` for presets; `auto`/`max` or explicit `WxH` may be used to control the negotiated stream size.
  * `fps=<1..60>`: Main stream frame rate.
  * `fps_min=<1..60>`: Lowest frame rate auto-exposure may fall to in a dark scene (the "low-light FPS floor"; default 5, clamped to `fps`). The camera requests that range as `CONTROL_AE_TARGET_FPS_RANGE`, so a lower floor lets the driver lengthen the exposure instead of holding a fixed 1/`fps` s ceiling — this is what makes a dim room readable rather than nearly black. Setting it equal to `fps` restores the fixed-rate behaviour. Only ranges the camera advertises are used, and the camera is rebuilt when the value changes. The current value is reported as `settings.fpsMin` in `/info.json`, and the camera's advertised `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` as `settings.fpsRanges` (`[[lower, upper], …]`), which the web panel uses to list only the ranges the device can actually provide (as max/min pairs, e.g. 30/5).
  * `low_light_exposure=<off|50..500>`: Exposure time in ms for live video that is still dark when auto-exposure is at its limit (default `off`). Some cameras never use the low-light FPS floor: they advertise `[5,30]` but keep video at 1/10 s. When exposure time and ISO are at their ceiling and the frame stays dark for 3 seconds, the camera switches to this exposure time with auto-exposure off, trims the gain to keep a usable brightness, and returns to auto-exposure when that is enough again. The frame rate becomes `1000 / ms` (250 ms = 4 fps) and moving subjects blur more. Applied live, without a camera restart, and paused while the torch is lit. While active it sets the sensor frame duration directly, so it overrides the FPS floor. It does not replace Night-sight mode: Night-sight stops the live camera, and Auto Night-sight (Camera AE) can still switch to stills after its dwell unless Night-sight/Auto Night-sight is off. CameraX only, on cameras with manual sensor control. `/info.json` reports the effective value as `settings.lowLightExposure`, the longest supported time as `settings.lowLightExposureMaxMs` (`null` = unsupported) and `settings.lowLightExposureActive`.
  * `stream_bitrate=<auto|500..8000>`: Main stream target bitrate in kbps. `auto` scales ~0.2 bits per pixel per frame with resolution and frame rate.
  * `stream_bitrate_mode=<vbr|cbr>`: Main stream rate control mode (falls back to VBR when unsupported). Android 12+ enforces a minimum quality floor in VBR, so a low `stream_bitrate` can still produce a higher average bitrate; CBR bypasses that floor and stays closer to the target.
  * `stream_keyframe_interval=<1..120>`: Seconds between main stream keyframes.
  * `stream_denoise=<0..100>`: **Noise Reduction** slider. Spatial noise reduction runs on the phone's GPU before H.264 encoding; `0` disables it and the GPU load scales with the slider: levels 1–25 sample a 5-tap cross, 26–50 a full 3×3, 51–75 add one wider ring, and 76–100 add the second ring. It applies live only to the back camera's GPU H.264 path, so MJPEG, front-camera and software YUV streams are not filtered. When the web panel's preview is MJPEG, switch to H.264 to see the effect live; RTSP and recordings still use it. The current value is reported as `streamDenoise` in `/info.json`.
  * `zoom=<value>`: Adjusts the camera zoom ratio (e.g., `0.7`, `1.0`, `2.5`). Values below `1.0` select a wider field of view when supported by an ultra-wide camera. The per-camera supported `min` and `max` values are reported by `/info.json` in `cameras[].zoom`.
  * `scale=<value>`: Adjusts preview stream scale (per-camera; e.g., `0.5`, `1.0`).
  * `exposure=<value>`: Adjusts exposure compensation for the selected camera, as a step index in the range the sensor reports (usually ±12 steps of 1/3 EV, i.e. ±4 EV). The range, step size and support are reported as `settings.exposureCompensation` (`supported`, `min`, `max`, `stepEv`) in `/info.json`, and the web panel bounds its slider to them and shows the resulting EV shift. An out-of-range value is clamped. Applied live; no camera restart.
  * `contrast=<value>`: Adjusts contrast (software; per-camera, integer).
  * `torch=<on|off|toggle>`: Controls the flashlight.
  * `audio_gain=<value>`: Changes microphone gain multiplier (e.g., `1.0`, `2.0`).
  * `microphone=<id>`: Selects the microphone used for streaming and recording from the ids in `/info.json` `microphones`. The selection is saved; if the device is no longer available the built-in microphone is used.
  * `focus_distance=<0..1|-1>`: Set a fixed manual focus distance, where `0` is infinity and `1` is the lens' nearest focus distance. `-1` restores autofocus. The distance is saved per camera and re-applied whenever the camera restarts (including when an On-demand camera wakes for a new viewer). Manual focus is only gradable on the CameraX path; Camera1 (used on LEGACY HALs such as older Xiaomi devices) has no focus-distance control, so the web UI points those users at `focus_lock`.
  * `focus_lock=<on|off>`: Freeze autofocus at the lens' current position, so continuous autofocus stops hunting without moving the lens. `off` resumes continuous autofocus. The lock and the lens position are saved per camera and re-applied when the camera restarts (viewer connect, resolution change, or an On-demand camera waking): CameraX restores the saved dioptre position exactly on modern HALs, while Camera1 and LEGACY Camera2 (no usable distance setter) run an autofocus scan and then hold the result. That scan now waits for the first frame, retries, and falls back to continuous autofocus instead of leaving the lens frozen at the new session's default, so an old camera recovers without unticking the box. The idle on-phone preview always uses continuous autofocus so it stays usable for framing; the saved lock is applied as soon as a viewer, snapshot or recording needs frames. Snapshot requests wait for a restart focus scan instead of capturing while the lens is still moving. It is exposed as a **Lock Focus** checkbox in the web UI: ticking it locks at the current position, unticking it resumes autofocus, and selecting a manual focus distance ticks and greys it out because a fixed manual distance is already locked. The phone preview also has a focus-lock button in the top-right row for locking a sharp preview before a viewer connects; it shows a toast when the lock is switched on or off. `/info.json` reports support per lens as `cameras[].focus.lock`, manual-distance support as `cameras[].focus.manual`, the nearest focus distance (dioptres) as `cameras[].focus.minDistance`, and the live backend state as `status.focusState`.
  * `focus_refocus=<any>`: Run one autofocus scan now and hold the result when focus is locked. The web UI exposes this as **Re-focus now**; it is useful on old cameras whose one-shot restore scan failed and saves toggling **Lock Focus** off and on.
  * `snapshot_res=<max|stream>`: Choose snapshot resolution for the selected camera (`max` for full sensor, `stream` to match current stream resolution).
  * `recording_mode=<off|always_on|motion|continuous|scheduled>`: Camera/recording behaviour with no viewer connected: on demand (`off`), scheduled segmented recording inside a daily window (`scheduled`), camera always on (`always_on`: keeps the stream ready for NVRs and samples Camera AE continuously, with optional notifications and recording), record on event (`motion`: records a clip when the selected video or audio events occur), or continuous segmented recording (`continuous`: notifications are optional). Outside the scheduled window the camera behaves like `off` and all notifications, including sound, are paused. The legacy `notify` value is still accepted as `always_on` with `notify_on_motion=true`.
  * `recording_events=<url-encoded JSON>`: Event trigger selection for `motion` (Record on event) mode. Keys are `video`, `audio` (source switches) and shared event types `any`, `person`, `vehicle`, `animal`. At least one source and one event type stay selected; video plus Any motion/sound are the defaults. The shared types apply to every selected source: video uses motion/object detection, audio uses sound detection. Event clips append the detected type to the filename, such as `video-person`, `video-vehicle`, `video-animal`, `audio-person`, `audio-vehicle`, `audio-animal` or `audio-sound`; any-motion clips keep the base `-motion.mp4` suffix.
  * `notify_on_motion=<true|false>`: Enable ONVIF motion events and phone motion notifications. It is forced off for `off` and otherwise independent of the recording mode. In `scheduled` mode it can be changed at any time but only delivers inside the scheduled window. Motion events travel over ONVIF, so enabling this switch also turns the ONVIF switch on, while turning ONVIF off clears it. When off for `always_on` or `continuous`, the detector does not run and no motion events are sent; continuous recording still records. `motion` (Record on event) keeps motion detection running for event clips even when this is off.
  * `recording_segment_minutes=<1..120>`: Length of each continuous-recording clip (default 5).
  * `recording_storage_limit_percent=<50..99>`: Delete the oldest recordings once the drive reaches this usage (default 90).
  * `record_audio=<true|false>`: Include microphone audio in local recordings (default `true`). Applies to the next clip; RTSP audio is controlled separately by `rtsp_audio`. The current value is reported as `settings.recordAudio` in `/info.json`.
  * `recording_schedule_start=<HH:mm>` / `recording_schedule_end=<HH:mm>` / `recording_schedule_days=<0..127>`: Daily window for the `scheduled` recording mode. Days use bit 0 = Monday … bit 6 = Sunday (127 = every day); the window may cross midnight. Outside the window the camera behaves like On demand and scheduled recording, motion/object detection, sound notifications and ONVIF events are paused.
  * `masking_enabled=<true|false>`: Master switch for privacy masks.
  * `masking_zones=<url-encoded JSON>`: Up to 8 zones with `type` (`blackout` or `blur`), normalised `x`, `y`, `width`, `height` and `blurRadius`. Sent as one JSON array by the web UI.
  * `siren=<on|off|toggle>` / `siren_duration_seconds=<0..3600>`: Control the software siren; a duration auto-stops it.
  * `torch_strength=<0..8>`: API 33+ flash brightness (0 = device default), falling back to the binary torch.
  * `motion_zones=<url-encoded JSON>`: Up to 8 normalised motion zones; with no zones the whole frame is watched.
  * `motion_arm_schedule=<true|false>` / `motion_arm_start=<HH:mm>` / `motion_arm_end=<HH:mm>` / `motion_arm_days=<0..127>`: Arm the detection only inside the window/day mask.
  * `motion_cooldown_seconds=<0..3600>`: Quiet time that groups recurring motion into one notification session and one alert. ONVIF motion state clears about five seconds after the last motion frame.
  * `ml_detection=<true|false>` / `ml_confidence=<0..100>` / `ml_people`, `ml_animals`, `ml_vehicles=<true|false>`: Independent detection-notification switches. `ml_detection` is **Notify on motion** (any motion); the class switches enable **People**, **Animals** and **Vehicles** alerts and their ONVIF object events.
  * `ml_model_download=true`: Download and verify the optional EfficientDet-Lite0 model.
  * `sound_detection=<true|false>` / `sound_threshold=<0..100>` / `sound_adaptive_floor=<true|false>` / `sound_cooldown_seconds=<0..3600>`: RMS sound trigger settings.
  * `sound_classification=<true|false>` / `sound_confidence=<0..100>`: YAMNet labels on sound events (annotate-only).
  * `sound_model_download=true`: Download and verify the optional YAMNet model.
  * `eco_idle=<true|false>`: Drop to a low frame rate when unplugged, idle and thermally normal.
  * `keep_awake=<true|false>`: **Keep device awake** (default false), like `termux-wake-lock`. Holds a partial wake lock and a high-performance Wi-Fi lock while the service runs, even with no viewer, so the phone does not sleep and the servers stay reachable. Uses more battery. Doze still ignores the lock unless the app is exempt from battery optimization; `/info.json` reports `settings.keepAwakeEnabled` and `settings.keepAwakeBatteryExempt`.
  * `ftp_enabled`, `ftp_host`, `ftp_port`, `ftp_user`, `ftp_password`, `ftp_remote_path`, `ftp_passive`, `ftp_tls`, `ftp_delete_after_upload`: Upload finished recordings to FTP/FTPS in the background with retries. The password is stored in encrypted preferences and never returned by `/info.json`.
  * `ftp_test=true`: Test the FTP connection and report the result in `/info.json` (`ftpStatus`, `ftpLastError`).
  * `motion_sensitivity=<1..10>`: Motion detector sensitivity.
  * `motion_record_stop_delay=<0..300>`: Seconds to keep a motion clip after motion clears.
  * `rotate=<degrees>`: Rotate video stream/snapshot (persisted per-camera).
  * `mirror=<true|false>`: Mirror the video.
  * `crop=<left,top,right,bottom|reset>`: Crop the stream and snapshots to a normalised rectangle (0..1) of the rotated frame, persisted per-camera. `reset` removes the crop and restores the full frame. Changes restart the camera so the H.264 encoder follows the crop's aspect ratio. In the web control panel, open **Settings → Crop** and drag a rectangle over the video preview; cropping is applied on the phone and can only be changed from a desktop browser.
  * `api=<auto|camerax|camera1>`: Prefer capture API implementation. In `auto`, a CameraX start whose H.264 GL surface never produces a frame falls back to Camera1; an explicit `camerax` choice stays on CameraX and switches H.264 to the software YUV path instead. A Camera1 HAL eviction (Camera error 2) also restarts the camera automatically, and a running session that stops drawing camera frames or producing H.264 output is rebuilt on a watchdog even when no viewer connects or disconnects. The web **Stream → Camera backend** section exposes this choice and shows the active backend: CameraX uses the phone-preview pipeline and is usually more focus-stable, but is limited to 720p on LEGACY phones; Camera1 reaches full HD on those phones but its video autofocus may hunt.
  * `night_mode=<on|off>`: Replace live video with night-mode still photos on cameras that support it. The camera takes one night-sight / night-scene / low-light still at a time and feeds it into the current MJPEG or H.264 stream, so the frame rate drops to match the exposure time. If two consecutive stills time out, the selection stays on but the stream falls back to normal live video (with grayscale still following the night decision) so a legacy HAL cannot leave the camera on a frozen frame. When Auto Night-sight mode owns the switch, the web UI sends `night_mode_override` instead so a manual toggle becomes a temporary override. `/info.json` reports `settings.nightMode.available` for the selected camera and `cameras[].nightMode.available` for each lens; `settings.nightMode.enabled` is the stored selection, while `nightSightDesired`, `nightSightOverride` and `active` describe the current automatic/override state.
  * `night_exposure=<ms>`: Night-mode shutter time in milliseconds, applied with auto-exposure off. Only available when `settings.nightMode.manual` is true. The usable range is reported as `settings.nightMode.exposureMinMs`/`exposureMaxMs` (also per lens under `cameras[].nightMode`), and the current value is `settings.nightMode.exposureMs`. The default is 50% of the usable range.
  * `night_iso=<value>`: Night-mode sensor sensitivity (ISO), applied with auto-exposure off. The usable range is reported as `settings.nightMode.isoMin`/`isoMax` (also per lens under `cameras[].nightMode`), and the current value is `settings.nightMode.iso`. Longer exposure and higher ISO brighten dark scenes; very long exposures blur movement.
  * `night_grayscale=<on|off>`: **Grayscale Night Mode** (default off). Removes chrominance from the live GL video pipeline and the night still loop while preserving luminance, contrast and detail, which hides coloured low-light sensor noise. It applies to both MJPEG and H.264 without restarting the stream, and never changes camera exposure or ISO. The current value is reported as `settings.nightMode.grayscale` in `/info.json`.
  * `night_grayscale_follow=<true|false>`: **Auto grayscale** (default false). When an automatic night-mode trigger is selected, the effective grayscale state follows that trigger's dark/light decision, independently of whether Night-sight mode is on. A dark trigger enables grayscale even with `night_mode` off; a light trigger disables it even if the manual checkbox is on. The manual Grayscale Night Mode checkbox remains enabled; toggling it while Auto grayscale owns the state creates a temporary override that expires on the next night/day transition. With no trigger selected (or no usable sensor/location decision yet), the manual `night_grayscale` setting applies. While a torch is lit, night-sight and grayscale are paused without clearing either selection, then restored when the torch turns off. `/info.json` reports `settings.nightMode.grayscaleFollow`, `grayscaleOverride`, `grayscaleDesired` and `grayscaleEffective`.
  * `night_lens=<camera id|off>`: **Night lens** (default off). While an automatic night-mode trigger says dark, the app switches to this camera id (as listed in `/info.json` `cameras[].id`, e.g. `0:3`) and remembers the lens it replaced; when the trigger says light, it switches back, unless a different lens was picked by hand during the night. Switching happens only on night/day transitions. `off` turns it off and, if the night lens is active, returns to the remembered lens. `/info.json` reports `settings.nightMode.lens` and `lensDay` (the remembered lens).
  * `night_grayscale_override=<on|off|clear>`: Temporary grayscale choice while Auto grayscale is active and the trigger has a night/day decision. It overrides the automatic state until the next trigger transition, then automation resumes. `clear` returns to the automatic state immediately. When Auto grayscale or the trigger is off, `on`/`off` update the manual `night_grayscale` setting instead.
  * `auto_night_mode=<off|gps|lux|gps_lux|schedule|camera_ae>`: Automatic night mode trigger. It is `off` until a trigger is explicitly selected. `gps` follows civil twilight (−6° sun elevation) from the phone's location; `lux` follows the phone's ambient light sensor; `gps_lux` uses either; `schedule` uses fixed local times; `camera_ae` uses the camera's ISO/exposure telemetry with frame-luma fallback from a day-referenced video/preview/analysis stream; processed night stills are never used for the decision. `camera_ae` works in every recording mode: in On demand it samples only while a viewer, recording, snapshot or the on-phone preview runs the camera and never keeps the camera open, and each new camera session starts in day video so it re-detects; with Camera always on it samples continuously. On cameras whose night mode is only an OEM CameraX extension there is no day-referenced stream while night-sight runs, so the decision latches until the night session ends. Selecting `off` stops the schedule and disables the switching, grayscale-follow and torch controls. The GPS position is cached for 24 hours; when it is unknown it is retried with exponential backoff up to once every five minutes, and the last known position or unknown state is kept in the app's cache directory (cleared when Android clears the app cache). Location permission is requested only when a GPS mode is selected: if it is missing, the phone shows a notification that opens the app so the permission can be granted, and the selected mode starts working as soon as it is allowed. `/info.json` reports the state as `settings.nightMode.autoMode` (and the legacy `auto` boolean), `autoSwitching`, `autoOffsetMinutes`, `autoLocationGranted`, `autoLocationAcquiring`, `autoLuxThreshold`, `autoLuxAvailable`, the live ambient-light reading `autoLux` (null unless a LUX trigger is selected), `autoScheduleStart`, `autoScheduleEnd`, `autoCameraAeThreshold`, `autoCameraAeExitLuma`, `autoCameraAeSource`, `autoCameraAeLatched`, the live `autoCameraAe*` telemetry fields, and the phone-local `autoStart`/`autoEnd` times for the current or upcoming period.
  * `auto_night_switching=<true|false>`: **Auto Night-sight mode** (default false). When true, the selected trigger is allowed to switch night-sight stills itself. This is independent of Auto grayscale and the torch profile: any combination of the three can be selected. When false, the trigger still drives Auto grayscale and the torch profile, but night-sight is not toggled automatically. The manual Night-sight checkbox remains enabled; toggling it while Auto Night-sight owns the state creates a temporary override until the next night/day transition. `/info.json` reports the shared decision as `settings.nightMode.autoDark`, the stored selection as `enabled`, and the effective/override state as `nightSightDesired`, `nightSightOverride` and `active`.
  * `night_mode_override=<on|off|clear>`: Temporary Night-sight choice while Auto Night-sight mode is active and the trigger has a night/day decision. It overrides the automatic state until the next trigger transition, then automation resumes. `clear` returns to the automatic state immediately. When Auto Night-sight mode or the trigger is off, `on`/`off` update the regular `night_mode` selection instead.
  * `auto_night_offset=<minutes>`: Shift both GPS night-mode transitions by this many minutes (−999 to 999). Positive values make both switches happen later; negative values make them earlier.
  * `auto_night_lux=<lux>`: LUX threshold for `lux` and `gps_lux` modes (default 5). Night mode turns on below the value and off at or above it.
  * `auto_night_schedule_start=<HH:mm>` / `auto_night_schedule_end=<HH:mm>`: Local-time window for the `schedule` trigger (default `21:00`–`06:00`). The window may cross midnight.
  * `auto_night_camera_ae_threshold=<50..100>`: ISO percentage used to enter night in `camera_ae` mode (default 90). Entry also requires exposure at least 90% of the frame duration, or a clearly dark frame luma from the day-referenced stream, plus 15 seconds of continuous darkness. Exit normally takes 60 seconds of brightness; a nearly pure-white day-referenced frame (luma ≥ 240) forces a day switch after 10 seconds. Processed night stills are never used for metering. On demand meters only while the camera is running; Camera always on meters continuously.
  * `auto_night_camera_ae_exit_luma=<45..200>`: Frame luma needed to leave night in `camera_ae` mode (default 60). Lower it for dim indoor rooms whose fully lit frames stay below 60; the normal 60-second exit dwell still applies. `/info.json` reports the value as `autoCameraAeExitLuma`.
  * `night_torch_mode=<off|motion|always>`: Torch profile while the automatic trigger says it is dark. It is independent of Auto Night-sight mode and Auto grayscale; all three can be selected together. `motion` turns the torch on for motion and restores night-sight/grayscale after the timer; it requires an always-on camera mode with motion notifications enabled (Record on event, or Camera always on/Continuous recording with Notify on event). `always` keeps the torch on while the trigger says dark: in On demand it runs only while the camera session is active (viewer, recording, snapshot or preview) and turns off when the camera is released, while always-on modes keep it on for the whole dark period. **While any torch (manual, motion or always) is lit, night-sight and grayscale are paused without clearing their selections, and return when the torch turns off.** Camera AE can be combined with `always` in On demand because the dark decision is latched for that streaming session (LUX is also latched while the torch is on); it cannot be combined with `always` in always-on modes because the torch would blind the meter. `/info.json` reports `settings.nightMode.torchMode` (legacy `autoFlash` remains true only for `motion`) and `flashPaused` while the suppression is active.
  * `night_auto_flash=<true|false>`: Legacy alias for `night_torch_mode=motion|off`.
  * `night_auto_flash_seconds=<1..99>`: Seconds to keep the torch on after motion clears (default 10). Additional motion during this wait restarts the timer.
  * `osd_enabled=<true|false>`: Burn the text overlay into the video itself (H.264 and MJPEG, including RTSP and recordings). `/info.json` reports the per-element choices and background opacity under `settings.osd`.
  * `osd_time=<true|false>`, `osd_date=<true|false>`, `osd_battery=<true|false>`, `osd_wifi=<true|false>`, `osd_temperature=<true|false>`, `osd_camera_name_enabled=<true|false>`: Choose which overlay elements are shown. All elements are enabled by default when the overlay is switched on.
  * `osd_camera_name=<text>`: Camera-name line in the overlay. Leave empty to use the selected lens (for example `Back 0`). Maximum 40 characters.
  * `osd_background_alpha=<0..100>`: Opacity of the black backing layer behind the overlay text, in percent (default 55). `0` removes the backing layer entirely so only the text is burned in. The current value is reported as `settings.osd.backgroundAlpha` in `/info.json`.
  * `overheat_pause_c=<0..100>`: Pause streaming and automatic recording when the battery reaches this temperature in °C. Defaults to `45` when never set; `0` disables the guard. Streaming and recording use the same gate as `/control/stop` and resume after the battery cools by 3°C. When recording was active, the app posts a notification explaining the pause.
* **Example command:** `https://[ip_address]:[port]/?torch=on&zoom=2.0`

### 🎬 Motion events and recording

Choose a camera and automatic-recording mode under **Recordings** above. This section covers motion-event delivery and where clips are stored.

When Notify on event is enabled or Record on event is selected, the app compares luma frames in the background. **Sensitivity** (1 = least sensitive, 10 = most sensitive, default 5) controls how much the frame must change; lighting changes such as a TV cutting between scenes are ignored. Motion is published as `tns1:RuleEngine/CellMotionDetector/Motion` and `tns1:VideoSource/MotionAlarm` over both PullPoint (`CreatePullPointSubscription` + `PullMessages`) and WS-BaseNotification (`wsnt:Subscribe`, `Renew`, `Unsubscribe`). Home Assistant, ONVIF Device Manager and UniFi Protect poll via PullPoint; hardware NVRs (for example Xiongmai/VMS) subscribe and receive `wsnt:Notify` HTTP POSTs at their consumer address whenever motion starts or stops. With Notify on event off, or outside a Scheduled recording window, the ONVIF service stays available but no motion events are published; Record on event still uses motion detection.

Notifications to an NVR contain event metadata only (topic and motion state, no video) and are posted to the consumer URL the authenticated NVR supplies, which is normally plain HTTP on the local network.

* **Stop Recording After Motion** (under Sensitivity, default 10 seconds): how long a motion recording keeps running after motion clears; `0` stops immediately.
* **Continuous Clip Length** (default 5 minutes): how often continuous recording closes the current file. **Delete Oldest Clips at** (default 90%) removes the oldest recordings once that drive usage is reached.
* **Record video with audio** (default on): include microphone audio in local recordings. Uncheck it under **Recordings → Settings** in the web panel to record video only; the choice applies to new clips and leaves RTSP audio unchanged.

Recordings are saved to `Movies/AndroidIPCamera` by default. Choose another folder, such as one on an SD card, under **Settings > Recording > Recording Storage Location**.

ONVIF and RTSP use the username and password from the Authentication settings. ONVIF discovery uses UDP multicast, so the phone and the client must be on the same network (or reachable through a VPN that forwards multicast).

</details>

<details>
<summary>Permissions</summary>

The app uses the following permissions to function:

* **Camera (`android.permission.CAMERA`):** Required to capture and stream the video feed.
* **Microphone (`android.permission.RECORD_AUDIO`):** Required to record and stream audio. (Requested optionally at runtime; streaming works without audio if denied). **Audio routing (`android.permission.MODIFY_AUDIO_SETTINGS`):** Normal permission used to activate Bluetooth SCO microphone capture when a Bluetooth headset is selected.
* **Notifications (`android.permission.POST_NOTIFICATIONS`):** Required on Android 13+ to post a persistent foreground service notification, keeping the background streaming server running reliably, and to send motion alerts while the camera is always on.
* **Network (`android.permission.INTERNET`, `android.permission.ACCESS_NETWORK_STATE`):** Required to host the server and stream data to your browser/connected clients.
* **Storage (`android.permission.READ_EXTERNAL_STORAGE`, `android.permission.WRITE_EXTERNAL_STORAGE`):** Required on older Android versions to load custom TLS/HTTPS certificates from file storage and to save locally recorded MP4 files (`WRITE_EXTERNAL_STORAGE` only applies to Android 9 / API 28 and below; on newer versions recordings are saved to app-specific storage without extra permissions).
* **Wi-Fi & Location (`android.permission.ACCESS_WIFI_STATE`, `android.permission.ACCESS_FINE_LOCATION`, `android.permission.ACCESS_COARSE_LOCATION`, `android.permission.NEARBY_WIFI_DEVICES`):** Used optionally to read the current Wi-Fi network's connection signal strength so it can be displayed in the web control panel overlay, and to follow sunrise/sunset for automatic night mode. Location access is not requested at first launch; it is requested only after a GPS night mode is selected (the phone shows a notification that opens the app). If location is not granted, the Wi-Fi icon is hidden and GPS night mode waits for permission; manual night mode still works.
* **Full-screen intent (`android.permission.USE_FULL_SCREEN_INTENT`):** Optional, and denied by default for most apps on Android 14 and newer. Used after an automatic update, and while the device is locked, to reopen the app over the lock screen so Android can restore the camera/microphone foreground service. The app asks once and also lists it under **Settings > Startup > Full-screen notifications**; updates installed through Obtainium's built-in installer keep the grant, while installing by opening the APK with the system installer resets it to denied. Without the grant, tap the post-update notification to resume the camera instead. It is not used for motion alerts.
* **Start on boot (`android.permission.RECEIVE_BOOT_COMPLETED`):** Allows the app to optionally offer to start streaming after the device boots. This feature is off by default and must be enabled in the app settings. On Android 14 and newer the app posts a notification after boot and streaming starts when it is tapped, because Android only allows the camera/microphone foreground service to start while the app is in the foreground.

</details>

<details>
<summary>Reproducible builds</summary>

> **Build releases in the container.** Native macOS and Windows builds are not byte-for-byte identical to Linux builds - the Rust compiler, Android NDK and JDK each ship separate host toolchains - so they do not match the F-Droid APK. Build the release APK in the provided Docker builder or on a Linux CI runner, not with Android Studio's native toolchain.
>
> The builder image is pinned to `linux/amd64` because the Android NDK only ships x86_64 Linux host tools. On Apple Silicon, ARM Windows and ARM Linux hosts Docker runs it through x86_64 emulation: Docker Desktop does this automatically (Rosetta on Apple Silicon), while ARM Linux needs `qemu-user-static`/binfmt support for x86_64 containers. Docker prints a platform-mismatch warning on ARM hosts; it is expected and the build still runs.
>
> Run the commands below from the repository root, so the mounted `/workspace` contains `gradlew` and `rust-toolchain.toml`.

This project uses [reproducible builds](https://f-droid.org/docs/Reproducible_Builds/). Release APKs should be built from a clean tree at the tagged commit in the container:

```bash
docker build -t android-ip-camera:builder .
docker run --rm \
  -v "$PWD":/workspace \
  -v "$HOME/.cache":/cache \
  android-ip-camera:builder release #-PenableAbiSplits=false
```

The container keeps the Android SDK, NDK, Gradle caches and Rust toolchain in `$HOME/.cache` (`android-sdk/`, `gradle/`, `cargo/` and `rustup/`) and installs them on the first run, so later builds start quickly. Delete those directories to force a clean reinstall. Gradle's daemon is disabled in the container because it cannot survive the end of a `docker run`.

Signed app bundle build (verified afterwards like the APK release):

```bash
docker run --rm \
  -v "$PWD":/workspace \
  -v "$HOME/.cache":/cache \
  android-ip-camera:builder releaseBundle
```

Debug build:

```bash
docker run --rm \
  -v "$PWD":/workspace \
  -v "$HOME/.cache":/cache \
  android-ip-camera:builder debug
```

Clean the Gradle build outputs, or wipe the cached toolchains to force a fresh install:

```bash
docker run --rm \
  -v "$PWD":/workspace \
  -v "$HOME/.cache":/cache \
  android-ip-camera:builder clean

docker run --rm \
  -v "$HOME/.cache":/cache \
  android-ip-camera:builder clean-cache
```

Signing: copy `signing.properties.default` to `signing.properties`, set `storeFile` to your keystore (for example `app/signing-key.jks`) and fill in the passwords. Without `signing.properties`, add `-PskipSigning` to the `release` or `releaseBundle` command to produce an unsigned APK or bundle.

The release variant will automatically sign the APK and app bundle builds. Build-tools 35+ is known to produce signatures that fail reproducibility verification.

The OpenTunnel client is compiled from `opentunnel-native` by the Gradle build, so a local build also needs the Android NDK `27.2.12479018` and a Rust toolchain with the `aarch64-linux-android` and `armv7-linux-androideabi` targets. The Docker builder installs both. Cargo builds with `--locked`, so crate versions come from `opentunnel-native/Cargo.lock`. The Docker builder caches downloaded crates in `$HOME/.cache/cargo` (`CARGO_HOME`) and fetches only the changed crates after a lockfile update.

### Build Variants

By default, release builds generate architecture-specific APK splits for `arm64-v8a` and `armeabi-v7a` (the Rust OpenTunnel client is built for both) in addition to a universal APK. For F-Droid and other scenarios where a single universal APK is preferred, you can disable ABI splits:

**F-Droid builds (single universal APK):**
```bash
./gradlew clean assembleRelease -PenableAbiSplits=false
```

**Release builds with architecture-specific APKs (default):**
```bash
./gradlew clean assembleRelease
```

**Release build as an app bundle:**
```bash
./gradlew clean bundleRelease
```

The Docker builder wraps this as `apic-build releaseBundle`, which also verifies the bundle's signature and certificate after the build.

The `enableAbiSplits` property defaults to `true`. Set it to `false` to generate only the universal APK, which is the recommended approach for F-Droid to avoid unnecessary complexity in the build pipeline.

Every APK only packages the `arm64-v8a` and `armeabi-v7a` ABIs (`ndk.abiFilters` in `app/build.gradle`). CameraX ships an x86/x86_64 build of `libimage_processing_util_jni.so`, but the OpenTunnel client is only built for ARM. Packaging the CameraX x86 libraries would advertise x86 support (for example in the F-Droid listing) even though remote access would not work there.

To verify that two unsigned builds from the same source are identical:

```bash
mkdir -p build/unsigned
./gradlew clean assembleRelease -PskipSigning --no-daemon --max-workers=1 -Dorg.gradle.parallel=false
cp app/build/outputs/apk/release/*universal-release.apk build/unsigned/build1.apk
./gradlew clean assembleRelease -PskipSigning --no-daemon --max-workers=1 -Dorg.gradle.parallel=false
cp app/build/outputs/apk/release/*universal-release.apk build/unsigned/build2.apk
cmp -s build/unsigned/build1.apk build/unsigned/build2.apk && echo OK
# or: shasum -a 256 build/unsigned/build1.apk build/unsigned/build2.apk
```

If they differ, inspect with `diffoscope build/unsigned/build1.apk build/unsigned/build2.apk`.

To verify your **signed** release APK matches an unsigned rebuild use `apksigcopier` - the first APK must be signed:

```bash
./gradlew clean assembleRelease
apksigcopier compare app/build/outputs/apk/release/*universal-release.apk --unsigned build/unsigned/build1.apk && echo OK
```

CI runs this check automatically via the [Reproducible Build workflow](.github/workflows/reproducible-build.yml).

Builds downloaded from the [official repository](https://github.com/DigitallyRefined/android-ip-camera/releases) should match the following signing certificate:

```bash
apksigner verify --print-certs app/build/outputs/apk/release/*universal-release.apk
Signer #1 certificate DN: CN=DigitallyRefined
Signer #1 certificate SHA-256 digest: 1111be81c861e199c6485d367c37680c4b778fba301980d2f0f9a2800f77f70a
Signer #1 certificate SHA-1 digest: 1560ceccdd719b2b97d431ad9a4c877abf5c2f32
Signer #1 certificate MD5 digest: 5fdf04f5b6bab9fdacbe28aa6dc85abb
```

### Regenerate store assets

The stylised store screenshots and feature graphic are rendered from the raw captures in `fastlane/metadata/android/en-US/images/phoneScreenshots/` with Pillow in Docker:

```bash
docker run --rm -v "$(pwd):/work" -w /work python:3.12-slim bash -c \
  "apt-get update -qq && apt-get install -y -qq fonts-noto-core fonts-dejavu-core > /dev/null 2>&1 && \
   pip install -q pillow && \
   python fastlane/scripts/store_assets.py"
```

Outputs are written to `fastlane/metadata/android/en-US/images/phoneScreenshots/stylised/`.

</details>

<details>
<summary>Translations</summary>

The Android UI, web control panel and documentation website can be translated. A new language needs the matching Android string resources and web strings file, plus a localized README for the website.

The app follows the device language by default. A language chosen in **Settings → Language** is stored as a per-app language and is also used by the web control panel. There is no separate "system language" entry: leave the selector untouched to keep following the device language.

### Android app

1. Copy `app/src/main/res/values/strings.xml` into a new resource folder with the Android language qualifier, for example `app/src/main/res/values-de/strings.xml` for German or `app/src/main/res/values-pt-rBR/strings.xml` for Brazilian Portuguese.
2. Translate the text but keep every `name` attribute and formatting placeholder (`%1$s`, `%2$d`, and so on) unchanged. Strings marked `translatable="false"` do not need translating.
3. Register the language in the in-app selector:
   - Add its BCP 47 tag to `app_language_values` in `app/src/main/res/values/strings.xml`.
   - Add its display name to `app_language_entries` in the same file, and translate that entry in each `values-<qualifier>/strings.xml`.
   Android then selects the matching `values-<qualifier>` folder from the app's current language.

To update an existing translation, edit only the matching `values-<qualifier>/strings.xml` file.

### Web control panel

The English web strings live in `app/src/main/assets/ui/strings.en.json`. The `/ui/strings.json` endpoint selects the file that matches the app's current locale — including a language chosen in **Settings → Language** — and falls back to English.

1. Copy `app/src/main/assets/ui/strings.en.json` to `app/src/main/assets/ui/strings.<language-tag>.json`, for example `strings.de.json` or `strings.pt-BR.json`.
2. Change the `"language"` value to the same BCP 47 tag and translate the values. Keep every key and every `{{placeholder}}` unchanged.
3. No route change is needed. The server tries the full locale (`pt-BR`), then the bare language (`pt`), then `strings.en.json`.

The page uses `data-i18n`, `data-i18n-title`, `data-i18n-aria-label` and `data-i18n-placeholder` attributes in `index.html`. When adding a new web string, add its key to both `strings.en.json` and `index.html`; JavaScript renders runtime text with the `t(key, params)` helper.

### Documentation website

The website uses Docusaurus i18n. The docs pages are generated from the root `README.md` by `website/plugins/readme-docs`, so translate the README rather than editing the generated files in `website/docs`.

1. Add the locale to `i18nLocales` in `website/docusaurus.config.ts`, for example `['en', 'fr']`, and optionally set its display name in `i18n.localeConfigs`. The navbar language dropdown appears automatically when more than one locale is configured.
2. Create `README.<locale>.md` next to the root `README.md`, for example `README.fr.md`. Keep the same order of top-level `##` sections and `<details>` blocks as `README.md`; the plugin matches them by position to keep page slugs and the sidebar structure. Sections missing from the localized README fall back to English.
3. Generate the website translation files:

   ```bash
   cd website
   npm run write-translations -- --locale <locale>
   ```

4. Translate the messages in `website/i18n/<locale>/code.json`, keeping the translation IDs unchanged. Also translate the generated navbar and footer strings in `website/i18n/<locale>/docusaurus-theme-classic/` and the docs sidebar categories in `website/i18n/<locale>/docusaurus-plugin-content-docs/current.json`. Any key left untranslated falls back to English.

To update an existing translation, edit `README.<locale>.md` and the matching files under `website/i18n/<locale>/`. If the English README adds, removes or reorders sections or `<details>` blocks, update the localized README to match its order so the generated pages stay aligned. Rebuild the site (or restart the development server) after changing the README.

### Checking a translation

* Build with the Docker builder (`... debug`). The app follows the Android system language by default. To test an explicit language, use **Settings → Language** in the app or, on Android 13 (API 33) and later, Android's per-app language setting (**Settings → Apps → Android IP Camera → Language**) — you do not need to change the device's overall system language. The web control panel follows the same setting.
* To test the system-language default again, clear the app's per-app language in the Android settings or reinstall the app.
* Open the web control panel and confirm the text changes. `GET /ui/strings.json` should return the translated object with its `"language"` field set.
* For the website, run `cd website && npm start -- --locale <locale>` and check the home page and docs, or run `npm run build` to build every configured locale.
* Compare the translated files against `strings.xml` and `strings.en.json` so no keys or placeholders are missed. The translation check fails if a language is missing either file or any key from the English strings.

Translation keys are kept in alphabetical order in both files. Run `python3 .github/scripts/check-lint.py --translations-only` after editing; it validates that every language has both the Android and web files, that every translation contains all English keys (Android strings marked `translatable="false"` excepted), and that keys stay sorted. CI also enforces the same check.

</details>
