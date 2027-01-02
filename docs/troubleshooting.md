# Troubleshooting

[简体中文](troubleshooting.zh-CN.md) | [First use](first-use.md)

While the headset shows **Saving the measurement**, keep it on. For the first connection, stay in the headset app, compare the digits and permit the PC.
Before the sync, the points in the lower left corner of the PC window show the driver, the headset, the base stations
and the stream.
A check mark shows that an item is ready. To see the names, move the pointer to the points.

If two headsets have the same model, open **Settings** on each device.
Compare the four characters after the model name with the code in **Settings** on the PC.

| Problem | Action |
|---|---|
| You do not see the ring, the outline of a base station or the points of light on the walls. | Follow the instructions in the window to measure. If the guide does not start, open the headset app again. |
| The headset shows **Allow camera access**. | Select **Allow**. If you see **Open system settings** instead, select it. Give Overlap VR access to the camera in the system settings. |
| The headset loses tracking. | Switch on the lights. Look around slowly. The app continues automatically. If the problem continues, open the app again. |
| The headset does not find the next base station. | Look around the upper part of the room. When you see the base station, keep looking at it. Check for obstructions and reflections from windows. The base station can be off during measurement. |
| The ring stops at an object that is not a base station. | Continue to look for a base station. The ring releases the object automatically. If the object already has an outline, look at it for approximately one second. Select the cross beside its name to remove it. You can select **Undo** for 5 seconds. |
| The measurement continues after the last base station. | Follow the instructions for another angle or position. Make sure that you have room before you move. If the guide asks for a base station again, look at it. If **Finish** is there, you can also select it. |
| The headset shows **Measurement not finished**. | You left the measurement or took the headset off. If you see **Resume**, select it to continue. If not, measure again. |
| The headset shows **Measurement not saved**. | Keep the headset on. Select **Finish**. Connect the PC and stream to SteamVR, then look at a base station. |
| The headset shows **New measurement not saved**. | The previous measurement is in use. If you moved a base station, measure again. |
| An app must be updated. | Update the app that the message names. If there is no **Update** button, [install the new version](first-use.md#installation). You can measure the base stations before the update. |
| The PC shows **No base stations detected** or **Only one base station detected**. | SteamVR does not find enough base stations. Make sure that they and the controllers or trackers that you use are on and have a clear view of each other. A sync needs at least two base stations. You can still measure with the headset. |
| A base station in **Devices** shows **No response**. | The PC cannot reach it with Bluetooth. Make sure that it has power and is not too far from the PC. Then select its switch. If there is still no response, restart the PC. |
| The PC shows **Headset app not connected**. | The headset is streaming, but the PC gets no data from the headset app. Open Overlap on the headset and keep its window open. If you close the window, the headset app ends. Saved measurements stay. If it still does not connect, check the network as in the next row. |
| The PC cannot find the headset. | Use the same local network for the headset and the PC. Guest Wi-Fi or a VPN can block the connection. If the PC still finds nothing, open **Settings** in the headset app and read the line **Address**. On the PC, select **Enter address** on the page **Connect headset**. If the headset does not respond at that address after three attempts, the PC searches automatically again. |
| You refused a connection. | Keep the headset app in view. On the PC, select **Request again**. If both numbers match, select **Allow** on the headset. |
| SteamVR does not load the driver after a restart, or Overlap keeps asking you to restart SteamVR. | In **Settings** on the PC, look at **SteamVR driver**. If the text below it is **Not installed**, select **Install**. If it is **Turned off**, quit SteamVR and select **Turn on**. Use the same Windows account for SteamVR and Overlap. |
| The PC app says **Another program is using the file**. | Wait a moment, then select **Install driver** again. After an update, the app first tries again automatically for approximately 30 seconds. If the message stays, restart the PC and try again. |
| SteamVR runs as administrator, and there is no Overlap card. | Restart SteamVR one time. The card usually appears. If the text at the bottom of **Devices** tells you to start SteamVR as usual, quit SteamVR. Then open it again, not as administrator. The sync also works without the card. Overlap does not have to run as administrator. |
| There is no sync after SteamVR crashes or restarts. | Stream to SteamVR again. The sync usually comes back automatically. The saved measurement stays. Look at a base station only if the app asks for it. |
| The PC shows **SteamVR ended unexpectedly**. | After that, SteamVR turns off its add-ons. Quit SteamVR, select **Turn on driver** and start SteamVR again. If the driver of the headset, for example PICO Connect, is also off, this turns it on too. You can turn on the other add-ons in the SteamVR settings: **Startup / Shutdown**, **Manage Add-ons**. If the message comes back, send feedback with the logs. |
| The PC shows **PICO Connect is turned off** or **Headset driver off**. | SteamVR did not load the driver of the headset, so it cannot find the headset. Follow the steps on the page, then start SteamVR again. |
| In the desktop view of SteamVR, the controller cannot click the Overlap window. | Overlap runs as administrator, so Windows blocks the clicks from SteamVR. While its window is in front, other windows can also ignore the clicks. Exit Overlap from the system tray. Then open it as usual, not as administrator. The Overlap card in the SteamVR dashboard is not affected. |
| The uninstaller asks for administrator rights. | Overlap is in a folder that needs these rights. Nothing has been removed yet. Open the folder in the message, right-click Uninstall.exe and run it as administrator. |
| The PC app shows **Cannot read the settings**. | Select **Open folder** and find `state.json`. Close the programs that use it. If a cloud service syncs the folder, wait until the file is downloaded. Make sure that your Windows account can read the file. The app then continues by itself. Do not delete the file, or you lose the settings and pairings. |
| The PC app says **Driver files are missing**. | Run the installer again. If the message comes back, look at the quarantine of your security software. Restore the files of Overlap, then install again. |
| The settings show **Updates need the installer**. | Overlap is in a folder that needs administrator rights, so the app cannot update itself. Select **Download**. Quit SteamVR and Overlap. Run the installer as administrator and keep the folder that it shows. With the same Windows account, settings and pairings stay. Then open Overlap as usual, not as administrator. To get updates in the app, move Overlap to the default folder. The next row tells you how. |
| You want to move Overlap to the default folder. | Quit SteamVR, then uninstall Overlap. Run the installer with the same Windows account, not as administrator, and use the default folder. Settings, pairings and measurements stay. Then select **Install driver**. If **Start with Windows** was on, turn it on again. |
| SteamVR is still running in the background. | Make sure that no app uses SteamVR. Then select **End SteamVR**. Start SteamVR again. |
| The PC shows **Conflict detected**. | Use only one calibration program. After you select **Turn off that software**, keep Overlap open and restart SteamVR. |
| A controller is far from its real position, for example on the opposite side of the room. | Hold the controller. Look at a base station and move sideways. The app compares the motion of the controller with the motion of your head. If the PC shows **Far off**, select it once and follow the instructions. To cancel this, select **Undo change**. For a small error, select **Calibrate**. |
| The floor is too high or too low. | Stream to SteamVR again. If the floor is still wrong, set it again in the boundary settings of the headset. Then stream to SteamVR again. Some streaming apps have a floor or recenter setting of their own. Check it too. |
| The app shows **Checking base stations**. | This usually takes 10 to 20 seconds. If the app asks you to look at the base stations, look at each one in turn. If it says that only some of them are detected, make sure that the others are on. |
| The app shows **Locating base stations**. | The sync continues when the positions of the base stations are stable. With OpenHouse, hold all controllers in use at waist height. If you use only trackers, hold one of them there. If this takes too long, make sure that each base station is on and has a clear view. |
| The app shows **Base stations do not match**. | During a measurement, look from another angle as instructed. If the app asks for a new measurement, measure once more. If the message comes back, follow the instructions on the PC. |
| One base station shows **Mismatch**. | The sync continues with the other base stations. Devices near this one can be off. If you moved it, measure again. |
| The app shows **Restoring positions**. | Look around first, then look at a base station when the app asks for it. If the positions do not return, measure again in the headset app. If you are still in SteamVR, stop the SteamVR stream first. |
| The app shows **Low accuracy**. | If the app asks for another base station, look at the one with a ring in the picture, or at another one. The same station again does not help. If the app says that you can keep playing, measure again only if positions are off. |
| The app shows **Accuracy too low**. | SteamVR is connected, but the measurement is not accurate enough to place the devices. Measure again. During the measurement, move at least one step sideways. If the message comes back after that, send feedback. |
| The app shows **Using previous positions**. | The app checks the positions when the headset sends them again. If this takes long, open the headset app and check the connection to the PC. If it asks for background activity, allow it. |
| The app shows **Head motion does not match**. | Make sure that SteamVR is connected to this headset. If the message stays, stream to SteamVR again. |

If you select **Check positions** on the headset, each circle shows where SteamVR has a device. Move the device. Make sure that the circle stays on it. The circle disappears if SteamVR sends no new position for half a second.

## How to report a problem

If you cannot install or open the app, or if you have a suggestion, [open an issue](https://github.com/k1ssaten/overlap-vr/issues/new/choose).
Issues and attachments are public. For a problem during use:

1. On the PC, select **Settings** > **Feedback**. To attach the logs of the headset, first end the measurement,
   open the headset app and make sure that it is connected to the PC.
2. Write what happened, and when. Use up to 2000 characters. You can add up to three screenshots.
3. The logs contain measurements and positions in the room. To send no logs, turn off **Attach logs**.
   Read the [data and privacy information](privacy.md).
4. Select **Send**. Write down the feedback number. To add something or to delete the report, tell us this number.

If the headset is offline when the PC collects the logs, the PC gets no files from it.
If the app cannot send the report, your text stays. If no number came back, try again without changes.
The app sends the same files. The limit for the day resets at 00:00 UTC.

To keep a copy of the logs, or if the app still cannot send them, select **Export** next to **Export logs**.
You do not have to write anything. The ZIP file is in **Downloads**. The app does not send it. It contains the
positions of the base stations and the headset in your room. Think about who can see it before you share it.
