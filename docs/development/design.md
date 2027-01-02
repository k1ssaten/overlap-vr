# State and change order

Use this order to review a change. Each column has the letter of its row.
**X** identifies the part that makes the decision. **+** identifies an input
from the same update. Start at X. Check the rows below it that use its output.

| Need | Part | A | B | C | D | E | F | G | H | I | J | K | L |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A Keep the guide open across windows | Visit, RoomRequests, Foreground | X | | | | | | | | | | | |
| B Keep cameras off during sleep | CameraPolicy, Wake, Exposure | + | X | | | | | | | | | | |
| C Track the headset frame | World, Pause, Leap | | + | X | | | | | | | | | |
| D Find stations | CameraMeasure, Sightings | | + | + | X | | | | | | | | |
| E Measure their positions | Answer, Live, Solver | | + | + | + | X | | | | | | | |
| F Check and correct the measurement | Answer, TrackedFit, DriftTracker | + | + | + | | + | X | | | | | | |
| G Connect to the PC and send the fit | Host, Link, Batches, Replies | + | + | + | | + | + | X | | | | | |
| H Identify the SteamVR stations | align.picker | | | | | + | + | + | X | | | | |
| I Move devices between worlds | Aligner, driver | | | + | | | + | + | + | X | | | |
| J Report state | Aligner.decide, Replies, PCReply | | + | + | | + | + | + | | + | X | | |
| K Tell the user what to do | Guide, GuidePage, RoomResult | + | + | + | | + | | + | | | + | X | |
| L Draw marks at the correct positions | Join, Scene | + | | + | | + | | + | | | + | + | X |

Read the headset rows in this order for one update. `CameraPolicy` checks the
camera service and display. `World` selects the tracking frame. `Answer`
checks the fit. `Link` publishes it. The last PC list and reply are inputs
from an earlier update.

## Headset modules

| Module | Project dependencies | Responsibility |
| --- | --- | --- |
| `:core` | None | Solve the geometry and check the timing of camera requests. |
| `:logic` | `:core` | Own the measurement state, camera policy and device interfaces. |
| `:pico` | `:core`, `:logic` | Use the PICO SDK and native libraries for pictures, networks, poses and gaze. |
| `:app` | All three | Connect the parts in `Hub`, supply Android services, handle the PC link and draw the room. |

Keep Android, Compose and the PICO SDK out of `:core` and `:logic`.
`:pico` has no dependency on `:app`. The app supplies permission checks and log callbacks.
See [headset support](headsets.md) for the device interfaces.

## State owners

- On the main thread, `Opening` identifies the window request. `Visit.visibility`
  calls `RoomRequests.watch`. `inFront` accepts either started room of this visit.
  `showing` requires the room that owns the guide. Ignore rooms that are closing.
  Keep the last started room until the guide or the return window can take over.
- `Foreground` reports window and Stage starts and stops to `CameraPolicy`.
  Only `Visit` sets `inRoom`. Use `showing` and `seen` to
  decide when to hide the window.
- `RoomModel` begins and ends one visit to the room. `RoomVisit` has the scope of
  the visit and publishes its steps. `RoomCard` has the words and the points on
  the card. `RoomView` has the Stage, the head pose and the picture. `RoomGuide`
  measures, and `GuidePage` changes each cue into a picture and words.
  `RoomResult` shows the answer. Only `RoomView.enter` can change the Stage.
- On a repeat start in the background, `CameraPolicy` lets `Runner` keep the
  camera service type only if it is active and permission is still valid.
  Check permission and the service again after the last display query.
  Before each picture, `Ml` calls `Exposure.submit` to check the display,
  pose and session epoch. A screen-off event ends the session even if
  the display comes back on during the query.
- The pose reader sends `Pause.Comparison` with its `HeadPose`. In `World`,
  let `Pause` accept the row before you update tracking. If the pipe ends
  while the service is alive, the app automatically retries the binding
  if it still needs poses.
  Android reconnects a dead process.
- Only `World` can change the room. `Answer` can request a new room if
  motion invalidates pictures in use. Keep the original fit across a jump
  only if the measured change spans the end of the old frame.
- `AnswerState` coordinates the placement (`FitState`), retained survey
  (`SweepArchive`), visit handoff (`CaptureState`) and search (`ReturnSearch`).
  Under `outgoing`, readers see live values. Other readers see one `AnswerView`.
  Publish changes only when the outermost operation ends.
- `Answer` publishes the fit, count and measurement time together. A visit
  can resume for 180 s. For a confirmed list, reuse the same crops to
  correct the fit for up to 60 s. The limit is 120 s if there are more
  than two groups or more than two listed stations. Keep any earlier deadline.
  Expire these references independently.
- `Link.onLayout` asks `Answer` to check a new list. Withdraw a conflicting
  fit before publishing the list. Drop the list on disconnect, `noLayout`
  or `no_steamvr`. Only the next live list can restore a retained fit.
- See the lock order in `Hub.kt`. Hold `outgoing` for world changes, pose
  batches, fits and numbered replies. Release it before a display query.
  On reconnect, `Batches` keeps queued poses. A new world discards them.
- `Host` checks the link version before pairing. `Replies` owns the revision,
  PC status and `answerDue` for this link. Clear the ready flag on disconnect.
  Send a waiting fit when the link is ready, the PC has sent its station list
  and `currentRoom()` is true.
  Check the room, tracking and [revision](protocol.md) before you accept `aligned`.
- Send the fit before `done`. Read the step, progress, hint and preview
  from one `GuideState`. The result card stays until the user selects a button.
  The cameras stay open for another sweep for at most 60 seconds.

## Feedback between updates

A Stage transfer can wait for the display to wake. The PC uses the last guide
step. A reply can schedule a later camera check. A new list can require a new
fit. Process each observation as a new event. Only the measurement code can
replace or discard a fit.

## Check a change

In `apps/spatial`, run `./gradlew :core:checks :logic:checks :app:compileHeadsetDebugKotlin`.
From the repository root, run `python3 tools/state.py` with JDK 17.
Append class names to limit the list. W and R show writes and reads in the
compiled app, logic and PICO modules. To check the owners above, run the following command.

```sh
python3 tools/state.py --summary Hub Safety CameraPolicy World Answer AnswerPublication AnswerState FitState SweepArchive CaptureState ReturnSearch RetainedSweep Link Ask Replies Batches HeadPoses PoseService
```

The summary counts mutable fields and the methods that write to each field.
The `Outside` column counts fields with a writer in another JVM class. A nested
class counts as a separate class. The tool follows property accessors and counts
each writer method once per field. It excludes initial values and changes inside
referenced objects. Check those changes and thread entry points in the source.
The last column gives the length of each Kotlin source file in lines.

Run the [event order checks](models/README.md) for the affected components.
