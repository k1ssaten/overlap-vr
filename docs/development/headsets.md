# Support another kind of headset

Keep the calculations in `:core` and the application rules in `:logic`.
Both use plain Kotlin. A rule can use a measured value but must not ask
which headset supplies it. See [module dependencies](design.md#headset-modules).

For another headset, supply these four parts.

| Part | What to supply |
| --- | --- |
| Vision | Implement `Vision` for the camera and both networks. Use a picture only until the next exposure or close. Reuse the frame buffers for work on the network thread. |
| Head | Implement `PoseSource`. Send poses on the boot clock with their map samples. Report failures and the retry state. |
| System | Supply `HeadsetSystem` for the display, screen-off events, clocks, camera permission and service errors. Reuse `AndroidSystem` where applicable. Keep the checks in `CameraPolicy` and the final check before each exposure. |
| Room | Open and close the room, read Stage poses and draw the guide. Supply optional eye tracking through `GazeSource`. The PICO room still uses the SDK directly in `:app`. |

## PICO implementation

`:pico` uses the same `device` flavors as `:app`. The SDK versions for
`headset` and `emulator` are in `apps/spatial/gradle.properties`.
The models stay in the app. `PoseService` runs in the `:pose` process.
`Stand` uses the tracking SDK directly to read the head pose in the Stage.

| Question | Answer for PICO | Rule that uses it |
| --- | --- | --- |
| How long must the cameras stay closed after the display goes on? | `Device.rest` | `Wake` |
| Which processors can run a network, and how long is the build? | `Processors.forFinder`, `Processors.forOutlines` | `Units`, `WallsFirst` |
| Which files does a processor use? | `Processor.files` | `Brain` |
| Does a build stop all other sessions? | `Device.BUILDS_ALONE` | `Brain` |
| How large is a camera picture? | `Device.image` | `Rig`, `Stored` |
| How do pictures and network results come to the app? | `PicoCamera`, `Brain`, `Ml`, `Nets.kt` | `Eyes`, `HeldLook`, `Peek` |
| How do head poses come to the app? | `HeadPoses.kt` | `PoseTrack` |
| How does the app draw in the room? | `Scene.kt` and the files that it uses | `Picture` |

`Device.kt` contains the values that we measured, with the conditions of the measurement. Do not copy a value
to another headset. Measure it again.

## Networks that are compiled for one chip

PICO OS compiles a network for the NPU each time that the app loads it. On the SM8850 this takes 11 seconds,
and no other session gets an answer during this time. Official packages contain both networks in a form that is
already compiled for this chip. They load in 0.4 seconds, and the results are the same bit for bit. All other
chips, and a system that refuses these files, use the usual networks.

The repository does not contain the compiled files. To make them, use the command `apply_plugin_main` and the
Qualcomm plugin from [LiteRT 2.1.0rc1](https://pypi.org/project/ai-edge-litert/2.1.0rc1/) on x86-64 Linux, with
Qualcomm AI Runtime 2.37.1.250807. That is the version in PICO OS 6.4.0. An older system refuses files from a newer
runtime. Copy the source models from `apps/spatial/app/src/main/assets/ml` to a working folder outside the checkout.
Run the command in that folder.

```sh
apply_plugin_main --cmd=apply --libs=PLUGIN_FOLDER --soc_manufacturer=Qualcomm --soc_model=SM8850 \
  --model=f4_896.tflite -o f4_896_sm8850.tflite
```

Repeat the command for `c3.tflite` with output `c3_sm8850.tflite`.
Put only `f4_896_sm8850.tflite` and `c3_sm8850.tflite` in `FOLDER/assets/ml`.
For a direct Gradle build, use `-Poverlap.compiled=FOLDER`.
For `tools/release`, set `OVERLAP_COMPILED` to `FOLDER` or pass `--compiled FOLDER`.
In `FOLDER/compiled.json`, map each compiled file name to
`{"from":"<source SHA-256>","sha256":"<compiled SHA-256>"}`. Use lowercase hexadecimal digests.

## Picture size and lenses

Pass the camera image size to the rig and to each reader of saved data. The PICO app uses
`Device.image` and `Rig.design(Device.image)`. For another headset, supply a `Rig` with the
measured lenses and image size. The readers reject data for a different size. Room and sweep
files without a size field use the original PICO dimensions.

## Add a value

1. Write the question that the value answers. If an existing value answers it, use that one.
2. If one value answers two questions, divide it.
3. Put the value in `Device.kt`. Write how you measured it.
4. Give it to the rule as a parameter. Test the rule with values of its own.
