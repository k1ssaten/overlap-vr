# Build and test Overlap VR

Overlap VR aligns headset and Lighthouse coordinate systems in SteamVR.
The headset app supports PICO Space Pro and runs without root access.

[首次使用](../first-use.zh-CN.md)　[遇到问题](../troubleshooting.zh-CN.md)　[数据与隐私](../privacy.zh-CN.md)

[First use](../first-use.md) | [Troubleshooting](../troubleshooting.md) | [Data and privacy](../privacy.md)

| Folder | Function | Language and tools |
|---|---|---|
| `apps/spatial` | Find base stations with the headset cameras. Send head poses and measurements to the PC. | Kotlin, Compose, PICO Spatial SDK |
| `apps/desktop` | Match the two coordinate systems and show the status. The core has no user interface. | Go, MyGo |
| `apps/driver` | Read the SteamVR poses and apply the alignment to Lighthouse devices. | C++17 |

See the [headset protocol](protocol.md), [alignment solver](solver.md), [state changes](design.md),
[event order checks](models/README.md) and [feedback fields](feedback-fields.md).

## How alignment works

1. The headset measures base stations in its own coordinate system.
2. The PC sends the station list from SteamVR or OpenHouse. The headset matches its measurements to the list.
   Steps 1 and 2 can occur in either order.
3. The PC compares head motion from the headset with head motion from SteamVR.
   The streaming app must report motion in a stable coordinate system with the same vertical direction.
   Tests include PICO Connect.
4. The PC combines the station match and the head match. It sends the result to the driver.

The PC needs at least two stations to confirm the alignment. If it can identify only the first
station from a complete measurement, it can show **Low accuracy**.
If two station arrangements look the same, hold a controller or wear a tracker, look at a station and move sideways when the app asks.

The driver keeps the last alignment when you exit the PC app. It loses that alignment when SteamVR stops.
By default, the driver requests a PC app launch with `-quiet -card` when SteamVR starts.
Windows Explorer starts the resident app with `-desktop -quiet`.
You can turn off **Start with SteamVR** in **Settings**.

## Devices

**Devices** lists the stations, controllers and trackers that SteamVR reports. It shows the battery level if the driver
supplies one. The app finds the trackers on the waist and the feet from their positions while the user walks. The user
can also select the body part. This changes only the names in the app. It does not change the roles in SteamVR.

The app can turn off wireless controllers and trackers. With the stock lighthouse driver it uses the tool of SteamVR,
and waits until SteamVR reports the device as disconnected. This can take 10 seconds. With OpenHouse it needs a 1.x
release from 1.0.5. With an older OpenHouse the button does not appear. Only the button on a device turns it on again.

## During play

Sleep suspends the current placement. After wake-up, the headset can reuse the measurement if it recognizes the same map.
It also checks visible stations during play. A change at one station can look like a change in the whole room.
Look at a second station to help the app tell the difference. Head motion alone cannot show a shift common to both systems.

Without background access, the headset can stop sending data about 30 seconds after you switch apps.
The PC can follow some changes of the streaming origin while the headset app is silent.
If updates stop, open the headset app again. Check the device positions before you play.

Tests with real equipment used a PICO Space Pro. Tests for Base Station 1.0 used synthetic images only.

## Before you send a change

From the repository root on macOS or Windows, run `go -C apps/desktop run . -demo` to try a simulated room.
For your own distribution, change `updates` in `apps/desktop/mygo.json`, `releasesPage` in
`apps/desktop/updates.go` and `feedbackOrigin` in `apps/desktop/feedback.go` (empty for export only).
Run `go -C apps/desktop test ./...` and the headset checks below before you submit a change.

## Build the PC app and driver

Use Windows x64 with CMake 3.20 or later, Visual Studio C++ tools, NSIS 3 and Go.
Put `makensis` on the search path.
See [go.mod](../../apps/desktop/go.mod) for the Go version. Start in the repository root.

```powershell
cmake -S apps/driver -B build/driver -A x64
cmake --build build/driver --config Release
ctest --test-dir build/driver -C Release
cmake --install build/driver --config Release --prefix apps/desktop/resources/driver
cd apps/desktop
go test ./...
$env:GOFLAGS = '-tags=mygo_nowebview'
go run github.com/egoist/mygo/cmd/mygo@v1.0.0-beta.16 build
```

MyGo puts the app and installer in `apps/desktop/build/windows-amd64`. Without a signing
key it skips the signed update archive. See [PC updates](updates.md) for release builds.

To save pictures of the window, set `LOOK_PICTURES` and `LOOK` as `look/look_test.go` shows, and run `go test ./look -run TestPictures`.

The separate `cmd/truth` tool estimates the error at the hands. The installer does not include it.
In `apps/desktop` on Windows x64, run `go build -trimpath ./cmd/truth`.
Attach one controller or tracker firmly to the headset. Start the tool and follow the instructions.
The tool reads driver memory and saves a text report and a CSV file with raw poses.
Check the folder that contains the executable. If the tool cannot write there, check the temporary folder.

### Build Windows binaries on macOS

Use Go as specified in [go.mod](../../apps/desktop/go.mod), CMake, the Xcode command
line tools, LLVM-MinGW and NSIS 3. Put `x86_64-w64-mingw32-clang++` and `makensis` on the
search path. Start in the repository root. The first three commands run the portable
driver tests on the Mac. The second build produces the Windows DLL.

```sh
cmake -S apps/driver -B build/host -DCMAKE_BUILD_TYPE=Release
cmake --build build/host --parallel 2
ctest --test-dir build/host --output-on-failure
cmake -S apps/driver -B build/driver -DCMAKE_SYSTEM_NAME=Windows \
  -DCMAKE_CXX_COMPILER=x86_64-w64-mingw32-clang++ -DCMAKE_BUILD_TYPE=Release
cmake --build build/driver --parallel 2
cmake --install build/driver --prefix apps/desktop/resources/driver
cd apps/desktop
go test ./...
GOFLAGS=-tags=mygo_nowebview go run github.com/egoist/mygo/cmd/mygo@v1.0.0-beta.16 build -platform windows/amd64
```

Test the installer and SteamVR integration on Windows.

## Build the headset app

Set `JAVA_HOME` to JDK 17 and `ANDROID_HOME` to an Android SDK with Platform 36
and Build Tools 36.0.0. On the first build, Gradle downloads the dependencies,
including the PICO Spatial SDK under [PICO’s own terms](https://developer.picoxr.com/document/distribute/sdk-license-terms/).
Both [recognition models](../../models/) and the station geometry are in the checkout.

From the repository root, use Python 3 to check the release fixtures and the
SHA-256 digests of the three assets. Then build the debug APK and run the core, logic and app checks.

```sh
python3 .github/tests/release_test.py
cd apps/spatial
./gradlew :app:assembleHeadsetDebug
./gradlew :core:checks :logic:checks :app:checks
```

On Windows, run the wrapper in Git Bash. The APK is at
`app/build/outputs/apk/headset/debug/app-headset-debug.apk` under `apps/spatial`.
Gradle generates a local debug key. The debug APK has the release application ID
and a different signature. It cannot update an official installation. The default
build omits the headset updater and the permission to install packages.

The `emulator` flavor uses simulated measurements.
To rebuild `libheadpose.so` and `libhandles.so`, set `ANDROID_NDK` to the NDK r29 folder.
Run `apps/spatial/pico/native/build.sh` from the repository root.

A build from this checkout compiles the networks on the headset at each start. Official packages contain
networks that are [already compiled for one chip](headsets.md#networks-that-are-compiled-for-one-chip).

For another kind of headset, read [Support another kind of headset](headsets.md).

## Third-party notices

- [Headset](../../apps/spatial/app/src/headset/assets/THIRD_PARTY_NOTICES.txt) in the APK under `assets`
- [Windows app and installer](../../apps/desktop/resources/THIRD_PARTY_NOTICES.txt) next to the installed executable
- [SteamVR driver](../../apps/driver/THIRD_PARTY_NOTICES.md) with the license texts in the driver folder under `licenses`
