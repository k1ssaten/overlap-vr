# Run on a fresh Windows runner without another SteamVR session.
using namespace System.Diagnostics

$ErrorActionPreference = 'Stop'
if (!$IsWindows -or ![IO.Path]::IsPathFullyQualified([string]$env:RUNNER_TEMP) -or
    (Get-Process Overlap,vrserver,vrmonitor,vrcompositor -ErrorAction SilentlyContinue)) {
    throw 'Use a clean Windows runner with an absolute RUNNER_TEMP and no running SteamVR or Overlap'
}

Add-Type -AssemblyName System.Text.Json,System.Drawing
Add-Type @'
using System;
using System.Runtime.InteropServices;
public static class DesktopWindow {
    [DllImport("user32.dll")] public static extern bool ShowWindowAsync(IntPtr window, int command);
    [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr window, IntPtr dc, uint flags);
    [StructLayout(LayoutKind.Sequential)] public struct Rect { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr window, out Rect rect);
    [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr window);
    [DllImport("user32.dll")] public static extern bool PostMessageW(IntPtr window, uint msg, IntPtr w, IntPtr l);
}
// Windows counts the time of a process in ticks of 15.6 ms. An app that wakes up with the tick gets whole ticks for a few
// microseconds of work, so the same idle app showed 0.3 and 2.9 percent. The cycle counter has no ticks.
public static class Cycles {
    [DllImport("kernel32.dll")] static extern bool QueryProcessCycleTime(IntPtr process, out ulong cycles);
    [DllImport("kernel32.dll")] static extern bool QueryThreadCycleTime(IntPtr thread, out ulong cycles);
    [DllImport("kernel32.dll")] static extern IntPtr GetCurrentThread();
    public static ulong Of(IntPtr process) {
        ulong c;
        if (!QueryProcessCycleTime(process, out c)) throw new System.ComponentModel.Win32Exception();
        return c;
    }
    public static double PerSecond() {
        double best = 0;
        for (int i = 0; i < 5; i++) {
            ulong a, b;
            QueryThreadCycleTime(GetCurrentThread(), out a);
            var t = System.Diagnostics.Stopwatch.StartNew();
            while (t.ElapsedMilliseconds < 100) { }
            QueryThreadCycleTime(GetCurrentThread(), out b);
            best = Math.Max(best, (b - a) / t.Elapsed.TotalSeconds);
        }
        return best;
    }
}
'@

$desktop = Split-Path $PSScriptRoot
$apps = @(Get-ChildItem "$desktop/build" -Recurse -File -Filter Overlap.exe)
if ($apps.Count -ne 1) { throw 'Expected one Overlap.exe in the build' }
$exe = $apps[0].FullName
$driverTest = (Get-Item "$desktop/../../build/driver/Release/driver_test.exe").FullName
$out = (New-Item -ItemType Directory -Path "$env:RUNNER_TEMP/windows-checks" -Force).FullName
$work = Join-Path $env:RUNNER_TEMP ([IO.Path]::GetRandomFileName())
$data = "$work\Overlap VR"
$paths = "$work\openvr\openvrpaths.vrpath"
$log = "$data\log.txt"
$children = [Collections.Generic.List[System.Diagnostics.Process]]::new()
$excess = [Collections.Generic.List[string]]::new()

function Save-Metric($name, [double]$value, [double]$goal = 0) {
    $line = "$name = $([Math]::Round($value, 3))"
    Write-Host $line
    Add-Content -Path "$out\performance.txt" -Value $line
    if ($goal -gt 0 -and $value -gt 3 * $goal) { $excess.Add($line) }
}

function Measure-Memory($stage) {
    if (Get-CimInstance Win32_Process -Filter "ParentProcessId=$($app.Id) AND Name='msedgewebview2.exe'") {
        throw "Unexpected browser process during $stage"
    }
    $app.Refresh()
    $mb = $app.WorkingSet64 / 1MB
    Save-Metric "$stage app MiB" $mb
    if ($stage -ne 'open') { Save-Metric "$stage total MiB" $mb 40 }
}

function Measure-Background($stage, $goal) {
    $app.Refresh()
    $second = [Cycles]::PerSecond()
    $ticks = $app.TotalProcessorTime
    $before = [Cycles]::Of($app.Handle)
    $watch = [Stopwatch]::StartNew()
    Start-Sleep -Seconds 20
    $app.Refresh()
    if ($app.HasExited -or $app.MainWindowHandle -ne [IntPtr]::Zero) { throw "Expected no window during $stage" }
    $cpu = ([Cycles]::Of($app.Handle) - $before) / $second
    Save-Metric "$stage CPU seconds in ticks" ($app.TotalProcessorTime - $ticks).TotalSeconds
    Save-Metric "$stage CPU seconds" $cpu
    Save-Metric "$stage percent of one core" (100 * $cpu / $watch.Elapsed.TotalSeconds) $goal
    Measure-Memory $stage
}

function Test-Cost {
    Measure-Memory 'open'
    if (![DesktopWindow]::PostMessageW($app.MainWindowHandle, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero)) {
        throw 'Cannot close the app window'
    }
    Wait-For 'the window to close' { $app.MainWindowHandle -eq [IntPtr]::Zero }
    Start-Sleep -Seconds 3
    # Six cloud machines gave 0.55 to 0.88 percent by cycles.
    Measure-Background 'closed, idle' 0.5

    Remove-Item "$work\end-steamvr"
    $dll = Get-Item "$data\steamvr\driver-*\bin\win64\driver_overlap.dll"
    $runtime = Start-Child "$work\vrserver.exe" @('--desktop', $dll.FullName) "$work\b"
    Wait-For 'the background app to read the driver' {
        @(Select-String -Path $log -SimpleMatch 'SteamVR connected').Count -ge 2
    }
    Measure-Background 'closed, driver without headset' 1.5
    if ($runtime.HasExited) { throw 'Driver stopped during the CPU sample' }
    [IO.File]::WriteAllText("$work\end-steamvr", '')
    Wait-Exit $runtime 'Background driver host'
}

function Start-Child($file, [string[]]$arguments, $temp = "$work\a") {
    $info = [ProcessStartInfo]::new($file)
    $info.WorkingDirectory = $work
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $arguments -contains '--desktop'
    foreach ($arg in $arguments) { $info.ArgumentList.Add($arg) }
    $info.Environment['LOCALAPPDATA'] = $work
    $info.Environment['APPDATA'] = "$work\roaming"
    $info.Environment['TEMP'] = $temp
    $info.Environment['TMP'] = $temp
    $info.Environment['MYGO_LOCALE'] = $language
    if ($file -eq $exe -and $temp -eq "$work\a" -and $arguments -notcontains '-remove-driver') {
        $info.Environment['OVERLAP_DESKTOP_TEST'] = '1'
        $info.RedirectStandardInput = $true
        $info.RedirectStandardOutput = $true
        $info.StandardInputEncoding = [Text.UTF8Encoding]::new($false)
        $info.StandardOutputEncoding = [Text.UTF8Encoding]::new($false)
    }
    $child = [Process]::Start($info)
    $children.Add($child)
    return $child
}

function Wait-Exit($child, $what) {
    if (!$child.WaitForExit(7000)) { throw "$what did not exit in 7 s (PID $($child.Id))" }
    if ($child.ExitCode -ne 0) { throw "$what exited with $($child.ExitCode)" }
}

function Wait-For($what, [scriptblock]$ready, $seconds = 10, [switch]$PassThru) {
    $watch = [Stopwatch]::StartNew()
    do {
        $app.Refresh()
        if ($app.HasExited) { throw "App exited with $($app.ExitCode) waiting for $what" }
        $result = & $ready
        if ($result) {
            if ($PassThru) { return $result }
            return
        }
        Start-Sleep -Milliseconds 150
    } while ($watch.Elapsed.TotalSeconds -lt $seconds)
    throw "Timed out after $seconds s waiting for $what"
}

function Test-Shown {
    $window = $app.MainWindowHandle
    return $window -ne [IntPtr]::Zero -and ![DesktopWindow]::IsIconic($window)
}

# Only the process started with both pipes and an isolated profile answers.
function Get-Status([string]$Command = 'status', [switch]$AllowError) {
    $app.StandardInput.WriteLine($Command)
    $app.StandardInput.Flush()
    $read = $app.StandardOutput.ReadLineAsync()
    if (!$read.Wait(6000) -or !$read.Result) { throw "No desktop reply to $Command" }
    $reply = $read.Result | ConvertFrom-Json
    if ($reply.Error -and !$AllowError) { throw "$Command failed - $($reply.Error)" }
    return $reply
}

function Save-Window($name) {
    # Let the native window present the state the test just observed.
    Start-Sleep -Milliseconds 250
    $window = $app.MainWindowHandle
    $rect = [DesktopWindow+Rect]::new()
    if (![DesktopWindow]::GetWindowRect($window, [ref]$rect)) { throw 'Missing window bounds' }
    $image = [Drawing.Bitmap]::new(($rect.Right - $rect.Left), ($rect.Bottom - $rect.Top))
    try {
        $graphics = [Drawing.Graphics]::FromImage($image)
        $dc = $graphics.GetHdc()
        try {
            if (![DesktopWindow]::PrintWindow($window, $dc, 2)) { throw 'Cannot capture the native window' }
        } finally {
            $graphics.ReleaseHdc($dc)
            $graphics.Dispose()
        }
        $image.Save("$out\$name.png", [Drawing.Imaging.ImageFormat]::Png)
    } finally { $image.Dispose() }
}

function Test-InstallView($tag) {
    $pattern = @{ en = 'Install.*SteamVR'; 'zh-Hans' = '安装.*驱动'; ja = 'ドライバー'; ko = '드라이버' }
    Wait-For "the native install button in $tag" {
        $s = Get-Status
        $s.Found -and !$s.Driver -and $s.Install -and $s.Language -eq $tag -and
            ($s.Title -replace '[\r\n]', '') -match $pattern[$tag]
    }
}

function Test-Window($quiet) {
    Write-Host "Testing $language with quiet start = $quiet"
    Wait-For 'the first app to start' { (Test-Path $log) -and (Select-String -Path $log -SimpleMatch 'msg=start') }
    if (!$quiet) {
        Wait-For 'the first window' { Test-Shown } 25
        $paint = Wait-For 'first native frame' { (Get-Status).ReadyMS } -PassThru
        $start = ([DateTimeOffset]$app.StartTime).ToUnixTimeMilliseconds()
        Save-Metric 'process start to first native frame ms, cold' ($paint - $start)
        [void][DesktopWindow]::ShowWindowAsync($app.MainWindowHandle, 6) # SW_MINIMIZE
        Wait-For 'the first window to minimize' { [DesktopWindow]::IsIconic($app.MainWindowHandle) }
    }

    Wait-Exit (Start-Child $exe @('-quiet') "$work\b") 'Second -quiet instance'
    Start-Sleep -Seconds 2
    $app.Refresh()
    if ($app.HasExited -or (Test-Shown) -or ($quiet -and $app.MainWindowHandle -ne [IntPtr]::Zero)) {
        throw 'The quiet launch ended or showed the first app'
    }
    Wait-Exit (Start-Child $exe @() "$work\b") 'Second normal instance'
    Wait-For 'the original process to show its window' { Test-Shown } 25
    if (@(Select-String -Path $log -SimpleMatch 'msg=start').Count -ne 1) { throw 'Multiple app starts' }

    Test-InstallView $language
    Save-Window $language
}

function Test-Languages {
    foreach ($tag in 'ja','ko','en') {
        [void](Get-Status $tag)
        Test-InstallView $tag
        if ($tag -ne 'en') { Save-Window $tag }
    }
}

function Test-Appearance {
    foreach ($look in 'dark','light') {
        [void](Get-Status $look)
        if ((Get-Status).Dark -ne ($look -eq 'dark')) { throw "The window is not $look" }
        Save-Window $look
    }
}

function Test-Driver {
    Write-Host 'Installing the packaged driver through the app'
    [void](Get-Status 'install')
    Wait-For 'the installed driver' { (Get-Status).Driver }
    $version = (Get-Status).Version
    $installed = "$data\steamvr\driver-$version"
    @($version, [IO.File]::ReadAllText("$installed\version.txt")) | Set-Content "$out\versions.txt" -Encoding utf8
    $dll = "$installed\bin\win64\driver_overlap.dll"
    $registered = (Get-Content $paths -Raw | ConvertFrom-Json).external_drivers
    if ($registered -notcontains $installed -or !(Test-Path $dll)) { throw "Missing driver or registration at $installed" }
    if (($registered -contains $previous) -or (Test-Path $previous)) { throw 'Upgrade left the old driver behind' }
    if ([IO.File]::ReadAllText("$data\steamvr\app.txt") -ne $exe) { throw 'Wrong executable in app.txt' }

    Write-Host 'Running the installed DLL without a headset'
    $runtime = Start-Child "$work\vrserver.exe" @('--desktop', $dll) "$work\b"
    Wait-For 'the app to read the controller without a headset' {
        if ($runtime.HasExited) { throw "Driver host exited early with $($runtime.ExitCode)" }
        $status = Get-Status
        $status.Running -and $status.SteamVR -and !$status.Head -and !$status.Linked -and $status.Devices -eq 1
    }
    Start-Sleep -Seconds 3
    if (!(Get-Status).SteamVR) { throw 'The app lost the running driver' }
    [IO.File]::WriteAllText("$work\end-steamvr", '')
    Wait-Exit $runtime 'Driver host'
    Wait-For 'SteamVR disconnect' {
        $status = Get-Status
        !$status.SteamVR -and !$status.Running
    }
    if (@(Select-String -Path $log -SimpleMatch 'msg=start').Count -ne 1) { throw 'Driver started another app' }
    if (@(Select-String -Path $log -SimpleMatch 'SteamVR connected').Count -ne 1 -or
        !(Select-String -Path $log -SimpleMatch 'SteamVR: SteamVR has ended')) {
        throw 'Expected one SteamVR connection and a disconnect in the log'
    }
}

function Assert-OnlyServer {
    # EndServer finds every vrserver.exe by name. Never call it with a foreign server.
    $servers = @(Get-Process vrserver)
    if ($server.HasExited -or $servers.Count -ne 1 -or $servers[0].Id -ne $server.Id) {
        throw 'Expected only the test vrserver.exe'
    }
}

function Test-HiddenServer {
    Write-Host 'Testing a windowless vrserver with and without vrmonitor'
    $other = Start-Child "$work\vrserver-other.exe" @('--idle')
    $server = Start-Child "$work\vrserver.exe" @('--idle')
    Wait-For 'the app to report the hidden server' {
        $s = (Get-Status)
        $s.running -and $s.hidden
    }
    Save-Window 'hidden'
    $monitor = Start-Child "$work\vrmonitor.exe" @('--idle')
    Wait-For 'the app to see vrmonitor' {
        $s = (Get-Status)
        $s.running -and !$s.hidden
    }
    Assert-OnlyServer
    $reason = (Get-Status 'end' -AllowError).Error
    if ($reason -ne 'SteamVR is in use' -or $server.HasExited -or $monitor.HasExited) {
        throw "EndSteamVR did not protect the running session - $reason"
    }
    $monitor.Kill()
    if (!$monitor.WaitForExit(3000)) { throw 'Test vrmonitor did not stop' }
    Wait-For 'the server to become hidden again' { (Get-Status).hidden }
    Assert-OnlyServer
    [void](Get-Status 'end')
    Wait-Exit $server 'Test vrserver'
    Wait-For 'the app to clear the hidden server' {
        $s = (Get-Status)
        !$s.running -and !$s.hidden
    }
    if ($other.HasExited) { throw 'EndSteamVR killed an unrelated process' }
}

try {
    foreach ($dir in 'a','b','roaming','openvr','SteamVR','config','Overlap VR') {
        [void][IO.Directory]::CreateDirectory("$work\$dir")
    }
    foreach ($name in 'vrserver','vrmonitor','vrserver-other') {
        Copy-Item $driverTest "$work\$name.exe"
    }
    $original = @{
        config = @("$work\config")
        external_drivers = @("$work\one", "$work\two")
        jsonid = 'vrpathreg'
        runtime = @("$work\SteamVR")
        version = 1
    } | ConvertTo-Json
    [IO.File]::WriteAllText($paths, $original)
    [IO.File]::WriteAllText("$work\config\steamvr.vrsettings", '{}')
    foreach ($language in 'en','zh-Hans') {
        # Start each instance with default close behavior and loopback discovery.
        [IO.File]::WriteAllText("$data\state.json", '{"id":"test","settings":{"withSteamVR":true,"address":"127.0.0.1"}}')
        try {
            $quiet = $language -eq 'zh-Hans'
            if ($quiet) {
                # Mark a copy as an earlier installation. Exercise the upgrade and cleanup paths.
                $previous = "$data\steamvr\driver-0.0.0"
                [void][IO.Directory]::CreateDirectory("$data\steamvr")
                Copy-Item (Join-Path (Split-Path $exe) 'driver') $previous -Recurse
                [IO.File]::WriteAllText("$previous\version.txt", '0.0.0')
                # The app keeps a driver with the same files, whatever its version says.
                [IO.File]::AppendAllText("$previous\driver.vrdrivermanifest", [Environment]::NewLine)
                $old = $original | ConvertFrom-Json
                $old.external_drivers += $previous
                [IO.File]::WriteAllText($paths, ($old | ConvertTo-Json))
            }
            $first = if ($quiet) { '-quiet' }
            $app = Start-Child $exe $first
            Test-Window $quiet
            if ($language -eq 'en') {
                Test-Languages
                Test-Appearance
                [void](Get-Status 'exit-on-close')
                $app.Refresh()
                [void][DesktopWindow]::PostMessageW($app.MainWindowHandle, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero)
                Wait-Exit $app 'App with background mode disabled'
                if (!(Select-String -Path $log -SimpleMatch 'msg=cost')) { throw 'Missing final process costs' }
            }
            if ($language -eq 'zh-Hans') {
                Test-Driver
                Test-HiddenServer
                Test-Cost
            }
        } finally {
            if ($app -and !$app.HasExited) {
                $app.Kill()
                if (!$app.WaitForExit(5000)) { throw 'App did not stop' }
            }
            if (Test-Path $log) {
                Get-Content $log
                Copy-Item $log "$out\$language.txt"
            }
        }
        Remove-Item $log
    }

    Write-Host 'Removing the driver through the executable'
    Wait-Exit (Start-Child $exe @('-remove-driver')) 'Driver removal'
    if ((Test-Path "$data\steamvr") -and (Get-ChildItem "$data\steamvr" -Force)) {
        throw 'Driver removal left files behind'
    }
    $before = [Text.Json.Nodes.JsonNode]::Parse($original)
    $after = [Text.Json.Nodes.JsonNode]::Parse([IO.File]::ReadAllText($paths))
    if (![Text.Json.Nodes.JsonNode]::DeepEquals($before, $after)) { throw "Other OpenVR entries changed - $after" }
    if ($excess.Count) { throw "Above three times the goal: $($excess -join ', ')" }
} finally {
    foreach ($child in $children) {
        if (!$child.HasExited) {
            $child.Kill()
            if (!$child.WaitForExit(3000)) { Write-Warning "Child $($child.Id) did not exit" }
        }
        if ($child.StartInfo.RedirectStandardOutput -and !$child.StartInfo.RedirectStandardInput) {
            $trace = $child.StandardOutput.ReadToEndAsync()
            if (!$trace.Wait(2000)) { throw 'Timed out reading the driver host log' }
            $trace.Result | Tee-Object -FilePath "$out\driver.txt"
        }
        $child.Dispose()
    }
    # The runner also clears RUNNER_TEMP at job end.
    try { [IO.Directory]::Delete($work, $true) }
    catch [IO.IOException], [UnauthorizedAccessException] { Write-Warning "Runner will clean up the test folder - $_" }
}
