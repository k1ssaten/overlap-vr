# How to read a feedback report

Use `summary.json` first. In schema 2, `system.txt` uses the same names for the three time ranges.

| Field | Time range |
|---|---|
| `atExport` | The PC state when collection started. SteamVR can already be closed. |
| `thisPCRun` | What the PC app has seen since it started. A restart clears this history. |
| `lastSession` | The last SteamVR observation in the available logs. A null value means no record. |

For the fault itself, compare the event times in `sessions.json` and the logs.
The PC samples changes about every three seconds. A stop event gives the last sample **before** the stop.
Its time is when the app detected the stop. `pc_exit` means the PC app exited. It does not prove SteamVR stopped.
The summary converts event times to UTC. Each new headset timestamp includes the UTC offset.
For older entries without an offset, the PC uses its own local time zone. Clock errors can affect the order.

`headsetLogCounts` counts measurement starts, accepted measurements and accepted room recoveries
in the headset logs only. A transition to `aligned` on the PC does not increment these counts.
The value is null if there are no readable headset log entries.

## Driver and stations

- `driverActive` means the PC has a live connection to the driver. `driverConfig` describes registration
  and settings. An enabled driver can still be inactive.
- `disabled_in_steamvr` means the enable switch is off. `blocked_by_safe_mode` is the SteamVR block flag.
  `not_installed` means the scan found no registration for this driver. `other_installation` means
  another copy takes priority. `incomplete_or_wrong_version` means the installed files failed the version check.
  A failed scan gives `unknown`. The report does not contain settings files or registration paths.
- `driverRestartRequired` means the app recommends a SteamVR restart. Check `steamVRRunning`
  and `steamvr.txt` for more evidence. A restart recommendation alone does not identify a cause.
- `steamVRElevated` means the SteamVR server runs as administrator. `unreadable` means Windows did not let the app look,
  so the server has more rights than the app or another account. `appElevated` is the same for the PC app.
  Older logs give `unknown`.
- `OpenHouseActive` means OpenHouse supplied a layout. `OpenHouseLayoutReady` means that layout was ready.
  Older logs use `house` and `settled`. This does not identify the selected layout source.
- `stationsInLayout` counts stations in the selected layout. `stationsV1` and `stationsV2` count the
  two known generations (`gen1` and `gen2` in older logs). The generation can be unknown.

## Events

| Log entry | Meaning |
|---|---|
| `shown page=pc.…`, previously `page pc.…` or `panel pc.…` | The app selected a page on the PC or SteamVR panel. A line with `hs.` refers to the headset. |
| `pc.no_head` and `pc.stream_lost` | `pc.no_head` means the PC is waiting for fresh head poses. `pc.stream_lost` means tracking is now absent after this SteamVR session received poses or acquired an alignment. |
| `pc.conflict` | `driver_category` identifies the conflicting driver family. Unknown names appear as `other`. |
| `fault pc.card_refused.…` | The app did not join SteamVR, so there is no card. Once for each SteamVR. `access_denied` means SteamVR has more rights than the app. `several_servers`, `no_server` and `unknown_servers` describe the process list. |
| `the panel is in SteamVR` | The card is there. `through_part=true` means SteamVR has more rights than the app, and a second Overlap process with the rights of SteamVR carries the card. |
| `the first picture of the panel comes late` | The graphics card did not copy the first picture in 100 ms, or could not tell. SteamVR gets the texture all the same. The card can be empty for a moment after it opens. |
| `the panel takes its pictures from memory` | The graphics card gave the app no device or texture. `error` has the code, for example `0x8007000e` when all of its memory is in use. The card stays, and its picture changes rarely. The next opening tries the usual way again. |
| `the panel is not drawn` | Neither way worked. The card stays in SteamVR without a picture until its next opening. |
| `SteamVR's list of programs` | The app has looked at its entry in the closed SteamVR. `wanted` is what the app needs, `on` is what is there now. An entry that the user has switched off in SteamVR stays off. |
| `relook` | The headset checks the stations again to restore or verify the previous positions. |
| `second` or `pc.second` | The first position is provisional. The app waits for another station. |
| Positive floor difference | The SteamVR floor is higher than the stated reference. A negative value means lower. |
| `station_id`, previously `station` | Position in the saved power list for that operation. It is not a serial number or a count. Station 2 can be asleep while SteamVR sees one station. |
| `power_command_sent` | The app completed the Bluetooth write. A device already in the requested state needs no write. |
| `state_is_assumed`, previously `estimated` | The app inferred the state without confirmation from the motor. |
| `requested_state_confirmed` | The power read-back matched the request. In older logs, `ok` applied only to the step on that line. |
| `since_command_ms` | Milliseconds from the command write to the read-back result. If the app sent no command, there is no read-back entry. |
