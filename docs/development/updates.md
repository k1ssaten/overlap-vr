# PC and headset updates

Both apps update from the same [public release](https://github.com/k1ssaten/overlap-vr/releases).
The headset app can update itself without a PC connection or a pairing.

The apps check at startup, about every 6 hours while they run, and when a window opens more than 30 minutes after the
last check. **Check now** in **Settings** checks at once. For automatic checks, the headset waits until its window has
focus and the guide and measurement have stopped. An automatic check does not start a
download. Select **Update** to download. The PC app restarts in the window or in the tray.
On the headset, allow installation from this app if Android asks. Confirm the update in
the system window.

## Prepare a release

The repository does not contain the official signing keys. For your own release, set `updates.publicKey`
in `apps/desktop/mygo.json` to the contents of your `mygo-update.pub` file. Set `updates.github`
to your public repository (`OWNER/REPO`). Set `releasesPage` in `apps/desktop/updates.go` to the
corresponding `https://github.com/OWNER/REPO/releases` URL. In `tools/release`, set `SIGNER` to the
SHA-256 digest of your Android signing certificate in lowercase hexadecimal without separators.

For subsequent releases, keep the PC identifier, MyGo update public key, Android application ID and
Android signing certificate unchanged. Back up the signing keys in a restricted location outside
the checkout. Do not include private keys in logs, releases or source control.

1. Set the same version in `apps/desktop/mygo.json` and `apps/spatial/app/build.gradle.kts`.
   Increase the Android `versionCode`. Use a version such as `1.0.1` and a tag such as `v1.0.1`.
   Set the same version in `apps/news.json`. Write one to four short, plain-text sentences
   in each of `zh`, `zh-Hant`, `en`, `ja` and `ko`. Write them without a full stop: they stand as a list. Use the same number of entries in each list.
   An entry can have up to 72 characters in English and 40 in the other languages, so that four of them fit in the
   smallest window. Omit links, markup, line breaks and control characters.
2. Set `JAVA_HOME` to JDK 17 and `ANDROID_HOME` to the Android SDK with Platform 36 and Build Tools 36.0.0.
   Set `OVERLAP_KEYSTORE` to the path of your Android signing keystore. The key alias and both passwords
   must match the `own` signing configuration in [build.gradle.kts](../../apps/spatial/app/build.gradle.kts).
   Run `./gradlew :app:assembleHeadsetRelease` in `apps/spatial` once to cache Gradle and the release dependencies.
   Set `OVERLAP_COMPILED` to the [SM8850 model folder](headsets.md#networks-that-are-compiled-for-one-chip).
   The repository does not include these compiled models or their `compiled.json` file.
3. Install NSIS and [stage the Windows driver](README.md#build-the-pc-app-and-driver) in
   `apps/desktop/resources/driver`. Commit the release changes. Run the commands below from the checkout root.

## Build the Windows update

Set `MYGO_KEY_FILE` to the path of the `mygo-update.key` file that matches `updates.publicKey`.
Keep shell tracing off.

```sh
MYGO_UPDATER_PRIVATE_KEY="$(cat "$MYGO_KEY_FILE")" python3 tools/desktop-update --dry-run
```

A local builder can stage the driver instead. Add `--builder "$BUILDER"` to the command.
The builder receives the checkout path. It must pass the signing environment to MyGo
and build `windows/amd64` without `-upload`.

The dry run creates the installer and signed archive in `apps/desktop/build/windows-amd64`.
The dry run uploads nothing.

Test the installer. Keep the same build directory for assembly and publication. The
`windows.zip` input must contain the installer from that build and `build/release.json`
with its name, SHA-256 digest, version and checkout commit. The release tool rejects an
installer from another build.

On a clean Windows runner, set `RUNNER_TEMP` to the absolute path of a fresh directory.
Set `GITHUB_SHA` to the full commit ID of `HEAD`, as in the [build workflow](../../.github/workflows/standalone.yml).
Run these steps after the signed build. Keep the ZIP local.

```powershell
./apps/desktop/test/windows.ps1
python .github/tests/installer.py
Push-Location apps/desktop
python -m zipfile -c ../../windows.zip build
Pop-Location
```

## Assemble both apps

```sh
python3 tools/release windows.zip release
```

The output directory must be new. The tool needs both the models in the checkout and the compiled models in
`OVERLAP_COMPILED`. You can also pass the folder with `--compiled FOLDER`.
The tool reads `updates.github` from
`apps/desktop/mygo.json` and passes it to Gradle as `overlap.updateRepo`. For a separate
headset build, use `-Poverlap.updateRepo=k1ssaten/overlap-vr`. A build without that property
has no updater or installation permission. The emulator flavor always omits the updater.

The tool checks the APK signature, application ID, version and packaged models. It runs
`tools/headset-update` to prepare one signed APK for manual installation and app
updates. To inspect its manifest without writing files, run the following command.

```sh
python3 tools/headset-update "$APK" --dry-run
```

The release directory contains these files.

- `Overlap-VR-<version>-setup.exe` and `Overlap-VR-<version>-headset.apk`
- `SHA256.txt` with the digests of these two installers
- `overlap-vr-<version>-windows-amd64.tar.gz`
- `windows-amd64.json` and `headset.json`

## Publish and verify

Install the GitHub CLI (`gh`). Sign in with write access to the repository in `updates.github`.

```sh
python3 tools/desktop-update --publish release
```

This command checks the assembled files and creates a GitHub draft. Check the tag,
release notes and assets. Publish the complete release as **Latest** with **Pre-release**
off. Download both manifests without signing in. Compare the downloads with the files
that you tested. Keep the versioned download URLs available.

## How the apps check a download

The PC manifest contains a `headsetVersion` hint and a `driverSHA256` hint. MyGo verifies
the signed PC archive before installation. The new app compares the packaged
driver and its manifest with the registered files.
The app does this at each start, also after an upgrade with the installer, and replaces an older
driver of its own. A driver that is turned off in SteamVR gets the new files and stays off.

The headset manifest uses `formatVersion` 1. It gives the APK file
name, version name, version code, byte count, SHA-256 digest and up to five additional
HTTPS URLs. The app uses a 12-second connection timeout and a 25-second read timeout.
It keeps partial files in the private cache. A matching byte range continues the download.
A full response replaces the partial file.

The manifests have no separate signature. Both include the five lists in `news`. The apps
show only valid plain text in the selected language, with English as a fallback. A missing
or invalid translation does not prevent an update.

The size and digest detect a damaged transfer.
Before the headset app creates an installation session, it compares the package name and
current signing certificates with the installed app. It also checks both version fields
against the manifest. The version code must increase. Android verifies the APK signature
during installation.

## Withdraw a release

Set the last good complete release to **Latest** if one exists.
Withdraw the affected release and check both manifests without signing in. Restart the apps
to clear cached offers. Withdrawal cannot recall a downloaded package or undo an
installation. Publish a signed fix with a higher version and a higher Android version
code for users who have already installed the affected release.

## Verify on the headset

1. Use two signed builds with the same package, certificate and update settings. On the older
   build, pair, measure and change a setting. Confirm that checks stop when disabled.
2. Verify that checks and downloads wait during a measurement or while the guide is active.
   Checks also wait for window focus. A download can continue behind a stream.
   Interrupt a download. Resume it, first on the original host and then with a mirror.
3. Deny the installation permission, retry and allow it. Cancel the system confirmation.
   Retry with the saved file. Confirm that the cameras and link stop before installation.
4. Accept the system update. Reopen the app. Check the version, pairing, settings and saved
   measurement. Turn the display off and verify that no camera opens until wake-up.

## Check the feed handler locally

In `apps/desktop`, run the isolated MyGo test with a disposable public key.
The test supplies its own in-memory feed and cannot contact the release server.

```sh
(
  set -eu
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  m=github.com/egoist/mygo
  go run "$m/cmd/mygo@v1.0.0-beta.16" keygen -o "$tmp/keys"
  pub="$(cat "$tmp/keys/mygo-update.pub")"
  exe="$tmp/Test.app/Contents/MacOS/check"
  mkdir -p "$(dirname "$exe")"
  go test -c -tags mygo_nowebview,mygo_updates -o "$exe" -ldflags "-X $m.production=1 -X $m.packageUpdateFeed=http://127.0.0.1:1/windows-amd64.json -X $m.packageUpdateKey=$pub" .
  "$exe" -test.run '^TestMyGoFeed$' -test.v
)
```

## Verify on Windows

1. Install an update-enabled release for the current user. Check the installer, SmartScreen and
   antivirus results. MyGo update signatures are separate from Windows code signing.
2. Check with the network off, with checks off, and with the app in the tray. There must be no
   dialogs or SteamVR notices. Open the PC window and check both app versions.
3. During sync, check the warning before the click. With the same driver, update once with the
   window open. Repeat with another release and close the window to the tray during the download.
   Check for one new process, the correct window state, the installed version in Windows Settings,
   the same SteamVR process and registration, and stable device positions during the short pause.
4. With SteamVR running, install a new or changed driver. Check that the app registers it in
   a separate folder and leaves the running DLL and SteamVR settings unchanged. Restart
   SteamVR to load the new driver. Exit SteamVR before you remove the driver.
5. On a test feed, damage the signature, then test a locked target file. Check for a one-line failure,
   the old working version and a successful retry. Test a crash before the first window, then start the app again to check rollback.
