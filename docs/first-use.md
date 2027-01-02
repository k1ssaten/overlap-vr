# First use of Overlap VR

[简体中文](first-use.zh-CN.md) | [Troubleshooting](troubleshooting.md) | [Data and privacy](privacy.md)

**Measure at least two base stations on the headset. Return to the main window before you stream to SteamVR.** The PC can stay off during the measurement. For the first connection, compare the six digits on both devices in the headset, then select **Allow**. The headset does not need root access.

You need a PICO Space Pro, a Windows PC, two or more base stations and a SteamVR controller or tracker.
Connect the headset and the PC to the same trusted local network.

## Installation

Get the two files from the [download page](https://github.com/k1ssaten/overlap-vr/releases/latest). Install one on the headset and one on the PC.

**PC:** Exit SteamVR and run `Overlap-VR-…-setup.exe`. The installer has no digital signature. If Windows shows a warning, select **More info** and **Run anyway**.

**Headset:**

1. On the headset, open **Settings** > **General** > **About**. Select the software version again and again until **Developer** appears. Open it and turn on USB debugging.
2. On the PC, download [platform-tools](https://developer.android.com/tools/releases/platform-tools) and extract it. Put the APK in the same folder.
3. Connect the headset to the PC with a cable. Allow USB debugging in the headset.
4. Type `cmd` in the address bar of this folder and press Enter. Run `adb install -r` with the name of the APK. `Success` means that the app is installed.

## Measure the base stations

1. Turn on the lights in the room. Open Overlap on the headset. Select **Start measuring**. If the headset asks, give the app access to the cameras. The images stay on the headset. The headset also asks one time for access to eye tracking. You can refuse and still measure. Read the [data and privacy information](privacy.md).
2. A ring of light points looks for base stations by itself. Look at a base station. When the ring is around it, the ring turns blue and draws the outline. Keep looking until the outline is complete. Points of light on the walls show the directions that you have not seen. The base station can be off during measurement.
3. Then the ring changes into a ring of ticks. Look at the base station and move your body sideways. You can stay seated. All ticks are lit after about 60 cm in the first measurement, and after about 30 cm in later ones. If you only turn your head, the ticks do not light up.
4. After the check mark, find the next base station. Measure at least two. When **Finish** appears, you can select it, or look at another base station. While the app shows **Checking**, keep looking at the base station. While it shows **Saving the measurement**, keep the headset on.
5. If the app took a different object for a base station, look at it for approximately one second. Select the cross beside its name to remove it. You can select **Undo** for 5 seconds.
6. If the app asks for background activity, select **Allow background activity**. Allow the change in the system dialog. Otherwise the sync can stop about 30 seconds after you change apps.

## Connect to the PC

1. Install SteamVR on the PC. Start it once. Open Overlap. If the driver is missing, select **Install driver**. If the app asks for a restart, restart SteamVR. Later versions of Overlap update the driver automatically.
2. When the connection request appears on the headset, make sure that the PC shows the same six digits. Select **Allow**. The PC receives the positions of your head and the base stations.
3. Stream to SteamVR. The sync starts automatically. If the app asks for it, look at any base station. Keep the Overlap window open on the headset while you stream. If you close it, the headset app ends and the sync stops. When you open the app again, it connects automatically and keeps the saved measurement.
4. If the PC shows **Move sideways**, hold a controller or wear a tracker. Look at any base station and move to the left and to the right. Each ring shows a possible position of the controller or tracker.

When the PC shows **Synced** or says that you can keep playing, move the controller or tracker. Make sure that the device in SteamVR is at the position of the actual device.

Select **Settings** in the PC window or on the Overlap VR card in the SteamVR dashboard. The room view dims. To return on the PC, select the cross or click the room view. On the card, select **Done**. **Appearance** (PC only) and **Language** follow the system until you choose another one: the screen sign is for the system. In **Settings** on the PC, **Check now** looks for a newer version at once.

Select **Devices** to see the base stations, controllers and trackers: the tracking state, the battery level and the serial number. Select a device to put a ring around it in the room view. You can also select a device directly in the room view, in the PC window or on the card in SteamVR, to open its page. If you have set the body part of a tracker in SteamVR, the app uses it. If not, wear the trackers after the sync, stand upright and walk a few steps forward. The app then tries to find the waist and the feet. This can take more than 10 seconds. In a small space, you can step on the spot: hold a controller in each hand and let your arms hang at your sides. The app cannot find the waist and the feet while you sit or stand still. You can also select a tracker and choose the body part. The body part changes only the name in this app. It does not change the role in SteamVR. You can also turn off a wireless controller or tracker that has its own receiver and supports it. Select **Turn off**, then select it again to confirm. This can take 10 seconds for each device. To turn a device on again, press its button. For other devices the button does not appear. If you have OpenHouse, this needs a 1.x release from 1.0.5.

To turn the base stations on and off with SteamVR, turn on **Auto base station power** in **Settings** on the PC. When SteamVR starts, the PC wakes the base stations in your room through Bluetooth. After SteamVR ends, the PC puts them to sleep. If SteamVR ran for less than 10 minutes, the PC waits approximately 5 minutes first. Then a restart of SteamVR does not switch the base stations off and on. The PC must have Bluetooth, and this app must run. Before the first use, turn on the base stations manually. If a base station is too far from the PC, the connection can fail.

You can turn the base stations on and off at any time in **Devices** on the PC. You do not need the headset or the switch above for that. The switch next to **Base stations** controls all the base stations. To turn a base station off, select the switch again to confirm. Turning a base station off while SteamVR is running can affect tracking. It will not turn on automatically until SteamVR starts again. You can operate only the base stations that SteamVR has located in this room. Some base stations have no switch. This includes some that show **Unknown**. If the switch is in the middle, select the right half to turn the base station on or the left half to turn it off. On the card in SteamVR, select a base station in **Devices** to turn it on or off.

You can also do this without SteamVR and without the window. Right-click the Overlap icon in the Windows system tray. Then select **Turn on all base stations** or **Turn off all base stations**. While SteamVR runs, the window opens first when you turn them off. Select the switch again to confirm. If an operation fails, the window opens and shows the reason. In **Settings**, turn on **Start with Windows** to start Overlap at sign-in. Turn on **Keep running when closed** to keep it in the tray when you close the window.

The key below the room view on the PC identifies the position sources. Click the view or press Tab to select it.
Use the arrow keys to rotate the view. Use `+` and `-` to zoom. Press Home to reset the view.

When you open the app again, look around first. The app recognizes only directions that it has seen before. If it asks you to look at a base station, do so. The app can then remember directions you just looked at. If the positions do not return, measure again in the headset app. If you are still in SteamVR, stop the SteamVR stream first.

After you add or move a base station, measure again. **Measure again** starts from the beginning. If you leave before two stations are complete, the last measurement stays, and you can usually select **Resume** for three minutes. When **Finish** appears, you can still continue with the other stations.

If you take the headset off during a measurement and the display stays off for more than approximately 2.5 seconds, the measurement ends. When you put the headset on again, the app window comes back. Follow the instructions in the window. After a shorter time, the guide continues.

By default, the PC app starts with SteamVR. If the window does not open, use the Overlap icon in the Windows system tray.
