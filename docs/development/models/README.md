# Event order checks

Run TLC from TLA+ Tools 1.7.4 from the official TLA+ release. Set `JAR` to the jar path. Run the command
in this directory for each module. Keep the jar and state files outside the checkout.

```sh
work=$(mktemp -d)
java -Xmx1100m -XX:ActiveProcessorCount=3 -XX:+UseSerialGC -cp "$JAR" tlc2.TLC \
  -workers 1 -metadir "$work/states" -config Safety.cfg Visit
```

TLC uses breadth-first search. Counts below use `Safety.cfg`. To replay a failure,
use a copy of the configuration file. For a module that declares `Fixed`, set it to
`FALSE` in the copy. Replace `Safety` with the specified invariant. Use the path to
the copy after `-config`. The Pose and Recovery modules have no `Fixed` switch.
The graphs have finite bounds. One step can represent several calls.

## Headset checks

From `apps/spatial`, run `./gradlew :core:checks :logic:checks`. This includes `:core:orderChecks`,
which can also run separately. It searches the Kotlin decisions used by the app and
reports the shortest failing paths. A negative control removes the final camera check
in the test and must detect an expired first picture. No headset or TLC is necessary.

**Visit (33,481 states).** Two Starts, up to eight handoffs per burst and three requests
per handoff. Each Intent carries the visit UUID. `CurrentVisit` checks identity even if the
system reuses a Stage or restores an old Intent. `NoRestart` covers Back between two B
arrivals and a late B after window fallback. Assume distinct UUIDs and main-thread
delivery. `CanExit` assumes that Back reaches the app.

Only the current Stand draws marks (`OneDraw`). Each Stand has a separate Join.
The model treats pose processing as one step. The JVM suite checks numerical behavior
with delayed poses and jumps in `joinedInMotion`.

**Camera (67,392 states).** Half-second ticks model 4 s of display and 2 s of pose flow
for a session and its first picture (`FreshFirst`). After each seed write, check the task,
service, permission, display, epoch and pose. Later pictures require a pose at most
0.5 s old (`FreshLater`). A refused request does not open the camera. `Resume` checks
that the next fresh pose is sufficient in an open session. A change of world can still
end the measurement. The JVM suite checks gaps of 0.3 s and 0.8 s in the same world.

`Stopped` and `Granted` cover Back and permission withdrawal. Background work has its
own lifetime. `OneSession` assumes successful close and join in one process. The proof
ends at the final guard. It excludes missed notifications, physical screen changes after
that guard and orphaned service sessions.

## Link and alignment

**Link (372 states).** Publish two answers. Deliver 2 then 1 to break `Newest` in Hear.
This injection exceeds TCP ordering. The opposite directions can cross on TCP. A reply
to 1 after publication of 2 breaks `Checked`. Number publications and echo the revision.
The model permits loss, duplicates and delay for up to three publications.
A new connection clears both queues. The model withdraws confirmation on every new
publication. In the app, a small correction can keep the last confirmation for up to
0.5 s. Both apps must use [link version 3](../protocol.md#roles).

**Align (196 states).** Answer, successful Step, then disconnect breaks `Checked` before
the next Step. Go tests also cover withdrawal, replacement, a new room and a tracking gap.
Read current validity in each UI snapshot. The model checks two incompatible layouts and
two driver sessions. A new session needs a new head fit.

**Jump (35 states) and Recovery (25 states).** A gap breaks `Confirmed`. An unresolved
jump breaks `Recheck`. Require a fresh observation after an unresolved change.
The `DriftTracker` epoch prevents use of observations from before the change. Recovery checks
two successive unit translations. Apply each verified local change to the saved fit
even if SteamVR already caused a silent correction.
Assume correct detection, matching and ordered pose batches. No numerical or timing bound
follows from these checks.

## Driver memory

**Command (490 states).** Two writes can stop at any boundary. One restart can intervene.

- `Whole` and `Current` fail if Begin resets the mapping between rotation and translation.
  Reserve zero for unpublished data. Invalidate the session before reset and check it after
  the write of the odd sequence number.
- `TwoWriters` fails if B takes A's odd sequence, A publishes and B changes the rotation.
  A process lock covers separate handles.
  The Windows single-instance gate excludes the second desktop process.

**Pose (744 states).** Check a head slot or a device slot with two writers and one poll.
Four ring slots cover the half-ring limit and an overwrite in progress. Assume ordered
memory operations, unique sessions, no counter cycle during one read, one driver with
drained callbacks and cooperating apps. These checks exclude compiler and CPU reordering,
device identity and whole-frame atomicity.
