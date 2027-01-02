# Headset link, version 3

This document describes the connection between the headset app and the PC app. The two apps are in the same local
network. No other computer takes part.

## Roles

- The headset app listens. The PC app connects. Thus the PC needs no open port in its firewall.
- Port 47290 is used for UDP (search) and TCP (link).
- Each message is one JSON object in UTF-8. The key `t` gives the type. After the handshake,
  ignore unknown message types and keys. During the handshake, require the specified order.
- UDP discovery uses format 1. TCP requires link version 3 on both devices.

## Units

- Times are in seconds. Each side uses its own steady clock. The PC converts headset times to its own clock.
- Positions are in metres. Up is +y.
- A rotation is a unit quaternion in the order w, x, y, z.
- A pose carries points from the axes of a thing into a world.

## Search

The PC sends this datagram to the broadcast address of each network, and to the last known addresses:

```json
{"overlap": 1, "ask": "who"}
```

Some networks lose broadcasts. After three searches without an answer, the PC also sends the datagram to each address of
its own private networks, at most 254 in each network. It does this every 15 seconds while SteamVR runs. When SteamVR
does not run, the pause grows to 10 minutes.

The PC tries the address entered by the user first. After three consecutive attempts without a headset greeting,
the PC also searches automatically. A refusal or a version mismatch counts as a reply. Changing the address does
not clear previous refusals.

A headset app that runs answers to the sender:

```json
{"overlap": 1, "id": "b2c4…", "name": "PICO Space Pro", "port": 47290}
```

`id` is a random text that the headset app makes at its first start. It says nothing about the device or its owner.

## Threat model

1. A guest on the network can discover the headset ID, model and port.
2. Anyone who can read TCP traffic can see the greetings, message sizes and timing.
3. Encryption hides head poses, station and device positions, notes and pairing secrets from that observer.
4. A name, address or installation ID alone does not prove the identity of a device.
5. On first use, the user allows the PC in the headset. The PC does not ask. A false headset on the same network
   can thus connect to a PC that searches. It gets the places of the stations. This is accepted for use at home.
6. Both screens show the same six digits. If you compare them, an intermediary has one chance in a million.
7. Later links require proof of the stored key. Forgetting a peer closes its link and removes its local key.
8. A guest can interrupt service. A damaged or missing record ends the link at verification, EOF or timeout.
9. A paired peer can send false positions. Local matching still checks alignment. The last driver command can persist.
10. Local files and logs need separate protection. Access to a stored key can permit impersonation.

## Start of a link

Send exactly two cleartext greetings. Each ends with LF and contains at most 4096 bytes before LF.
Each side generates a fresh ECDH key pair on P-256. `pub` is the uncompressed point
(`04`, then 32 bytes each for X and Y), in lowercase hexadecimal.

| From | Greeting |
|---|---|
| PC | `{"t":"hello","v":3,"id":"…","name":"DESKTOP","app":"…","busy":true,"pub":"…"}` |
| Headset | `{"t":"hello","v":3,"id":"…","name":"…","model":"…","app":"…","pub":"…","known":true}` |

A PC can add `"busy":true` to its greeting. If the headset already serves another PC, it can
reply with `{"t":"busy","v":3}` and close. This reply contains no identity. It only changes
the connection hint while the PC retries. Do not start pairing or change a stored key.
Without this capability, a busy headset closes without a reply.

If the versions differ, the headset sends its version and a reason in `why` without a public
key. Close the connection after the greetings. Do not start pairing or change a stored key.

### Keys and records

Let H be SHA-256 of the PC greeting followed by the headset greeting, including both LF bytes.
Use the original bytes, without parsing and writing the JSON again. Use [HKDF-SHA-256](https://www.rfc-editor.org/rfc/rfc5869)
with the 32-byte ECDH result, salt H and UTF-8 info `Overlap v3`. Split the 128-byte result into
four 32-byte keys in order. Use them for PC transmission, headset transmission, new pairing and code comparison.

Every subsequent message, including a refusal, uses one AES-256-GCM record.

- Send a four-byte unsigned big-endian plaintext length, the ciphertext and a 16-byte tag.
  Authenticate the four length bytes as additional data. The JSON has no line terminator.
- Each direction starts at counter zero. The 12-byte IV is four zero bytes followed by the
  eight-byte big-endian counter. Increment once per record. Close before counter 2^32.
- Require 1 to 1,048,576 plaintext bytes. Read a complete record and check its tag before use.
  A missing, repeated or reordered record breaks the counter sequence. Close on the first error.
- The PC allows 3 seconds per handshake response. The headset allows 30 seconds for the initial
  exchange. The user has 85 seconds on the headset. The PC waits 90 seconds for the answer.
  After connection, each complete record must arrive within 5 seconds.

### First pairing and reconnection

If the headset reports `known` and the PC has a version 3 key, go directly to the proofs.
If either device lacks a key, do these steps first. The `value` fields use standard padded Base64.

| From | Encrypted step |
|---|---|
| PC | Generate 32 random bytes P. Send `pair` with `value` equal to SHA-256(P). |
| Headset | Generate 32 random bytes S. Send `challenge` with `value` equal to S. |
| PC | Send `open` with `value` equal to P. |
| Headset | Check the commitment. Send `show` and ask the user. |
| Headset | Send `yes` when the user allows the PC. |

Each device computes HMAC-SHA-256 with the comparison key over P followed by S.
Take the first four bytes as an unsigned big-endian integer modulo 1,000,000.
Display six decimal digits, including leading zeros. Never send the code.
The commitment fixes P before the headset sends S. After a refusal the headset asks no other
question for 10 seconds.

The PC sends its proof after `yes`. The headset requires the answer of the user and a valid PC proof
before it saves a key or releases data. The headset can send `no` with reason `user` or `hidden`.

For a new pairing use the derived pairing key. For a reconnect use the saved key.
The PC sends `proof` and the headset replies with `ready`. In each, `mac` is HMAC-SHA-256
in lowercase hexadecimal. The input is UTF-8 `Overlap v3 pc` or `Overlap v3 headset`,
respectively, followed by H. Close on a bad proof. The PC saves the key only after a valid
`ready`. Store it as `v3:` followed by 64 lowercase hexadecimal digits. Never send the key.

## Messages from the headset

| Type | Content |
|---|---|
| `p` | Head poses: `{"t":"p","room":"…","s":[[time,x,y,z,qw,qx,qy,qz],…]}`. About 20 messages in a second, each with all poses since the last one |
| `c` | Answer to `clock`: `{"t":"c","n":1,"pc":12.5,"hs":803.25}` |
| `s` | State, at each change and once in a second. See below |
| `a` | The base stations that the headset has found. See below |
| `n` | A line for the log of the PC: `{"t":"n","text":"…"}`, at most 400 characters. It has no serial numbers and no names |

`room` names the world of the headset. The headset gives it a new name when its world can be a different one, for
example after sleep. Poses and stations with different names cannot be compared.

### Head poses

The rows in `s` always use the same world as the stations. A headset can also report the transform from that
world to its local tracking space.

```json
{"t":"p","room":"…","since":803.25,"local":[0.02,0,0,1,0,0,0],"s":[[803.25,0,1,0,1,0,0,0]]}
```

- `local` is translation and rotation in the order x, y, z, qw, qx, qy, qz. The headset calculates it from two
  valid poses with the same time in one query. Apply the rotation first, then add the translation.
- The first batch on a link, in a new room or after a change includes `local` when available. Its `since`
  is the time of the first row on the headset clock. A batch cannot span a change.
- Later batches repeat only `since`. Use the transform only on the same link, in the same room and with that
  exact value. Keep it even if the clock comparison is still in progress. Without a valid reference, use only
  the world poses. Both fields are optional.
- Optional `recheck: true` means that the headset must check the station positions after tracking loss
  or a jump that it could not measure.
  The headset repeats this flag until a new observation supports the positions and the placement error
  at the hands is less than 0.05 m. The PC reports `relook` while it waits for the check.
  The headset also sets the flag after a sleep if its map did not change. The state message then gives a placement error
  below 0.05 m. In this case, the PC keeps the positions and does not ask the user to look at a station. If there is no
  stream, the PC reports `no_head`.

When `local` changes, the PC tests whether a fixed transform from local space still predicts the SteamVR head.
If it does, the PC keeps the head match and sets the new absolute transform in one step. Otherwise it uses
the previous world match if that still fits, or matches fresh poses. The head comparison cannot tell whether
the stations moved in the headset's world. After a gap of more than 0.3 seconds, the headset requests a look
as soon as tracking, the display and the view of a station permit it. After sleep, the headset assigns a new `room` ID.

### State

```json
{"t":"s","room":"…","awake":true,"step":"hold","stations":[{"id":"…","part":1},{"id":"…","part":1}],"hint":"still"}
```

| `step` | Meaning |
|---|---|
| `idle` | The app does not look for stations |
| `find` | It looks for the first station |
| `hold` | It measures a station |
| `walk` | The user must move to the side |
| `other` | It looks for one more station |
| `check` | The user compares the result with their own controllers |
| `done` | It is finished |
| `more` | The user can finish the measurement or look for another station, with or without a `layout` |
| `quiet` | The headset searches for the room without the guide. It can keep the cameras open for up to 120 s in total before it switches to short looks. Do not show this state to the user |

`part` is the measured part of a station, from 0 to 1. `hint` is empty, `far`, `still`, `unsure` or `accuracy`.

`locked` is optional. It is the number of stations that the headset has measured in this world, with or without a
`layout`. `places` is optional. It lists the measured stations in the format of message `a`.
The ID is empty until the headset knows it. The PC uses `places` to draw, number and count the measured stations.
A place can have `n`, the number that the headset shows beside the station during a measurement.
The PC gives the station the same number. `pauses` is optional. It is true when the user has not permitted the app
to continue in the background. The system of the headset then stops the app soon after the user has left it.

`known` is optional. It is true when the headset remembers a measured room, also one from before the start of the app,
and looks for it when it has no places. One look at a station can then bring them back. It stays true between two looks.

`recallSight` is optional. During recovery, `seen` means the finder recently saw a station.
`none` means repeated finder attempts saw no station. An absent or empty value gives no information.
Only show it in `slept` or `relook`. A search by surroundings alone gives no finder evidence.
This field does not confirm a placement or change a revision.

`sd` is the optional total hand error in metres. It increases while the headset cannot see a station.
Optional `placementSD` gives the error of the current placement, including drift. It can be zero.
It updates the value in the answer with the same revision. If either message omits `placementSD`,
the PC uses the total error for this check.
`checked` is optional. It tells how many seconds ago the
headset last saw a station at its expected place. Its age alone does not end the confirmation. Matching head poses
cannot detect a shift common to both worlds, so `sd` must hold that possibility.

The headset can include `stationError` and `handError` in the state and in the station answer.
They are estimates for display only. The first gives the typical position error of a station centre.
The second gives the headset part of the position error at a hand 0.6 m from the head.
Both use metres. Send the values without rounding. Omit unknown values.

Optional `revision` identifies the answer that the state updates. A state for a newer answer
prevents confirmation of the previous one. An older state cannot replace a newer estimate.

`look` is optional: `{"on":true,"seen":1,"ended":""}`. It tells about the search for the stations while another program is
in front. `seen` is the largest station count in any one observation during this search. `ended` gives the result.
`done` means the headset checked the positions or the search timed out after the headset saw at least one station.
`none` means the headset saw no station in time. `off` means it saw the stations clearly at positions that differ
from those in SteamVR. An unrecognized station does not by itself end the search.

`floor` is optional. It is the height of the floor in the headset's world, in metres. That world begins where the head
was when the tracking began, so its zero is not the floor. Without `floor` the PC takes the floor of SteamVR.

### Stations

```json
{"t":"a","room":"…","from":"camera","sd":0.004,"age":2.5,"stations":[{"id":"…","p":[1,2,3],"q":[1,0,0,0],"seen":14}]}
```

- `id` is the id from the last `layout` message.
- `from` is `camera` for both new and restored measurements.
- `sd` is the expected error of the places in metres. A side that does not know it sends 0.
- `age` is optional. It tells how many seconds ago the stations were measured.
- `seen` is the number of pictures. It is 0 for a station that was placed with the layout only.
- Optional `misplaced` gives the ID of one station whose listed position disagrees with the survey.
  The headset omits that station from `stations` and all other orders. The PC fits the remaining
  stations. A new answer without this field clears the warning.
- `others` is optional. It has at most three other lists of the same stations. The pictures permit them too, for example
  when the stations are at the same height and look at each other. The ids are then at other places.
- `margin` is optional. It tells how much better `stations` agrees with the pictures than the best of `others`. When it
  is less than 12, the PC must not trust `stations` alone. When it is not there, the headset is sure.
- The headset can lock the stations before the link starts. It then sends the message after it gets the `layout`.
- The headset sends the stations before it sends the state `done`, and once more after the start of each link.
- An empty list says that there is no result. The PC then keeps the last alignment, but it does not call it confirmed.
- Optional `revision` is a positive integer. It increases with each answer on a link, including an empty list.
  A correction can use the same pictures as an earlier answer. The PC uses the revision to ignore duplicate
  and older answers. A new connection starts a new sequence.
- Optional `trackingSD` is the total hand error in metres until a state for this revision updates it.
  The station fit stays in `sd`.
- Optional `surveySD` is the original hand error for this revision. Optional `placementSD` measures
  the current placement. Both use metres. The two errors can share a baseline. Do not calculate
  one from the total and the other.
- An answer from one station can restore device positions in a new room if the total error is below
  0.12 m. In the same room the PC accepts another rough placement only if the estimate does not increase.
  A placement error of 0.05 m or more prevents confirmation. The PC can request another station
  with `glance`. If `surveySD` is 0.05 m or more, the PC reports `remeasure`. A new measurement
  or a corrected answer can replace this estimate.
- If a station moved, `rollback: true` restores the last agreed placement once. This requires a numbered
  answer in the same room, an active placement and `trackingSD` of at least 0.05 m. The PC does not
  confirm this placement. A new measurement must replace it.

## Messages from the PC

| Type | Content |
|---|---|
| `clock` | `{"t":"clock","n":1,"pc":12.5}`. The headset answers at once with its own time |
| `layout` | The base stations as the PC knows them. See below |
| `s` | State of the PC, at each change: `{"t":"s","say":"aligned","near":0.008,"placement":0}` |
| `d` | Places of the controllers and trackers in the headset's world, only in the step `check` |
| `look` | The user asks for a look at the stations now: `{"t":"look"}` |

`placement` tells which list of the headset is in force: 0 is `stations`, 1 to 3 is one of `others`, and -1 means that
the PC does not know it yet. The PC learns it from a controller or tracker that the user wears during a step.

The optional headset state counter `sweep` advances once when a new measurement has enough pictures.
Opening, cancelling or resuming the guide does not advance it. After a failed check of this layout,
the PC reports `measuredAgain: true` when a new sweep measures at least two stations.
A new list, a new room, a new link or a successful answer clears the history.

Optional `checkingStations: true` means that the PC is still matching a completed sweep.
A positive `layout.listID` identifies this list on this link. The headset echoes it as `rejectedList`
in its state only if a completed measurement could not match this confirmed list. The PC ignores an old
ID. Optional `failedChecks: true` means that a complete measurement or two separate checks contradicted
the current confirmed list.
A `look` status alone gives no evidence of failure.

Optional `power: true` indicates that station power follows SteamVR. Optional `waking: true` means
the PC is currently waking the stations. Neither flag supplies a station count.

Optional `noLayout: true` withdraws the current station list, even while a guide hides the SteamVR status.
A disconnect or `no_steamvr` also ends confirmation of the list.

For `stationError` and `handError` the PC includes uncertainty in the station list.
For `handError` it also includes the head match, device tracking and any correction still in progress.
The PC can return these values in its state. The headset shows only the returned values. A PC that omits them hides
them in both apps. The alignment checks still use
`sd`, `trackingSD`, `surveySD` and `placementSD`.

The PC repeats the latest `revision` in its state. The headset accepts `aligned` only with the
revision of its current answer on this link. When the headset sends a small
correction of a confirmed answer, it keeps the status for at most 0.5 s until the PC replies. After a new
measurement or an empty list it removes the status immediately.

### Feedback export

After `ready`, the PC sends `{"t":"report","id":"0123456789abcdef","n":0}` on the authenticated
link when it collects logs for an export or for feedback with **Attach logs** on.
Use a new random 16-digit hexadecimal ID for each request.

Each response has `t: "report"`, the same `id` and the requested `n`. The first response gives
`app`, `model`, `system` and `language`. Increase `n` by one for each subsequent request. Allow one
request at a time on this connection. Each request permits one of these responses.

- `name`, `data`, `last`. Compress each file separately with gzip. Split the stream into chunks of at most
  8192 bytes. Encode each chunk in standard Base64. Repeat the name until `last: true`.
- `wait: true` during a measurement. Resume with the next chunk when the measurement ends.
- `done: true` ends the transfer. Set `partial: true` if a file was skipped.

Use only `log.txt`, `log.txt.old`, `crash-<process>.txt`, `exit-<process>.txt` (main, pose),
and `numbers/measure-<time>.txt` or `numbers/late-<time>.txt` (13 decimal digits, Unix milliseconds,
10 files of each kind). No duplicates. Limit each response to 16 KiB, each file to 2 MiB after
decompression and all files to 46 MiB. Allow at most 4096 responses in 120 seconds and 10 seconds
per response. Queue a chunk only when the normal queue is empty. Wait at least 10 ms after the next
request. On interruption, keep only complete, checked files. Do not resume on a new connection.
Older headsets can also send crash and exit files for the former `anchors` process. Readers still
accept these files so that the transfer can continue to the measurements.

### Look

The PC sends `look` when the user presses the button.
The headset starts a search at once, without its window, and reports it in `look` of its state. During a good
alignment the message does not end the confirmation. The rules for the cameras are the same as for each other
search: they stay closed while the display is off.

### Layout

```json
{"t":"layout","listID":1,"from":"steamvr","stations":[{"id":"…","kind":2,"channel":3,"p":[0,2.4,1],"q":[1,0,0,0]}]}
```

- `kind` is 1 for Base Station 1.0, 2 for Base Station 2.0, and 0 when it is not known.
- `channel` is 0 when it is not known.
- `from` is `steamvr` or `openhouse`.
- Optional `provisional: true` marks the raw list while OpenHouse locates the stations. Use it only in this
  session. Do not store it or reject a measurement because of it.
- The PC sends the layout at the start of each session, after a gap, and when readiness, relative poses or tilt
  change. A common translation or yaw needs no new message.

### Devices

```json
{"t":"d","at":803.4,"d":[{"n":3,"kind":"left","p":[0,1,0],"q":[1,0,0,0]}]}
```

`at` is the newest sample time on the headset clock. Each device can have its own `at` on the same
clock. Use the message time if the device time is absent. Hide each ring after 0.5 s without a fresh
sample and report the interruption. An empty array clears all rings and means that no device is tracked.
`kind` is `left`, `right`, `controller` or `tracker`.

## How long an alignment stays

The driver moves the devices as the desktop app has last said. The driver does not look at whether the app still runs.
This is intentional: the devices must not jump because the user closes a window.

| Event | Behaviour |
|---|---|
| The app ends normally | The last alignment stays until SteamVR ends |
| The app starts again | It takes over the alignment that is in force. A better one replaces it. A small difference is removed slowly, a large one at once |
| The app crashes | If a write is incomplete, the driver applies the last complete command to new poses until it receives another complete command or SteamVR ends |
| The headset system stops the headset app, because the user plays in another app | The PC follows the head that SteamVR shows. A sudden jump of that head is a recenter, and the alignment moves with it. If that head stands still or goes away for more than 1.5 seconds, the alignment is not certain, and the app says so |
| The headset gets a new world (sleep, start, or a jump) | The PC keeps the last alignment until it has a new one. The last alignment can still be correct. If recovery is necessary, look around first. Look at a station if prompted |
| The app does not run while the headset gets a new world | The last alignment stays. After the next start, the app corrects it if necessary |
| The world of the headset slips against the room while the user plays | SteamVR shows the same wrong head, so the PC cannot see it. The headset app takes a short look when a station comes into view. If the stations moved together, it sends new places in the same `room`. The PC removes a small difference slowly, a large one at once |
| The head poses jump, but the head does not | The headset app calculates the change of its world from the poses before and after the jump, and sends new places at once. Then it looks at a station to check them |
| The headset app runs while the headset gets a new world | It can match saved surroundings or check station views (`quiet`). A brief view of two stations does not guarantee a match |
| SteamVR starts again | There is no alignment. The app sends one when it knows the world of SteamVR |
| Another program aligns or moves the devices | The app removes its alignment at once |
