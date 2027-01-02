# Support another kind of headset

The module `apps/spatial/core` contains the rules: when to look, how to solve, what to publish. It is plain
Kotlin without an Android or PICO library. A rule can use a value of the headset, but it must not ask which
headset it is.

The `:logic` module depends only on `:core`. It contains the calculations for the guide and the room
display, the update decisions and the files for pending measurements. The Android app supplies
the device data and draws the results.

Each question about a headset has one answer in one place. You can change one answer without a change to
the others.

| Question | Answer for PICO | Rule that uses it |
| --- | --- | --- |
| How long must the cameras stay closed after the display goes on? | `Device.rest` | `Wake` |
| Which processors can run a network, and how long is the build? | `Device.forFinder`, `Device.forOutlines` | `Units`, `WallsFirst` |
| Which files does a processor use? | `Processor.files` | `Brain` |
| Does a build stop all other sessions? | `Device.BUILDS_ALONE` | `Brain` |
| How large is a camera picture? | `Device.image` | `Rig`, `Stored` |
| How do pictures and network results come to the app? | `Ml.kt`, `Nets.kt` | `Eyes`, `HeldLook`, `Peek` |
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
