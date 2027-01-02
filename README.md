<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/banner-dark.png">
    <img src="docs/banner.png" width="820" alt="Overlap VR">
  </picture>
</p>

<h3 align="center">Align headset and Lighthouse coordinate systems in SteamVR</h3>

<p align="center">The headset measures the base stations with its own cameras. No root access or head-mounted tracker needed.</p>

<p align="center">
  <a href="https://github.com/k1ssaten/overlap-vr/releases/latest"><img src="https://img.shields.io/github/v/release/k1ssaten/overlap-vr?label=release&style=flat-square&labelColor=16181D&color=3D5AFE" alt="Latest release"></a>
  <img src="https://img.shields.io/badge/headset-PICO%20Space%20Pro-F15A22?style=flat-square&labelColor=16181D" alt="PICO Space Pro">
</p>

<p align="center">
  <a href="https://github.com/k1ssaten/overlap-vr/releases/latest">Download</a> · <a href="docs/first-use.md">First use</a> · <a href="docs/troubleshooting.md">Troubleshooting</a> · <a href="docs/privacy.md">Data and privacy</a> · <a href="docs/development/README.md">Build</a>
</p>

<p align="center">
  <strong>English</strong> · <a href="README.zh-CN.md">简体中文</a>
</p>

<p align="center">
  <picture><source media="(prefers-color-scheme: dark)" srcset="docs/pc-synced-dark.en.png"><img src="docs/pc-synced.en.png" width="760" alt="The PC app shows Synced and the positions of the base stations, headset, controllers and trackers"></picture>
</p>

## Features

- One measurement of the base stations is sufficient. The app remembers the parts of the room that it has seen. After an app restart or when the headset is worn again, a look in one of these directions usually restores the alignment within a few seconds, without a base station in view.
- When the streaming app resets the tracking origin, the PC app realigns the controllers and trackers automatically.
- The PC app shows device positions, tracking status and battery levels. It uses the tracker locations set in SteamVR, or identifies waist and foot trackers from their motion.
- The PC app can turn off some wireless controllers and trackers. It switches the base stations via Bluetooth: manually at any time, or together with SteamVR when **Auto base station power** is enabled.

## How it works

<img src="docs/principle.svg" width="720" alt="On the left, the two coordinate systems give different positions for each base station. On the right, the positions agree.">

Blue shows the headset coordinate system. Orange shows the Lighthouse coordinate system in SteamVR.

1. Two neural networks run on the headset. The first detects base stations and their keypoints in color images from the left camera. The second extracts the outline of each housing from both camera images. When several objects in view are candidates, the detection confidence selects one. The direction of the head or the gaze can correct this selection. The second network then confirms it.
2. The headset fits a model of the housing to outlines from multiple viewpoints. The fit uses the lens parameters and the head pose at each exposure. It gives each base station’s position and orientation in headset coordinates.
3. The PC sends the headset a list of base stations from SteamVR or OpenHouse. The headset matches the observations to this list. It fits the base stations as one rigid body. Gravity constrains the pitch and roll of the group.
4. The PC uses the matched poses to calculate a rigid transform from Lighthouse to headset coordinates. This transform has six degrees of freedom. A comparison of head motion gives the transform from headset to SteamVR coordinates. It permits translation along three axes and rotation only about the vertical axis.
5. The PC combines the two transforms and sends the result to the SteamVR driver. The driver applies it to the poses of Lighthouse base stations, controllers and trackers. It reads the headset pose without changing it.
6. During the measurement, the app saves feature points on walls and furniture. After wake-up or an app restart, the headset matches the camera images with these points. This recovers the base station positions without a base station in view. If the matched area is too small, the position must also agree with the room map of the headset system. A direction without saved points needs a look at a base station. If the position is precise enough, the app can save directions you just looked at. During play, the headset uses brief observations of the base stations to correct tracking drift.

## Technology stack

| Component | Technology |
|---|---|
| Headset app | Kotlin, Compose, PICO Spatial SDK 6.3.4 |
| On-device inference | PICO SpatialML and LiteRT. Both networks can use the NPU or GPU, with the CPU as a fallback. |
| PC app | Go 1.27.4, [MyGo](https://github.com/egoist/mygo) |
| SteamVR driver | C++17, OpenVR Driver API |
| Local network | UDP for discovery, TCP for data transfer, ECDH (P-256) for key exchange, HKDF-SHA-256 for key derivation and AES-256-GCM for message encryption. |
| Installation and updates | NSIS builds the Windows installer. MyGo verifies the signature of each full or delta update package. Android verifies the APK signature. |

## Recognition models and builds

The [Python example](models/) uses the two models from the headset app to mark base station keypoints and the housing outline in an image.

See the [build guide](docs/development/README.md) for the PC app, SteamVR driver and headset app.

## System requirements

| Component | Requirements and test configuration |
|---|---|
| Headset | PICO Space Pro. Tests used PICO OS 6.4.0. |
| PC | Windows x64. SteamVR must run at least once after installation. |
| Lighthouse base stations | At least two. Tests used real hardware for Base Station 2.0 and synthetic images only for Base Station 1.0. |
| Tracked devices | At least one controller or tracker that uses Lighthouse |
| Network | The headset and the PC must be on the same local network. |
| Streaming app | Tests used PICO Connect. |

## Installation

Both packages are available from [GitHub Releases](https://github.com/k1ssaten/overlap-vr/releases/latest).

- The PC installer is `Overlap-VR-1.0.0-setup.exe`. SteamVR must be closed during installation. On first use, **Install driver** in the PC app registers the driver with SteamVR.
- APK installation requires a USB connection to the PC and USB debugging on the headset. The installation command is `adb install -r Overlap-VR-1.0.0-headset.apk`.

The [installation guide](docs/first-use.md#installation) covers USB debugging and adb setup. Both apps support in-app updates. The PC app must be updated before the headset app.

## Operating sequence

Except in step 4, the films show the headset (emulator) on the left and the PC on the right. During streaming, the left side shows the card in SteamVR. Both sides come from the same run. Waiting is cut.

### 1. Connect

<img src="docs/start.en.webp" width="100%" alt="Headset on the left, PC on the right: install the driver, compare the six digits, start the measurement">

Select **Install driver** in the PC app. Then open the headset app. If the six digits on both devices match, select **Allow** on the headset.

### 2. Measure

<img src="docs/measure.en.webp" width="100%" alt="Headset on the left, PC on the right: measure two base stations">

Select **Start measuring**. Look at a base station and move sideways. Measure at least two base stations, then select **Finish**.

### 3. Stream

<img src="docs/sync.en.webp" width="100%" alt="Headset on the left, PC on the right: allow background activity, stream to SteamVR, sync">

If a permission prompt appears, select **Allow background activity**. Then stream to SteamVR. When the positions are aligned, the PC app shows **Synced**.

### 4. Card in SteamVR

<img src="docs/card.en.webp" width="720" alt="Overlap card in SteamVR: battery levels and calibration">

If positions are slightly off, select **Calibrate** on the Overlap card in the SteamVR dashboard. Then look at any base station. The room and the devices in the film are demo data.

### 5. Put the headset on again

<img src="docs/again.en.webp" width="100%" alt="Headset on the left, PC on the right: put the headset on again, restore the positions">

Open the headset app and look around the room. The positions usually return within a few seconds. If the app asks for it, look at any base station. The app can remember directions you just looked at. Then start the stream. After you add or move a base station, measure again.

## Known limitations

- The app can mistake a reflection in a mirror for another base station. A wrong base station can be removed during the measurement.

## Feedback

- **Problems:** in the PC app, select **Settings** > **Feedback**. **Attach logs** is on by default, and you can turn it off. The logs contain no camera images.
- **Installation problems and suggestions:** open an issue on [GitHub](https://github.com/k1ssaten/overlap-vr/issues/new/choose). Everybody can read it.

See [Data and privacy](docs/privacy.md).

## License

Code: [MIT](LICENSE). Recognition models and station shapes: [CC BY-NC-SA 4.0](models/LICENSE).
