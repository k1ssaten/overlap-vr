# Data and privacy

[简体中文](privacy.zh-CN.md) | [First use](first-use.md)

**Camera images stay on the headset.** Overlap uses the cameras to find base stations.
The app can keep small crops around stations until it saves a matching room.
After wake-up, the app can search again in the background.
During play, it can use the cameras for short checks and correct the alignment.
The app keeps the cameras closed while the display is off.

**The direction of your eyes stays on the headset.** When you start a measurement, the headset asks one time for access to
eye tracking. You can refuse. The app then uses the direction of your head, and all other functions stay the same.
The app reads the direction of your eyes only during a measurement. It uses this direction to find the base station that
you want to measure. The direction also shows if you look at the instructions, or at the name of a base station that you
want to remove.
The app does not save this direction. It does not send it to the PC or write it to the logs or the feedback.
The logs contain only the status of eye tracking and the number of readings.
To change your decision, change the permissions of Overlap VR in the system settings of the headset.

## Bluetooth on the PC

The app can scan for base stations and connect to them through Bluetooth in these cases.

- With **Auto base station power** on, the app can scan when SteamVR starts or stops. If SteamVR is already running,
  the app can also scan when you start Overlap or turn on this setting. The setting is off by default.
- You open the **Devices** page. The app reads the power state of the base stations one time. If SteamVR is closed, the
  app reads it again approximately every 30 seconds while the page is open and the window is in front.
- You turn base stations on or off on the **Devices** page, or in the menu of the icon in the
  Windows system tray. The app does not use Bluetooth to show this menu.

At all other times, the app only checks if the PC has a Bluetooth adapter.

The PC saves the base stations that SteamVR has located in the room in `state.json`: the serial number, the generation,
the channel, the number, and if the app has turned it off. It saves this list also when the switch is off. The app
needs the list to wake sleeping stations before SteamVR can locate them again, and to keep away from the base
stations of other people.

Each time it reads or changes the power state, the app scans briefly for nearby Bluetooth Low Energy devices.
It compares their names with the list and connects only if the match is unique.
For a 1.0 station, the app compares the last four digits and sends the full station ID with the command.
The app does not save Bluetooth addresses or include the list in feedback.

## Data on the local network

Use a trusted network. The apps encrypt the data on the link. They exchange names and IDs without encryption
during discovery and connection. The pairing key does not go over the network.

You give permission on the headset only. The PC and the headset show the same six digits during the first connection.
If other persons use the network, compare the digits before you select **Allow**.

The PC sends the base station list, including serial numbers and positions, and the alignment status.
During a position check, it also sends controller and tracker positions.
The headset sends head positions and directions, base station measurements, status and diagnostic messages.

## Update checks

Each app checks `github.com/k1ssaten/overlap-vr` at startup. While it runs, it checks again about every 6 hours, and
also when you open its window more than 30 minutes after the last check. After a failure it tries again after 5, 15 and
then 60 minutes. Both apps also check when you select **Check now**, even with the automatic check off.
Turn off **Check for updates** separately in each app to stop its automatic requests.
The headset waits during measurements, while a guide is open and while another app covers its window.
The PC can compare the connected headset version with a version hint locally. It does not
download or forward the headset update.

GitHub and its download servers receive the public IP address, time, requested file name and
client name (`mygo-updater` on the PC or `headset-updater` on the headset). A separate HTTPS
server or download mirror receives this information for requests to it. A resumed download
also sends the byte offset.
The apps send no pairing data, device IDs, positions, keys or logs in these requests.

Only a user action starts a download. The headset keeps the download in its private cache
for retries. It checks the size, the hash and the signature of the APK there. Android can ask
for permission to install unknown apps and asks you to confirm the update. Exported logs
exclude the APK and the download cache.

## Stored data

- **Headset.** The private file `memory.json` contains the app ID, PC names and pairing data. It also shows if the app has asked for eye tracking. It can also contain a camera correction for the current system version.
- **Surroundings.** During a measurement the app remembers points around each base station and on walls
  and furniture in other directions, such as corners: their places and a short numeric description of
  each. It also saves where the measurement lies in the room map of the headset system. The private
  file `room.bin` keeps both, so that the app can restore the positions after the next start. When a
  base station confirms the positions later, the app can add points from directions that were missing.
  A new measurement replaces the file only after the app saves a complete sweep. The app sends none of
  these points.
- **Pending measurement.** While the app waits for a match with SteamVR, the headset can
  keep one pending measurement in its private file `pending.bin`, outside Android backups. This includes
  small crops around possible base stations from both cameras, head poses, lens corrections, detections
  and points in the surroundings. The crops can show nearby objects. The app does not save full frames,
  send the crops to the PC or include them in feedback. It deletes this file after it saves the matched
  room or replaces it when it saves a new complete sweep. If you exit before the new sweep is
  complete, the previous measurement stays on the headset. A system change can make the file unusable.
- **Spatial anchor.** After a measurement, the app can ask PICO to store one spatial anchor.
  The app keeps its ID in private storage and requests removal before it creates a replacement.
  After wake-up, the app checks the anchor for up to three minutes. It logs the result, timing,
  map match and differences in position and angle. It does not use the anchor to move devices.
- **Measurements.** The headset keeps up to 10 measurements (`measure-*.txt`) and 10 final corrections
  after the cameras close (`late-*.txt`) in external storage under `files/numbers`.
  They can contain app and system versions, head motion, times, base station outlines and image coordinates.
  They also include lens parameters, relative station positions and the calculated result.
- **Headset logs.** The app saves `log.txt` and one previous log in `files/logs` (about 1 MB each).
  The main app, head tracking and spatial anchor processes can each save an exception stack.
  Each can also save a system trace for a native crash or an app that does not respond. You can copy these files over USB.
- **PC.** The app uses `%LOCALAPPDATA%\Overlap VR`. The file `state.json` contains the PC ID, settings,
  headset names and addresses, the name of the last headset driver, pairing data, room IDs and tracking history. For each headset, it can store
  base station heights, distances between stations and hashes of their serial numbers.
  To check a floor change later, it can also store the change in centimetres and the SteamVR session ID.
  With these hashes it also stores the number that the headset showed beside each station,
  and the body part of each tracker.
  Headsets of the same model can share calibration offsets for the same streaming app.
  The language and the window state are in `%APPDATA%\Overlap VR`. Pairing data, settings and logs stay after
  you remove the app. To delete them, remove the app, then delete the two folders.
- **PC logs.** The files `log.txt` and `log.txt.old` can contain room coordinates. The app uses station
  numbers in the alignment log. The app saves a crash in `crash.txt` and keeps the last crash in
  `crash.txt.old` after a restart. These local files can contain paths.

## Feedback

Only **Send** on the page **Feedback** of the PC app sends a report. The PC uses HTTPS to send it to
`feedback.kissa.cc`. It sends the app name and your description.
A random code for this draft prevents duplicate reports on a retry. It does not identify a person or device.
The draft stays in memory when you leave the page. The app clears it after success or when you exit the app.
To clear it earlier, delete the text and remove each screenshot.

The logs are attached by default. To send none, turn off **Attach logs**. Only a paired PC can request headset files
over the encrypted link. If the headset is offline when the PC collects the logs, the PC gets no files from it.
If you retry without changes, the app sends the same files. If the headset was connected after the PC app
started, the report still contains the details about the headset in this list.
The ZIP file can contain these items.

- Filtered logs, crash records, page and button codes, update results and measurements.
  Measurements can include head motion and positions in the room.
- App and system versions, interface languages, headset model, graphics card and driver status.
  Also the time of the last contact with the headset, and if it was awake then.
- Recent SteamVR sessions, the streaming app, OpenHouse status, station counts and generations,
  if SteamVR and Overlap ran as administrator, and a summary of problems.
  From the SteamVR server log, the PC selects only the times and categories of events,
  the names of add-ons and the names of the SteamVR interfaces that an add-on changes.
- If SteamVR crashed in the last 7 days: the time, the program, the error code, the name of the file that failed and
  the position in it, and the names of the loaded drivers. The app reads this from the crash record that Windows keeps.
  It does not attach the record, its memory content or paths.

The filter removes user and PC names, IP addresses, serial numbers and pairing keys.
It excludes camera images, room features, settings files and the full SteamVR log.
The PC also keeps the last observed app version in `last-version.txt` to detect a change.

You can attach up to three screenshots separately. The app sends them even if **Attach logs** is off.
It converts the images to PNG without the original file names or metadata.
Check your text and the visible contents of each image for private information.

Cloudflare receives your IP address with the request. The service uses a daily hash to limit uploads.
It does not save the address. The project stores the report in private Cloudflare R2 storage.
Cloudflare D1 holds the index, including the number, time, status and diagnostic group fields.
Only authorized project maintainers can read reports. The number alone gives no access.

Access ends after 90 days. The service automatically deletes expired reports and index entries.
Storage cleanup can take another day. Cloudflare can retain index backups for up to 30 more days.
For earlier deletion, send new feedback with **Attach logs** off. Ask us to delete the report and give its number.

**Export logs** saves the same logs as a ZIP file in **Downloads**. You can use it at any time, on the page
**Feedback** of the PC app. The file does not contain your text or screenshots, and the app does not send it.
If you attach it to an issue on GitHub, everybody can download it. Delete the local copy yourself.

## Remove access or delete records

1. On the headset, open **Settings**. Under **Allowed PCs**, select **Remove** for the PC and confirm.
   This ends the connection. The PC needs permission to connect again.
2. On the PC, open **Settings**. Find the headset by its four-character code. Select **Remove**, and then **Confirm removal**.
   This removes the pairing, room ID, tracking history and floor data for that headset.
   The PC keeps the [list of base stations](#bluetooth-on-the-pc), the body part of each tracker, the shared
   offsets, the logs and the current driver alignment. To delete the list too, reset the PC app as described below.

To remove the app's headset records, clear the app data for Overlap VR in the headset system settings.
This deletes the stored anchor ID. Removal of the anchor from PICO storage is not confirmed by this step.

To reset the PC app, exit SteamVR. Exit Overlap from the system tray.
In the folder above, delete `state.json`. This clears the settings, the pairings and the list of base stations.
Windows controls automatic startup at sign-in. To stop it, turn off **Start with Windows** before you exit the app.
Check for temporary files (`state-*.new`) and backups (`state.json.broken` and `state.json.broken-*`).
Delete these copies, the two log files and the crash files if you also want to remove their contents.
Keep the `steamvr` subfolder. It contains the driver.
