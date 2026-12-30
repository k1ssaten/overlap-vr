<img src="docs/icon.png" width="88" alt="">

# Overlap VR

[中文](README.md) | **English**

Overlap VR aligns the coordinate system of SteamVR Lighthouse devices with that of a PICO headset. The headset uses its stereo cameras to measure base station poses without root access or a head-mounted tracker.

[Download](https://github.com/k1ssaten/overlap-vr/releases/latest) | [First use](docs/first-use.md) | [Troubleshooting](docs/troubleshooting.md) | [Data and privacy](docs/privacy.md)

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/pc-synced-dark.en.png"><img src="docs/pc-synced.en.png" width="720" alt="The PC app shows Synced and the positions of the base stations, headset, controllers and trackers"></picture>

## Features

- One measurement of the base stations is sufficient. The alignment returns automatically after an app restart or when the headset is worn again.
- When the streaming app resets the tracking origin, the PC app realigns the controllers and trackers automatically.
- The PC app shows device positions, tracking status and battery levels. It uses the tracker locations set in SteamVR, or identifies waist and foot trackers from their motion.
- The PC app can turn off some wireless controllers and trackers. It switches the base stations via Bluetooth: manually while SteamVR is closed, or together with SteamVR when **Auto base station power** is enabled.

## How it works

<img src="docs/principle.svg" width="720" alt="On the left, the two coordinate systems give different positions for each base station. On the right, the positions agree.">

Blue shows the headset coordinate system. Orange shows the Lighthouse coordinate system in SteamVR.

1. Two neural networks run on the headset. The first detects base stations and their keypoints in color images from the left camera. The second extracts the outline of each housing from both camera images.
2. The headset fits a model of the housing to outlines from multiple viewpoints. The fit uses the lens parameters and the head pose at each exposure. It gives each base station’s position and orientation in headset coordinates.
3. The PC sends the headset a list of base stations from SteamVR or OpenHouse. The headset matches the observations to this list. It fits the base stations as one rigid body. Gravity constrains the pitch and roll of the group.
4. The PC uses the matched poses to calculate a rigid transform from Lighthouse to headset coordinates. This transform has six degrees of freedom. A comparison of head motion gives the transform from headset to SteamVR coordinates. It permits translation along three axes and rotation only about the vertical axis.
5. The PC combines the two transforms and sends the result to the SteamVR driver. The driver applies it to the poses of Lighthouse base stations, controllers and trackers. It reads the headset pose without changing it.
6. After wake-up or an app restart, the headset can recover base station positions from nearby feature points. During play, the headset uses brief observations of the base stations to correct tracking drift.

## Technology stack

| Component | Technology |
|---|---|
| Headset app | Kotlin, Compose, PICO Spatial SDK 6.3.4 |
| On-device inference | PICO SpatialML and LiteRT. Both networks can use the NPU or GPU, with the CPU as a fallback. |
| PC app | Go 1.27.4, [MyGo](https://github.com/egoist/mygo) |
| SteamVR driver | C++17, OpenVR Driver API |
| Local network | UDP for discovery, TCP for data transfer, ECDH (P-256) for key exchange, HKDF-SHA-256 for key derivation and AES-256-GCM for message encryption. |
| Installation and updates | NSIS builds the Windows installer. MyGo verifies the signature of each full or delta update package. Android verifies the APK signature. |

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

- The PC installer is `Overlap-VR-0.13.5-setup.exe`. SteamVR must be closed during installation. On first use, **Install driver** in the PC app registers the driver with SteamVR.
- APK installation requires a USB connection to the PC and USB debugging on the headset. The installation command is `adb install -r Overlap-VR-0.13.5-headset.apk`.

The [installation guide](docs/first-use.md#installation) covers USB debugging and adb setup. Both apps support in-app updates. The PC app must be updated before the headset app.

## Operating sequence

Headset (emulator)

<img src="docs/guide.en.webp" width="720" alt="Measurement guide in the headset: find a base station, watch it and move sideways, find the next base station, measurement complete">

PC

<img src="docs/guide-pc.en.webp" width="720" alt="The same steps in the PC window: install the driver, compare the six digits, both base stations appear one after the other, stream to SteamVR, then Synced">

1. Before streaming, **Start measuring** opens the guide in the headset. The guide calls for sideways movement while facing each base station. The headset must measure at least two base stations.
2. **Finish** returns the app to the main window. If a permission prompt appears, **Allow background activity** keeps the app active during streaming.
3. On the first connection, both apps show a six-digit code. If the codes match, **Allow** on the headset confirms the connection.
4. When streaming to SteamVR starts, the headset needs a view of one of the base stations. The PC app shows **Synced** when alignment is complete.

## Known limitations

- The app can mistake a reflection in a mirror for another base station.
- Hardware tests did not cover base station power control, wireless device shutdown, tracker locations from SteamVR or the identification of foot trackers.

## Beta testing and feedback

Overlap VR is in beta. We will release the project’s source code once we have thoroughly tested its features and stability.

Room layouts, base station positions and device combinations vary. We need your feedback to learn how Overlap VR works in different setups. Tell us if a problem stops you from using the app, if a step feels awkward or if you have an idea for a new feature. Even a problem you saw only once can help us find a case we missed in testing.

- **Report a problem** in the PC app under **Settings** → **Feedback**. **Attach logs** is on by default. You can turn it off.
- **Installation problems and feature requests** are welcome on [GitHub Issues](https://github.com/k1ssaten/overlap-vr/issues/new/choose). Posts there are public.

The app sends diagnostic logs only when you submit feedback with **Attach logs** on. It removes sensitive information from the logs before sending them. The logs contain no camera images. We use the logs you submit through the app only to investigate problems and improve Overlap VR. We do not publish them. See [Data and privacy](docs/privacy.md) for details.
