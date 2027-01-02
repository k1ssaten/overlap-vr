# SteamVR alignment test

Use an isolated Windows account with no running SteamVR or Overlap process.
Set `RUNNER_TEMP` to the absolute path of a fresh test directory. The test creates
the runner's OpenVR paths file and removes it on exit. It stops if that file already exists.
Do not use it on a personal PC.

Install SteamVR in `C:\SteamVR`. [Build the PC app and driver](../../docs/development/README.md#build-the-pc-app-and-driver).
Use JDK 17 and Python 3. From the repository root, build the JVM headset and the
test provider, then start the test. Append case names to the last command to run a subset.

```powershell
& "$env:ProgramFiles\Git\bin\bash.exe" apps/spatial/gradlew -p tools/chain headset
cmake -S tools/chain -B build/chain -A x64
cmake --build build/chain --config Release
cmake --install build/chain --config Release --prefix build/player
python tools/chain/run.py
```

## What the test measures

The test installs the packaged driver through the desktop app. A separate provider
plays a streaming headset with 38 ms delay, two base stations that tell their place once, two moving controllers
and a waist tracker. It rotates the Lighthouse space 116 degrees and lowers it 2.57 m.
Only the test job builds this provider. The installed driver and the provider both run
in SteamVR's vrserver.

The Android app cannot run in this job. A JVM runs the actual headset Host, Wake,
Sightings, Live solver and station conversion code. It uses the Hub message format
and answers the PC's current layout. This lets the PC restart or send a corrected
layout during a test. The inputs are ideal finder detections and outline readings
of synthetic squares. The test does not measure camera accuracy, neural inference,
Android scheduling, or display latency.

A background OpenVR client reads both controllers in standing space. Every 20 ms
it compares each position with the trajectory at the time of the query. The CSV
includes the startup offset, the link state and the heading of the native window.
The test reads the title and the comparison number from the same state
that the window displays. The runner and the app use inherited pipes.
An empty tracking count means the client is offline.

| Case | Start of the reported interval |
|---|---|
| normal | Launch the desktop app before measurement. |
| early | Launch the desktop app after the JVM measures both stations offline. |
| steam-restart | Start a new vrserver after the app reports that SteamVR ended. |
| sleep | Wake the headset in a new room frame and shift the stream by 24 cm. |
| late | Launch the app with one station. The second station reports a wrong pose for 3 s. |
| pc-restart | Launch the app again after checking that the driver held the alignment for 2 s. |
| plain | Launch the app with a persistent error of 20 mm in X and 0.5° in yaw at the second station. |

For a separate run of `python tools/chain/run.py plain`, set `RUNNER_TEMP` to a new, empty directory.
This case can exceed the 10 mm median limit even with a perfect head match. The default
run keeps the six cases above it.

In `plain`, the headset sees the true mounts. The player averages the positions
that the two stations would give each controller and the waist tracker.
The game still compares both hands with the original trajectory. Equal weights
are a test assumption. The player does not run Valve's optical solver.

The clock stops when the window says **Synced**, the link says `aligned` and all six
devices have valid poses. Each recovery test must first sync before the interruption.
The final observation lasts 5 s.

For each sample with **Synced** on screen and an active reader, use the larger of
the two hand errors. The table reports the median and maximum of these samples.
A missing hand or an error above 30 mm counts as false sync until the next sample.
The total also includes the time the window still says **Synced** after vrserver exits.
The next column shows this offline portion separately.

The test fails if sync takes over 15 s, the median exceeds 10 mm, the maximum exceeds
50 mm, or false sync with the server running exceeds 0.1 s. The offline limit is
1.5 s. The app accepts the last head pose for 1 s, then the window needs time to
update. At least 150 valid synced samples must follow the final sync. These limits
apply to the synthetic scene.

A cloud runner can stop all processes for a second or more. The headset replay then
ends itself, because the real app would treat this as sleep. A second thread in the
replay tells the two cases apart. If no thread of the replay ran for 0.8 s or more,
the test runs that case once more as `<case>-again`. The table keeps both rows, and
the second result counts. If only the main thread waited, the case fails, and the
log shows the line. Any other failure is a failure.

The test writes the table and one CSV per case in `chain-results` under `RUNNER_TEMP`.

## Test the measurement tool

Use the same driver and test provider on a fresh GitHub-hosted Windows runner. Start with no sound device.
The test starts [cmd/truth](../../apps/desktop/cmd/truth) in a folder with a Chinese name and opens a separate console.
`console.py` reads that window. The program has no special mode for the test.

1. Without SteamVR and without a sound device, the program must say both. It must write no file. When the window closes,
   no process may stay.
2. `cable.ps1` installs a virtual sound cable. After that, `truth.py` can record what the computer plays.
3. `truth.py` starts vrserver with our driver and the provider of the chain test. The provider now ties the waist tracker
   to the head. A simulated person reads the instructions in the window and follows them, with a delay and with some looks
   that are too short. `truth.py` writes a wrong alignment into the memory of the driver, in the same way as the desktop app.

The table compares the answer of the program with this error. "SteamVR check" is the largest difference between the error
that a game sees at the tied tracker and the error that `truth.py` has written. "Heard" counts the instructions with speech
and the looks with a sound. The job fails if the median distance to the truth is more than 3 mm, if a direction word is wrong,
or if something was not heard.

```powershell
$env:CGO_ENABLED = '0'
$env:PYTHONUTF8 = '1'
go -C apps/desktop build -trimpath -o ../../build/Overlap-Truth.exe ./cmd/truth
python tools/chain/truth.py build/Overlap-Truth.exe 0
pwsh -NoProfile -File ./tools/chain/cable.ps1
python tools/chain/truth.py build/Overlap-Truth.exe 3
```
