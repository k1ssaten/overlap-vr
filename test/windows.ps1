# Install, open, update and remove the packaged app on a fresh Windows runner.
using namespace System.Windows.Automation
if ($env:SCENARIO -match '^(rights|elevated|admin|whole)') { & '.\test\rights.ps1'; exit $LASTEXITCODE }
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$plan = Get-Content test\plan.json -Raw | ConvertFrom-Json
$mode = $env:SCENARIO
$token = $env:GH_TOKEN
Remove-Item Env:GH_TOKEN
$id = 'io.github.haor.overlap'
$reg = 'HKCU:\Software\Microsoft\Windows\CurrentVersion'
$entry = "$reg\Uninstall\$id"
$data = "$env:LOCALAPPDATA\Overlap VR"
$paths = "$env:LOCALAPPDATA\openvr\openvrpaths.vrpath"
$pictures = "$env:RUNNER_TEMP\pictures"
$link = [Environment]::GetFolderPath('Programs') + '\Overlap VR.lnk'
$stage = 'Prepare'

function Wait-Until($purpose, [scriptblock]$test, $limit = 25) {
    $script:stage = $purpose
    $clock = [Diagnostics.Stopwatch]::StartNew()
    do {
        try { $value = & $test; if ($value) { return $value } } catch [ElementNotAvailableException] { }
        Start-Sleep -Milliseconds 200
    } while ($clock.Elapsed.TotalSeconds -lt $limit)
    throw 'Timeout'
}

function Get-Package($tag, $name) {
    $script:stage = "Get $name"
    $all = Invoke-RestMethod "https://api.github.com/repos/$env:GITHUB_REPOSITORY/releases?per_page=30" -UseBasicParsing -Headers @{ Authorization = "Bearer $token" }
    $asset = ($all | Where-Object tag_name -ceq $tag).assets | Where-Object name -ceq $name
    if (!$asset) { throw 'Asset' }
    $file = "$env:RUNNER_TEMP\$name"
    # The storage behind the address refuses a second authorization header, so follow it by hand.
    $ask = [Net.HttpWebRequest]::Create($asset.url)
    $ask.AllowAutoRedirect = $false
    $ask.UserAgent = 'overlap-windows-test'
    $ask.Accept = 'application/octet-stream'
    $ask.Headers.Add('Authorization', "Bearer $token")
    $answer = $ask.GetResponse()
    $where = $answer.Headers['Location']
    $answer.Close()
    Invoke-WebRequest $where -UseBasicParsing -TimeoutSec 90 -OutFile $file
    if ("sha256:$((Get-FileHash $file -Algorithm SHA256).Hash)" -ne $asset.digest) { throw 'Digest' }
    if ($plan.sha256 -and $tag -eq "v$($plan.version)" -and (Get-FileHash $file -Algorithm SHA256).Hash -ne $plan.sha256) { throw 'Not the package of the plan' }
    return $file
}

function Install-App($file, $version) {
    $script:stage = "Install $version"
    $run = Start-Process $file -ArgumentList '/S' -PassThru
    if (!$run.WaitForExit(90000) -or $run.ExitCode -ne 0) { throw "Exit code $($run.ExitCode)" }
    $script:info = Get-ItemProperty $entry
    $script:exe = Join-Path $info.InstallLocation 'Overlap.exe'
    if ($info.DisplayName -ne 'Overlap VR' -or $info.DisplayVersion -ne $version -or !(Test-Path $link) -or
        [Diagnostics.FileVersionInfo]::GetVersionInfo($exe).ProductVersion -ne $version) { throw 'Registration' }
    Write-Host "PASS installed $version"
}

function Open-App($language, $demo = $false) {
    $env:MYGO_LOCALE = $language
    if ($demo) {
        $script:app = Start-Process $exe -ArgumentList '-demo' -PassThru
    } elseif ($env:MYGO_FRAME_STATS) {
        $script:app = Start-Process $exe -PassThru -RedirectStandardError "$env:RUNNER_TEMP\frames.txt"
    } else { $script:app = Start-Process $exe -PassThru }
    $null = Wait-Until "Open the window ($language)" {
        $app.Refresh()
        if ($app.HasExited) { throw "The app ended with $($app.ExitCode)" }
        $app.MainWindowHandle.ToInt64()
    }
}

function Close-App {
    if (!$app.HasExited) { $app.Kill(); $null = $app.WaitForExit(5000) }
}

# A message box beside the ready window would become the main window of the process.
function Check-Alone($seconds) {
    $first = $app.MainWindowHandle
    Start-Sleep -Seconds $seconds
    $script:stage = "No other window in the first $seconds s"
    $app.Refresh()
    $rect = [AppWindow+Rect]::new()
    $null = [AppWindow]::GetClientRect($app.MainWindowHandle, [ref]$rect)
    if ($app.MainWindowHandle -ne $first -or $rect.Right -lt 900 -or $rect.Bottom -lt 640) { throw "Now $($rect.Right)x$($rect.Bottom)" }
    Write-Host "PASS alone, $($rect.Right)x$($rect.Bottom)"
}

function Find($name, $kind = [ControlType]::Button, $of = $app) {
    $of.Refresh()
    if ($of.HasExited) { throw 'The app ended' }
    if (!$of.MainWindowHandle.ToInt64()) { return }
    $what = [AndCondition]::new([PropertyCondition]::new([AutomationElement]::NameProperty, $name),
        [PropertyCondition]::new([AutomationElement]::ControlTypeProperty, $kind))
    return [AutomationElement]::FromHandle($of.MainWindowHandle).FindFirst([TreeScope]::Descendants, $what)
}

function Press($name, $limit = 25) {
    $button = Wait-Until "Find '$name'" { Find $name } $limit
    $script:stage = "Press '$name'"
    $button.GetCurrentPattern([InvokePattern]::Pattern).Invoke()
}

# As a person does it: the pointer moves there and the left button goes down and up.
function Click-Mouse($name) {
    $button = Wait-Until "Find '$name'" { Find $name }
    $script:stage = "Click '$name'"
    $null = [AppWindow]::SetForegroundWindow($app.MainWindowHandle)
    $at = $button.Current.BoundingRectangle
    $null = [AppWindow]::SetCursorPos([int]($at.X + $at.Width / 2), [int]($at.Y + $at.Height / 2))
    Start-Sleep -Milliseconds 150
    [AppWindow]::mouse_event(2, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 60
    [AppWindow]::mouse_event(4, 0, 0, 0, [IntPtr]::Zero)
}

function Click-At($element, $right = $false) {
    $at = $element.Current.BoundingRectangle
    $null = [AppWindow]::SetCursorPos([int]($at.X + $at.Width / 2), [int]($at.Y + $at.Height / 2))
    Start-Sleep -Milliseconds 250
    foreach ($flag in $(if ($right) { 8, 16 } else { 2, 4 })) {
        [AppWindow]::mouse_event($flag, 0, 0, 0, [IntPtr]::Zero)
        Start-Sleep -Milliseconds 60
    }
}

function Get-Front {
    $id = 0
    $null = [AppWindow]::GetWindowThreadProcessId([AppWindow]::GetForegroundWindow(), [ref]$id)
    return (Get-Process -Id $id -ErrorAction SilentlyContinue).ProcessName
}

# The icon in the taskbar, or in the panel of hidden icons, which this opens.
function Get-TrayIcon {
    $button = [PropertyCondition]::new([AutomationElement]::ControlTypeProperty, [ControlType]::Button)
    $look = {
        foreach ($top in [AutomationElement]::RootElement.FindAll([TreeScope]::Children, [Condition]::TrueCondition)) {
            if ($top.Current.ClassName -notmatch 'Shell_TrayWnd|Overflow') { continue }
            foreach ($b in $top.FindAll([TreeScope]::Descendants, $button)) {
                if ($b.Current.Name -match '^Overlap: ' -and $b.Current.BoundingRectangle.Width -gt 0) { return $b }
            }
        }
    }
    $icon = & $look
    if (!$icon) {
        $bar = [AutomationElement]::RootElement.FindFirst([TreeScope]::Children, [PropertyCondition]::new([AutomationElement]::ClassNameProperty, 'Shell_TrayWnd'))
        $more = $bar.FindAll([TreeScope]::Descendants, $button) | Where-Object { $_.Current.Name -match 'hidden icons' } | Select-Object -First 1
        if ($more) { Click-At $more }
        $icon = Wait-Until 'Find the icon in the tray' $look 10
    }
    return $icon
}

function Save-Picture($name) {
    Start-Sleep -Milliseconds 700
    $rect = [AppWindow+Rect]::new()
    $null = [AppWindow]::GetClientRect($app.MainWindowHandle, [ref]$rect)
    $image = [Drawing.Bitmap]::new($rect.Right, $rect.Bottom)
    $graphics = [Drawing.Graphics]::FromImage($image)
    $dc = $graphics.GetHdc()
    try { $ok = [AppWindow]::PrintWindow($app.MainWindowHandle, $dc, 3) } finally { $graphics.ReleaseHdc($dc); $graphics.Dispose() }
    if (!$ok) { throw 'Picture' }
    $image.Save("$pictures\$name.png", [Drawing.Imaging.ImageFormat]::Png)
    # A line can miss all text on a wide, sparse page. Sample the whole body
    # below the caption so a visible title bar alone cannot pass.
    $low = 1.0
    $high = 0.0
    $dark = $image.GetPixel(12,[int]($image.Height/2)).GetBrightness() -lt .5
    for ($y = [int]($image.Height*.10); $y -lt $image.Height-10; $y += 7) {
        for ($x = 12; $x -lt $image.Width-12; $x += 7) {
            $v = $image.GetPixel($x,$y).GetBrightness()
            if ($v -lt $low) { $low = $v }
            if ($v -gt $high) { $high = $v }
        }
    }
    $size = "$($image.Width)x$($image.Height)"
    $image.Dispose()
    Write-Host "picture $name $size, contrast=$([math]::Round(($high-$low),2)) dark=$dark"
    if ($high - $low -lt .25) { throw 'Empty picture' }
    if ($name -match '^(100|150|200)-' -and $dark -ne ($name -match '-dark')) { throw 'Wrong theme' }
}

function Get-Texts($handle) {
    $all = [AutomationElement]::FromHandle($handle).FindAll([TreeScope]::Subtree, [Condition]::TrueCondition)
    return (($all | ForEach-Object { "[$($_.Current.ControlType.ProgrammaticName -replace 'ControlType.')] $($_.Current.Name)" }) -join ' / ')
}

function Save-Screen($name) {
    Add-Type -AssemblyName System.Windows.Forms
    $size = [Windows.Forms.Screen]::PrimaryScreen.Bounds
    $image = [Drawing.Bitmap]::new($size.Width, $size.Height)
    $graphics = [Drawing.Graphics]::FromImage($image)
    try { $graphics.CopyFromScreen(0, 0, 0, 0, $image.Size) } finally { $graphics.Dispose() }
    $image.Save("$pictures\$name.png", [Drawing.Imaging.ImageFormat]::Png)
    $image.Dispose()
}

function Write-Text($file, $text) {
    $null = New-Item -ItemType Directory -Force (Split-Path $file)
    [IO.File]::WriteAllText($file, $text, [Text.UTF8Encoding]::new($false))
}

function Seed-SteamVR {
    # A folder and a list are enough for the app to offer its driver.
    $null = New-Item -ItemType Directory -Force C:\vr\runtime, C:\vr\config, C:\vr\logs
    Write-Text $paths (@{ config = @('C:\vr\config'); external_drivers = @(); jsonid = 'vrpathreg'; log = @('C:\vr\logs'); runtime = @('C:\vr\runtime'); version = 1 } | ConvertTo-Json)
    Write-Text 'C:\vr\config\steamvr.vrsettings' '{}'
}

function Get-Drivers { @((Get-Content $paths -Raw | ConvertFrom-Json).external_drivers) }

function Prepare-Previous($real = $false) {
    if ($real) { Initialize-Runtime } else { Seed-SteamVR }
    Write-Text "$data\state.json" (@{ id = 'test-id'; settings = @{ checkUpdates = $true; keepRunning = $true; withSteamVR = $true; together = $false }; headsets = @(@{ id = 'test-headset'; name = 'Fixture' }) } | ConvertTo-Json -Depth 5)
    Install-App (Get-Package "v$($plan.previous)" "Overlap-VR-$($plan.previous)-setup.exe") $plan.previous
    Open-App 'en'
    Press 'Install driver'
    $null = Wait-Until 'Register the previous driver' { (Get-Drivers) -match "driver-$([regex]::Escape($plan.previous))$" }
    Write-Host "PASS driver of $($plan.previous)"
}

# The registered driver of an earlier release: another folder name and other bytes.
function Set-OlderDriver {
    $now = @(Get-Drivers)[0]
    $older = Join-Path (Split-Path $now) 'driver-0.9.0'
    Copy-Item $now $older -Recurse
    [IO.File]::AppendAllText("$older\driver.vrdrivermanifest", [Environment]::NewLine)
    Write-Text "$older\version.txt" '0.9.0'
    $all = Get-Content $paths -Raw | ConvertFrom-Json
    $all.external_drivers = @($older)
    Write-Text $paths ($all | ConvertTo-Json)
    Remove-Item $now -Recurse -Force
}

function Check-Next {
    $null = Wait-Until 'Open the settings of the new version' { Find 'Settings' } 40
    $script:stage = 'Check data, driver and registration'
    $state = Get-Content "$data\state.json" -Raw | ConvertFrom-Json
    if ($state.id -ne 'test-id' -or $state.headsets[0].id -ne 'test-headset' -or $state.settings.together -ne $false) { throw 'State' }
    if ((Get-ItemProperty $entry).DisplayVersion -ne $plan.version -or @(Get-Process Overlap).Count -ne 1) { throw 'Version' }
    # A release with the same driver files leaves the registered folder alone. Then nobody has to restart SteamVR.
    $stage = 'Keep one complete driver'
    $now = @(Get-Drivers)
    if ($now.Count -ne 1 -or !(Test-Path "$($now[0])\bin\win64\driver_overlap.dll") -or (Find 'Install driver')) { throw "$($now.Count) drivers" }
    Write-Host "PASS $($plan.version): data kept, one app, driver $(Split-Path $now[0] -Leaf) in use"
}

function Remove-App {
    $script:stage = 'Remove the app'
    $run = Start-Process (Join-Path $info.InstallLocation 'Uninstall.exe') -ArgumentList '/S' -PassThru
    if (!$run.WaitForExit(60000)) { throw 'Uninstall' }
    $null = Wait-Until 'Files and registration are gone' { !(Test-Path $entry) -and !(Test-Path $exe) -and !(Test-Path $link) -and !(Get-Process Overlap -ErrorAction SilentlyContinue) } 45
    Write-Host 'PASS removed'
}

# Use the same pinned downloader as the desktop permission checks. Skip
# tutorials, the web dashboard, backgrounds and other unused large assets.
function Start-Download {
    $script:stage = 'Fetch SteamVR from Valve'
    $folder = "$env:RUNNER_TEMP\depot"
    $zip = "$folder.zip"
    Invoke-WebRequest 'https://github.com/SteamRE/DepotDownloader/releases/download/DepotDownloader_3.4.0/DepotDownloader-windows-x64.zip' -UseBasicParsing -TimeoutSec 30 -OutFile $zip
    if ((Get-FileHash $zip).Hash -ne '41c9e9f0df54b3ad02e67a11726756e5c73283bd7c2e1b04acfa5ae4c2ed3767') { throw 'Downloader hash' }
    Expand-Archive $zip $folder
    'regex:^(?!(tools[\\/](steamvr_|vrcalib|lighthouse)|bin[\\/](vrwebhelper|win32)|resources[\\/](rendermodels|backgrounds)|drivers[\\/]vrlink)).*$' | Set-Content "$folder\files.txt" -Encoding ASCII
    $script:download = Start-Process "$folder\DepotDownloader.exe" -ArgumentList "-app 250820 -os windows -osarch 64 -filelist $folder\files.txt -dir C:\SteamVR -max-downloads 16" -PassThru -WindowStyle Hidden -RedirectStandardOutput "$folder\progress.txt"
}

function Install-SteamVR {
    $script:stage = 'Install SteamVR'
    if (!$download.WaitForExit(110000) -or $download.ExitCode) { throw 'SteamVR download' }
    if (!(Test-Path C:\SteamVR\bin\win64\vrserver.exe)) { throw 'SteamVR install' }
    Write-Text "$env:RUNNER_TEMP\client.ps1" @'
Add-Type @"
using System; using System.Runtime.InteropServices;
public static class Vr {
    [DllImport(@"C:\SteamVR\bin\win64\openvr_api.dll", EntryPoint = "VR_InitInternal2", CharSet = CharSet.Ansi, CallingConvention = CallingConvention.Cdecl)]
    public static extern IntPtr Init(ref int error, int type, string info);
}
"@
foreach ($i in 1..20) { $code = 0; $null = [Vr]::Init([ref]$code, 3, ''); "client $code"; if (!$code) { break }; Start-Sleep 1 }
Start-Sleep 600
'@
}

function Write-Paths($list) {
    Write-Text $paths (@{ config = @('C:\vr\config'); external_drivers = @($list); jsonid = 'vrpathreg'; log = @('C:\vr\logs'); runtime = @('C:\SteamVR'); version = 1 } | ConvertTo-Json)
}

function Initialize-Runtime($driver = 'null') {
    $null = New-Item -ItemType Directory -Force C:\vr\config, C:\vr\logs
    $settings = @{ steamvr = @{ requireHmd = $false; forcedDriver = $driver; activateMultipleDrivers = $true; enableHomeApp = $false }; driver_lighthouse = @{ enable = $false } }
    $settings["driver_$driver"] = @{ enable = $true; loadPriority = 1000 }
    Write-Text 'C:\vr\config\steamvr.vrsettings' ($settings | ConvertTo-Json)
    Write-Paths @()
}

function Build-Fixture {
    $null = New-Item -ItemType Directory -Force C:\vr\fixture\bin\win64
    $script:stage = 'Build the simulated devices'
    Invoke-WebRequest https://raw.githubusercontent.com/ValveSoftware/openvr/89a78f2224fae83a99334ee87609be92daed17f1/headers/openvr_driver.h -UseBasicParsing -OutFile C:\vr\openvr_driver.h
    if ((Get-FileHash C:\vr\openvr_driver.h).Hash -ne '58b08c7e8e6836605c2bdb2b02459d43b6fe5d9db0c8664ae78d697e8d17a17e') { throw 'Header' }
    Copy-Item test\fixture.cpp C:\vr\fixture.cpp
    Write-Text C:\vr\fixture\driver.vrdrivermanifest '{"alwaysActivate":true,"name":"fixture","directory":"","resourceOnly":false,"hmd_presence":[]}'
    $vs = & 'C:\Program Files (x86)\Microsoft Visual Studio\Installer\vswhere.exe' -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    Write-Text C:\vr\build.cmd "@call ""$vs\VC\Auxiliary\Build\vcvars64.bat"" && cl /nologo /EHsc /MT /LD /O2 /std:c++17 C:\vr\fixture.cpp /Fe:C:\vr\fixture\bin\win64\driver_fixture.dll"
    & C:\vr\build.cmd | Select-Object -Last 2
    if (!(Test-Path C:\vr\fixture\bin\win64\driver_fixture.dll)) { throw 'Fixture' }
}

function Start-Server {
    Start-Process C:\SteamVR\bin\win64\vrserver.exe -ArgumentList '--keepalive'
    $found = Wait-Until 'vrserver runs' { Get-Process vrserver -ErrorAction SilentlyContinue | Select-Object -First 1 }
    Start-Sleep -Seconds 3
    if ($script:client -and !$script:client.HasExited) { $script:client.Kill() }
    $script:client = Start-Process powershell -ArgumentList '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "$env:RUNNER_TEMP\client.ps1" -PassThru -WindowStyle Hidden -RedirectStandardOutput "$env:RUNNER_TEMP\client.txt"
    return $found
}

function Stop-Server {
    if ($client -and !$client.HasExited) { $client.Kill() }
    Get-Process vrmonitor,vrcompositor,vrserver -ErrorAction SilentlyContinue | Stop-Process -Force
    $null = Wait-Until 'SteamVR closed' { !(Get-Process vrserver,vrmonitor,vrcompositor -ErrorAction SilentlyContinue) } 12
}

function Set-Display($percent) {
Add-Type @'
using System;
using System.Runtime.InteropServices;
public static class Display {
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct Mode {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string Name;
        public ushort Spec, Driver, Size, Extra; public uint Fields; public int X, Y; public uint Orientation, Fixed;
        public short Color, Duplex, YRes, TT, Collate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string Form;
        public ushort LogPixels; public uint Bits, Width, Height, Flags, Hz, a, b, c, d, e, f, g, h;
    }
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool EnumDisplaySettingsW(string device, int n, ref Mode m);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int ChangeDisplaySettingsW(ref Mode m, uint flags);
    public static string List() {
        var s = new System.Collections.Generic.SortedSet<string>(); var m = new Mode(); m.Size = (ushort)Marshal.SizeOf(m);
        for (int i = 0; EnumDisplaySettingsW(null, i, ref m); i++) s.Add(m.Width + "x" + m.Height);
        return string.Join(" ", s);
    }
    public static int Set(uint w, uint h) {
        var m = new Mode(); m.Size = (ushort)Marshal.SizeOf(m); EnumDisplaySettingsW(null, -1, ref m);
        m.Width = w; m.Height = h; m.Fields = 0x180000; return ChangeDisplaySettingsW(ref m, 0);
    }
    [StructLayout(LayoutKind.Sequential)] struct Head { public int Type, Size; public uint Low; public int High; public uint Id; }
    [StructLayout(LayoutKind.Sequential)] struct Get { public Head H; public int Min, Now, Max; }
    [StructLayout(LayoutKind.Sequential)] struct Put { public Head H; public int Rel; }
    [DllImport("user32.dll")] static extern int GetDisplayConfigBufferSizes(uint flags, out uint paths, out uint modes);
    [DllImport("user32.dll")] static extern int QueryDisplayConfig(uint flags, ref uint paths, byte[] p, ref uint modes, byte[] m, IntPtr top);
    [DllImport("user32.dll")] static extern int DisplayConfigGetDeviceInfo(ref Get g);
    [DllImport("user32.dll")] static extern int DisplayConfigSetDeviceInfo(ref Put p);
    static readonly int[] Steps = { 100, 125, 150, 175, 200, 225, 250, 300, 350, 400, 450, 500 };
    public static string Scale(int percent) {
        uint np, nm; GetDisplayConfigBufferSizes(2, out np, out nm);
        var p = new byte[np * 72]; var m = new byte[nm * 64];
        int e = QueryDisplayConfig(2, ref np, p, ref nm, m, IntPtr.Zero); if (e != 0 || np == 0) return "query " + e;
        var h = new Head { Low = BitConverter.ToUInt32(p, 0), High = BitConverter.ToInt32(p, 4), Id = BitConverter.ToUInt32(p, 8) };
        var g = new Get { H = h }; g.H.Type = -3; g.H.Size = Marshal.SizeOf(typeof(Get));
        e = DisplayConfigGetDeviceInfo(ref g); if (e != 0) return "get " + e;
        int best = -g.Min, want = Array.IndexOf(Steps, percent);
        var s = new Put { H = h, Rel = want - best }; s.H.Type = -4; s.H.Size = Marshal.SizeOf(typeof(Put));
        if (s.Rel < g.Min || s.Rel > g.Max) return "not offered, at most " + Steps[best + g.Max];
        e = DisplayConfigSetDeviceInfo(ref s); return e == 0 ? "ok" : "set " + e;
    }
    [DllImport("user32.dll")] public static extern uint GetDpiForWindow(IntPtr h);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out AppRect r);
    public struct AppRect { public int Left, Top, Right, Bottom; }
    [StructLayout(LayoutKind.Sequential)] struct Mon { public int Size; public AppRect All, Work; public uint Flags; }
    [DllImport("user32.dll")] static extern IntPtr MonitorFromWindow(IntPtr h, uint f);
    [DllImport("user32.dll")] static extern bool GetMonitorInfoW(IntPtr m, ref Mon i);
    [DllImport("user32.dll")] public static extern IntPtr SetThreadDpiAwarenessContext(IntPtr c);
    public static AppRect Work(IntPtr h) { var i = new Mon(); i.Size = Marshal.SizeOf(i); GetMonitorInfoW(MonitorFromWindow(h, 2), ref i); return i.Work; }
}
'@
$null = [Display]::SetThreadDpiAwarenessContext([IntPtr]-4)
    $script:stage = "Prepare the display at $percent%"
    $resolutions = [Display]::List() -split ' '
    Write-Host "CHECK resolutions $resolutions"
    $change = -1
    foreach ($size in '3840x2160','2560x1600','2560x1440','2048x1536','1920x1440','1920x1200','1600x1200','1920x1080') {
        if ($size -eq '1600x1200' -and $percent -lt 200) { continue }
        if ($size -notin $resolutions) { continue }
        $width,$height = $size -split 'x'
        $change = [Display]::Set($width,$height)
        if (!$change) { break }
    }
    if ($change) { throw "Resolution $change, offered $resolutions" }
    Start-Sleep 1
    $how = [Display]::Scale($percent)
    Write-Host "CHECK display $size at $percent% - $how"
    if ($how -ne 'ok') { throw 'Scale' }
    Start-Sleep 2
}

function Named($name) {
    [AutomationElement]::FromHandle($app.MainWindowHandle).FindFirst([TreeScope]::Descendants, [PropertyCondition]::new([AutomationElement]::NameProperty, $name))
}

function Seed-Room {
    $seed = @{
        id = 'fixture-pc'
        settings = @{ checkUpdates = $false; stationPower = $true; appearance = 'light'; keepRunning = $true }
        powerRoom = @{}
        powerNames = @{}
    }
    foreach ($n in 1,2) {
        $serial = 'LHB-{0:00000000}' -f $n
        $seed.powerRoom[$serial] = 2
        $seed.powerNames[$serial] = @{ generation = 2; number = $n; channel = $n }
    }
    Write-Text "$data\state.json" ($seed | ConvertTo-Json -Depth 5)
}

function Check-Layout($name) {
    $null = [AppWindow]::SetCursorPos(4,4)
    $script:stage = "Capture $name"
    Save-Picture $name
    $win = $app.MainWindowHandle
    $rect = [Display+AppRect]::new()
    if (![Display]::GetWindowRect($win,[ref]$rect)) { throw 'Bounds' }
    $work = [Display]::Work($win)
    $dpi = [Display]::GetDpiForWindow($win)
    $outside = $rect.Left -lt $work.Left -or $rect.Top -lt $work.Top -or $rect.Right -gt $work.Right -or $rect.Bottom -gt $work.Bottom
    $root = [AutomationElement]::FromHandle($win)
    if ($name -match '-connect$') {
        $room = $root.FindFirst([TreeScope]::Descendants,[PropertyCondition]::new([AutomationElement]::ControlTypeProperty,[ControlType]::Image))
        $steps = $root.FindAll([TreeScope]::Descendants,[PropertyCondition]::new([AutomationElement]::ControlTypeProperty,[ControlType]::ListItem))
        $width = $rect.Right - $rect.Left
        $height = $rect.Bottom - $rect.Top
        $right = $false
        $bottom = $false
        if ($room) {
            $b = $room.Current.BoundingRectangle
            $right = $b.X -gt $rect.Left+.25*$width -and $b.Y -lt $rect.Top+.3*$height -and $b.Height -gt .4*$height
        }
        if ($steps.Count -eq 4) {
            $b = $steps[0].Current.BoundingRectangle
            $bottom = $b.X -lt $rect.Left+.25*$width -and $b.Y -gt $rect.Top+.8*$height -and $b.Bottom -le $rect.Bottom -and $b.Width -gt 0
        }
        # Off-screen list items can still be in the automation tree. Check
        # the current step's blue mark in the captured lower left as well.
        $image = [Drawing.Bitmap]::new("$pictures\$name.png")
        $blue = 0
        try {
            for ($y = [int]($image.Height*.89); $y -lt $image.Height-3; $y += 2) {
                for ($x = 5; $x -lt $image.Width*.20; $x += 2) {
                    $pixel = $image.GetPixel($x,$y)
                    if ($pixel.B -gt 150 -and ($pixel.B - $pixel.R) -gt 60) { $blue++ }
                }
            }
        } finally { $image.Dispose() }
        Write-Host "CHECK $name room-right=$right steps=$($steps.Count) lower-left=$bottom blue=$blue"
        if (!$right -or !$bottom -or $blue -lt 3) { $script:issues += "$name columns or steps" }
    }
    $count = 0
    $cut = 0
    foreach ($e in $root.FindAll([TreeScope]::Descendants, [Condition]::TrueCondition)) {
        $item = $e.Current
        if (!$item.Name -or $item.IsOffscreen -or $item.ControlType -notin [ControlType]::Text,[ControlType]::Button,[ControlType]::RadioButton,[ControlType]::CheckBox) { continue }
        $b = $item.BoundingRectangle
        if ($b.IsEmpty) { continue }
        $count++
        if ($b.X -lt $rect.Left-1 -or $b.Y -lt $rect.Top-1 -or $b.Right -gt $rect.Right+1 -or $b.Bottom -gt $rect.Bottom+1 -or $item.Name.EndsWith([string][char]0x2026)) { $cut++ }
    }
    Write-Host "CHECK $name DPI=$dpi outside=$outside labels=$count clipped=$cut"
    if ($dpi -ne 96*$scale/100 -or $outside -or $count -lt 3 -or $cut) { $script:issues += "$name bounds" }
}

function Measure-Rest {
    $script:stage = 'Resting window'
    $null = [AppWindow]::SetForegroundWindow($app.MainWindowHandle)
    Start-Sleep 3
    function Frames { @(Select-String -Path "$env:RUNNER_TEMP\frames.txt" -Pattern 'mygo: frame \d+ took ').Count }
    $previous = Frames
    $app.Refresh()
    $cpu = $app.TotalProcessorTime.TotalMilliseconds
    $clock = [Diagnostics.Stopwatch]::StartNew()
    foreach ($n in 1..10) {
        Start-Sleep 1
        $app.Refresh()
        if ($app.HasExited -or [AppWindow]::GetForegroundWindow() -ne $app.MainWindowHandle) { throw 'The window lost focus or closed' }
    }
    $ms = [math]::Round($app.TotalProcessorTime.TotalMilliseconds - $cpu)
    $elapsed = $clock.ElapsedMilliseconds
    $drawn = (Frames) - $previous
    Write-Host "CHECK idle $elapsed ms, CPU $ms ms, initial frames $previous, idle frames $drawn"
    if (!$previous) { $script:issues += 'No frame counter' }
    elseif ($drawn) { $script:issues += "$drawn frames while resting" }
}

function Read-StationRows {
    $buttons = [PropertyCondition]::new([AutomationElement]::ControlTypeProperty,[ControlType]::Button)
    [AutomationElement]::FromHandle($app.MainWindowHandle).FindAll([TreeScope]::Descendants, $buttons) |
        Where-Object { $_.Current.Name -match '^Station [12](,|$)' }
}

function Show-Stations {
    $null = Wait-Until 'Devices button' { Find 'Devices' } 25
    Press 'Devices'
    $null = Wait-Until 'Both station rows' {
        $rows = @(Read-StationRows)
        $rows.Count -eq 2 -and ($rows[0].Current.Name -split ',')[0] -ne ($rows[1].Current.Name -split ',')[0]
    } 12
    if ($plan.savedDevices) {
        $null = Wait-Until 'Both station states unknown without Bluetooth' {
            $unknown = @(Read-StationRows | Where-Object { $_.Current.Name -match ', Unknown$' })
            $unknown.Count -eq 2 -and (Named 'No Bluetooth detected')
        } 5
        Write-Host 'PASS saved room shows no Bluetooth and both states unknown'
    }
    $text = Get-Texts $app.MainWindowHandle
    if ($text -match 'Turn (all )?(on|off)\b|Turning (on|off)|Asleep') { throw 'Power or unverified state offered without Bluetooth' }
    Write-Host 'PASS both stations, no unusable power actions'
}

function Check-Power {
    $script:stage = 'No Bluetooth adapter'
    if (Get-PnpDevice -Class Bluetooth -PresentOnly -ErrorAction SilentlyContinue) { throw 'This test requires a PC without Bluetooth' }
    Press 'Settings'
    $null = Wait-Until 'No Bluetooth detected' { Named 'No Bluetooth detected' } 10
    Save-Picture 'no-bluetooth'
    $toggle = Wait-Until 'Automatic power setting' {
        $all = [AutomationElement]::FromHandle($app.MainWindowHandle).FindAll([TreeScope]::Descendants,
            [PropertyCondition]::new([AutomationElement]::NameProperty,'Auto base station power'))
        $all | Where-Object { $_.Current.ControlType -ne [ControlType]::Text } | Select-Object -First 1
    } 5
    $clock = [Diagnostics.Stopwatch]::StartNew()
    Click-At $toggle
    $null = Wait-Until 'One press switches automation off' {
        (Get-Content "$data\state.json" -Raw | ConvertFrom-Json).settings.stationPower -eq $false -and (Named 'No Bluetooth detected')
    } 5
    $elapsed = $clock.ElapsedMilliseconds
    Save-Picture 'power-off'
    Write-Host "PASS auto power off in $elapsed ms, no adapter"
    Press 'Done'
    $null = Wait-Until 'Leave settings' { !(Find 'Done') }
    Start-Sleep -Milliseconds 600
    if (!$plan.savedDevices -and (Find 'Devices')) { throw 'Unexpected devices page without Bluetooth or headset' }
    $state = Get-Content "$data\state.json" -Raw | ConvertFrom-Json
    if (@($state.powerRoom.PSObject.Properties).Count -ne 2 -or $state.settings.stationPower) { throw 'Saved room or power setting changed' }
    Write-Host 'PASS two saved stations retained'
}

function Check-Room($scale) {
    $script:issues = @()
    $look = $mode -like 'look*'
    if ($look) { Set-Display $scale }
    Install-App (Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe") $plan.version
    Seed-SteamVR
    Seed-Room
    if ($look) { $env:MYGO_FRAME_STATS = 'all' }
    Open-App 'en'
    $null = Wait-Until 'Install driver page' { Find 'Install driver' }
    if ($look) { Check-Layout "$scale-install" }
    Press 'Install driver'
    $null = Wait-Until 'Driver ready' { (Get-Drivers) -match 'driver-' }
    $null = Wait-Until 'Connect headset' { (Get-Texts $app.MainWindowHandle) -match 'Connect\s+headset' } 12
    if ($look) {
        Check-Layout "$scale-connect"
        Measure-Rest
        Press 'Settings'
        $dark = Wait-Until 'Appearance choices' { Named 'Appearance Dark' }
        Check-Layout "$scale-settings"
        Click-At $dark
        $null = Wait-Until 'Appearance saved' { (Get-Content "$data\state.json" -Raw | ConvertFrom-Json).settings.appearance -eq 'dark' } 6
        Check-Layout "$scale-dark-settings"
        Press 'Done'
        $null = Wait-Until 'Close settings' { !(Find 'Done') }
        Check-Layout "$scale-dark"
    } else { Check-Power }
    $settingsDir = $data
    $suffix = ''
    if (!$plan.savedDevices) {
        # Older builds hide Devices without an adapter or a linked headset.
        # Only the list and the navigation in these builds use the built-in demo.
        Close-App
        $settingsDir = "$env:LOCALAPPDATA\Overlap VR Demo"
        $suffix = '-demo'
        $theme = if ($look) { 'dark' } else { 'light' }
        Write-Text "$settingsDir\state.json" (@{ id = 'fixture-demo'; settings = @{ appearance = $theme } } | ConvertTo-Json)
        Remove-Item Env:MYGO_FRAME_STATS -ErrorAction SilentlyContinue
        Write-Host 'CHECK installed app -demo, simulated devices'
        Open-App 'en' $true
    } else {
        Write-Host 'CHECK ordinary installed app, two saved stations, no adapter'
    }
    Show-Stations
    if ($look) {
        Check-Layout "$scale-dark-devices$suffix"
        Press 'Settings'
        $light = Wait-Until 'Light appearance' { Named 'Appearance Light' }
        Start-Sleep -Milliseconds 600
        Click-At $light
        $null = Wait-Until 'Light appearance saved' { (Get-Content "$settingsDir\state.json" -Raw | ConvertFrom-Json).settings.appearance -eq 'light' } 6
        Show-Stations
        Check-Layout "$scale-devices$suffix"
    } else {
        Save-Picture "devices$suffix"
        $row = @(Read-StationRows)[0]
        $clock = [Diagnostics.Stopwatch]::StartNew()
        Click-At $row
        $null = Wait-Until 'Station details' { Find 'Back' } 5
        $elapsed = $clock.ElapsedMilliseconds
        if ($plan.savedDevices) {
            $null = Wait-Until 'Station detail reports unknown' { Named 'Unknown' } 5
        }
        Save-Picture "station$suffix"
        Press 'Back'
        $null = Wait-Until 'Station list still responsive' { @(Read-StationRows).Count -eq 2 } 5
        if ($plan.savedDevices) {
            $null = Wait-Until 'No adapter after returning to the list' { Named 'No Bluetooth detected' } 5
        }
        Write-Host "PASS station$suffix details in $elapsed ms, back to the two stations"
    }
    Close-App
    $script:stage = 'Window checks'
    if ($issues) { throw ($issues -join ', ') }
}

function Check-Update($running) {
    $script:stage = 'Public Windows update for this version'
    $manifest = Invoke-RestMethod "https://github.com/$env:GITHUB_REPOSITORY/releases/latest/download/update-windows-amd64.json" -UseBasicParsing -TimeoutSec 20
    if ($manifest.version -ne $plan.version -or !$manifest.signature2 -or !$manifest.url) { throw 'Public release or archive signature missing' }
    if ($running) { Install-SteamVR }
    Prepare-Previous $running
    $old = $app
    $installedPath = $old.Path
    $script:stage = 'Write in the installation folder'
    $probe = Join-Path (Split-Path $installedPath) ([IO.Path]::GetRandomFileName())
    $file = [IO.File]::Open($probe,'CreateNew','Write','None')
    try { $file.WriteByte(1) } finally { $file.Dispose(); [IO.File]::Delete($probe) }
    Write-Host 'PASS created, wrote and deleted a file in the installation folder'
    $driver = @(Get-Drivers)[0]
    $dll = "$driver\bin\win64\driver_overlap.dll"
    $driverHash = (Get-FileHash $dll).Hash
    $log = "$data\log.txt"
    $before = 0
    try {
        if ($running) {
            $server = Start-Server
            $null = Wait-Until 'The old app sees SteamVR' { Select-String -Path $log -SimpleMatch 'SteamVR connected' -Quiet } 35
            $before = @(Select-String -Path $log -SimpleMatch 'SteamVR connected').Count
        } elseif (Get-Process vrserver -ErrorAction SilentlyContinue) { throw 'Unexpected SteamVR session' }
        $button = Wait-Until 'The public app offers the update' { Find 'Update' } 45
        Save-Picture 'offered'
        $null = [AppWindow]::SetForegroundWindow($old.MainWindowHandle)
        $at = $button.Current.BoundingRectangle
        $null = [AppWindow]::SetCursorPos([int]($at.X + $at.Width/2), [int]($at.Y + $at.Height/2))
        Start-Sleep -Milliseconds 650
        Save-Picture 'news'
        $script:stage = 'Read the expanded release notes'
        $words = (Get-Texts $old.MainWindowHandle) -replace '[\s\u2060]',''
        $notes = @($manifest.news.en)
        $shown = @($notes | Where-Object { $words.Contains(($_ -replace '[\s\u2060]','')) }).Count
        Write-Host "CHECK news shown=$shown expected=$($notes.Count)"
        Press 'Update'
        $script:stage = 'The previous app ends after the download'
        if (!$old.WaitForExit(60000) -or $old.ExitCode -ne 0) { throw 'Exit' }
        $app = Wait-Until 'The new version opens by itself' {
            Get-Process Overlap -ErrorAction SilentlyContinue | Where-Object { $_.Id -ne $old.Id -and $_.MainWindowHandle.ToInt64() } | Select-Object -First 1
        } 30
        if ([Diagnostics.FileVersionInfo]::GetVersionInfo($app.Path).ProductVersion -ne $plan.version) { throw 'Version' }
        Check-Next
        if ($app.Path -ne $installedPath) { throw 'Installation path changed' }
        $exeHash = (Get-FileHash $app.Path -Algorithm SHA256).Hash
        Write-Host "CHECK updated exe SHA256=$exeHash"
        if ($plan.exeHash -and $exeHash -ne $plan.exeHash) { throw 'Unexpected binary after update' }
        if (@(Get-Drivers)[0] -ne $driver -or (Get-FileHash $dll).Hash -ne $driverHash) { throw 'Unchanged driver replaced' }
        $state = Get-Content "$data\state.json" -Raw | ConvertFrom-Json
        if ($state.headsets.Count -ne 1 -or $state.headsets[0].name -ne 'Fixture' -or !$state.settings.checkUpdates -or
            !$state.settings.keepRunning -or !$state.settings.withSteamVR) { throw 'Lost a saved preference or pairing' }
        Write-Host 'PASS same installed path, driver DLL, four settings, PC and paired headset record'
        if ($running) {
            $null = Wait-Until 'The new app reconnects to the same session' {
                if ($server.HasExited) { throw 'SteamVR ended' }
                @(Select-String -Path $log -SimpleMatch 'SteamVR connected').Count -gt $before
            } 20
        } elseif (Get-Process vrserver -ErrorAction SilentlyContinue) { throw 'Started SteamVR' }
        $null = [AppWindow]::SetCursorPos(5,5)
        Start-Sleep -Seconds 3
        Save-Picture 'after-update'
        Press 'Settings'
        $null = Wait-Until 'Pairing is visible in Settings' { (Get-Texts $app.MainWindowHandle) -match 'Paired headsets' } 8
        Save-Picture 'after-settings'
        if (@(Get-Process Overlap).Count -ne 1) { throw 'More than one app after relaunch' }
        if (!$notes.Count -or $shown -ne $notes.Count) { throw 'Release notes not shown in full' }
        Write-Host "PASS in-app update $($plan.previous) to $($plan.version), SteamVR running=$running, driver retained"
        Close-App
    } finally {
        $failedAt = $script:stage
        if ($running) { Stop-Server }
        $script:stage = $failedAt
    }
}

try {
    if ($env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or (Test-Path $entry) -or (Test-Path $data)) { throw 'Use a fresh runner' }
    Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes, WindowsBase, System.Drawing
    Add-Type @'
using System;
using System.Runtime.InteropServices;
public static class AppWindow {
    public struct Rect { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")] public static extern bool GetClientRect(IntPtr hwnd, out Rect bounds);
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern int GetWindowThreadProcessId(IntPtr hwnd, out int process);
    [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr hwnd);
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hwnd, int how);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hwnd);
    [DllImport("user32.dll")] public static extern void mouse_event(uint flags, int x, int y, uint data, IntPtr extra);
    [DllImport("ntdll.dll")] public static extern int NtSuspendProcess(IntPtr process);
    [DllImport("ntdll.dll")] public static extern int NtResumeProcess(IntPtr process);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern IntPtr FindWindowEx(IntPtr parent, IntPtr after, string cls, string title);
    [DllImport("user32.dll")] static extern IntPtr SendMessageW(IntPtr h, uint msg, IntPtr wp, IntPtr lp);
    [DllImport("user32.dll")] public static extern int GetMenuItemCount(IntPtr menu);
    [DllImport("user32.dll")] static extern uint GetMenuState(IntPtr menu, uint index, uint flags);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern int GetMenuString(IntPtr menu, uint index, System.Text.StringBuilder s, int size, uint flags);
    [DllImport("user32.dll")] static extern bool GetMenuItemRect(IntPtr owner, IntPtr menu, uint item, out Rect r);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out Rect r);
    public static IntPtr Popup(int pid) {
        IntPtr h = MenuWindow(pid);
        return h == IntPtr.Zero ? h : SendMessageW(h, 0x1e1, IntPtr.Zero, IntPtr.Zero);
    }
    public static bool Matches(IntPtr menu, uint pos, string item) {
        bool disabled = item.StartsWith("(");
        var label = new System.Text.StringBuilder(128);
        GetMenuString(menu,pos,label,label.Capacity,0x400);
        return label.ToString() == item.Trim('(',')') && ((GetMenuState(menu,pos,0x400) & 3) != 0) == disabled;
    }
    public static IntPtr MenuWindow(int pid) {
        IntPtr h = IntPtr.Zero;
        while ((h = FindWindowEx(IntPtr.Zero, h, "#32768", null)) != IntPtr.Zero) {
            int owner;
            GetWindowThreadProcessId(h, out owner);
            if (owner == pid) return h;
        }
        return IntPtr.Zero;
    }
    // Owner-drawn menu items may not be exposed to UI Automation.
    public static bool Tray(IntPtr menu) {
        const uint byPosition = 0x400, separator = 0x800;
        int count = GetMenuItemCount(menu);
        var open = new System.Text.StringBuilder(128);
        var quit = new System.Text.StringBuilder(128);
        GetMenuString(menu, 0, open, open.Capacity, byPosition);
        GetMenuString(menu, 2, quit, quit.Capacity, byPosition);
        uint a = GetMenuState(menu, 0, byPosition), b = GetMenuState(menu, 1, byPosition), c = GetMenuState(menu, 2, byPosition);
        Console.WriteLine("CHECK menu count={0}, types={1:x},{2:x},{3:x}, lengths={4},{5}", count, a,b,c,open.Length,quit.Length);
        return count == 3 && open.ToString() == "Open Overlap" && quit.ToString() == "Quit" &&
            (a & (separator|3)) == 0 && (b & separator) != 0 && (c & (separator|3)) == 0;
    }
    public static bool PointAtOpen(IntPtr menu) {
        Rect r;
        return GetMenuItemRect(IntPtr.Zero,menu,0,out r) && SetCursorPos((r.Left+r.Right)/2,(r.Top+r.Bottom)/2);
    }
    [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr hwnd, IntPtr dc, uint flags);
}
'@
    $null = New-Item -ItemType Directory -Force $pictures
    if ($mode -in 'beside','steamvr','steamvr-30','update-steamvr','lock-active','lock-upgrade-active') { Start-Download }
    switch ($mode) {
        'go-power' {
            . .\test\power.ps1
            Test-PowerSuite
            exit 0
        }
        { $_ -in 'rollback-134','rollback-135' } {
            . .\test\power.ps1
            Test-ReturnToPrevious $(if ($mode -eq 'rollback-134') { '0.13.4' } else { '0.13.5' })
        }
        'go-rows' {
            $probe = Get-Package 'test-window-checks' 'rows.test.exe'
            if ((Get-FileHash $probe).Hash -ne $plan.rowsHash) { throw 'Counter digest' }
            $stage = 'Check the timing of texture reads'
            foreach ($method in 'immediate','delay','producer') {
                $env:TEXTURE_MODE = $method
                foreach ($i in 1..3) {
                    $result = & $probe '-test.run=^TestRowProbe$' '-test.count=1' '-test.v' '-test.timeout=45s' 2>&1
                    $code = $LASTEXITCODE
                    $counters = @($result | Where-Object { $_ -match '^COUNT [0-9a-z_ =]+$' })
                    foreach ($line in $counters) { Write-Host "CHECK $method $i $line" }
                    if ($code -or !($counters -match 'good=')) { throw "Missing counts $code" }
                }
            }
            exit 0
        }
        'go-compare' {
            $control = Get-Package 'test-window-checks' 'control.test.exe'
            if ((Get-FileHash $control).Hash -ne $plan.controlHash) { throw 'Control digest' }
            $zip = Get-Package 'test-window-checks' 'windows-checks.zip'
            if ((Get-FileHash $zip).Hash -ne $plan.testsHash) { throw 'Test digest' }
            $dir = "$env:RUNNER_TEMP\checks"
            Expand-Archive $zip $dir
            $stage = 'Same desktop comparison'
            $mismatch = 0
            foreach ($i in 1..3) {
                foreach ($version in 'baseline','candidate') {
                    $testExe = if ($version -eq 'baseline') { $control } else { "$dir\steamvr.test.exe" }
                    $result = & $testExe '-test.run=^TestDashboardSharedTexture$' '-test.count=1' '-test.v' '-test.timeout=45s' 2>&1
                    $code = $LASTEXITCODE
                    $detail = [regex]::Match(($result -join ' '),'differs on row \d+|0x[0-9a-fA-F]+').Value
                    if (!$code -and !($result -match '--- PASS: TestDashboardSharedTexture ')) { throw 'No test' }
                    Write-Host "CHECK $version $i exit=$code $detail"
                    if ($code) { $mismatch++ }
                }
            }
            if ($mismatch) { throw "$mismatch failures in six independent processes" }
            exit 0
        }
        { $_ -in 'go-texture','go-panel' } {
            $zip = Get-Package 'test-window-checks' 'windows-checks.zip'
            if ((Get-FileHash $zip).Hash -ne $plan.testsHash) { throw 'Test binary digest' }
            $dir = "$env:RUNNER_TEMP\checks"
            Expand-Archive $zip $dir
            $tests = if ($mode -eq 'go-panel') { 'TestPanelReopensAfterServerLossWithoutQuit' } else { 'TestScreen','TestDashboardSharedTexture' }
            $file = if ($mode -eq 'go-panel') { 'window.test.exe' } else { 'steamvr.test.exe' }
            $stage = $mode
            foreach ($test in $tests) {
                $result = & "$dir\$file" "-test.run=^$test$" '-test.count=1' '-test.v' '-test.timeout=45s' 2>&1
                if ($LASTEXITCODE -ne 0 -or !($result -match "--- PASS: $test ")) {
                    $codes = [regex]::Matches(($result -join ' '),'0x[0-9a-fA-F]+|HRESULT -?[0-9]+|_test\.go:[0-9]+|round [0-9]+|frame [0-9]+|[0-9]+ clears|[0-9]+ registrations|differs on row [0-9]+|panic: [a-zA-Z ]+|OpenSharedResource|CreateTexture2D|Map:|bind|GetSharedHandle|SetOverlayTexture|ClearOverlayTexture') |
                        ForEach-Object { $_.Value } | Select-Object -First 10
                    throw "$test exit $LASTEXITCODE stage $($codes -join ',')"
                }
                Write-Host "PASS $test"
            }
            exit 0
        }
        { $_ -in 'lock-readonly','lock-acl','lock-active','lock-upgrade-active' } {
            . .\test\locks.ps1
            if ($mode -like '*active') { Check-Running ($mode -eq 'lock-upgrade-active') }
            else { Check-Access ($mode -eq 'lock-readonly') }
        }
        { $_ -match '^lock-(install|renew|repair|control)-(1|5|30)$' } {
            . .\test\locks.ps1
            $parts = $mode -split '-'
            Check-Lock $parts[1] $parts[2]
        }
        'hidden-server' {
            # Windows PowerShell 5.1 on a fresh, English Windows runner.
            if (Get-Process vrserver,vrmonitor,vrcompositor,StationTool -ErrorAction SilentlyContinue) {
                throw 'A real VR session or a test utility is already running'
            }
            $fixture = (New-Item -ItemType Directory "$env:RUNNER_TEMP\fake-vr").FullName
            $utility = "$fixture\StationTool.exe"
            $setup = Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe"
            Add-Type -OutputType WindowsApplication -OutputAssembly $utility -ReferencedAssemblies System,System.Windows.Forms -TypeDefinition @'
using System;
using System.Diagnostics;
using System.IO;
using System.Threading;
using System.Windows.Forms;
public class StationTool {
    static void Main(string[] args) {
        string root = AppDomain.CurrentDomain.BaseDirectory;
        string stop = Path.Combine(root, args.Length == 0 ? "stop-utility" : "stop-server");
        if (args.Length == 0) {
            var server = Process.Start(new ProcessStartInfo(Path.Combine(root, "vrserver.exe"), "server") {
                UseShellExecute = false, CreateNoWindow = true
            });
            File.WriteAllText(Path.Combine(root, "server.pid"), server.Id.ToString());
        }
        string show = Path.Combine(root, "show-window");
        for (int i = 0; i < 4200 && !File.Exists(stop); ++i) {
            if (args.Length != 0 && File.Exists(show)) {
                File.Delete(show);
                MessageBox.Show("Test server", "SteamVR");
            }
            Thread.Sleep(100);
        }
    }
}
'@
            Copy-Item $utility "$fixture\vrserver.exe"
            Add-Type @'
using System;
using System.Runtime.InteropServices;
public static class SetupWindow {
    [DllImport("user32.dll")] public static extern IntPtr GetLastActivePopup(IntPtr owner);
    [DllImport("user32.dll")] public static extern IntPtr GetDlgItem(IntPtr dialog, int id);
    [DllImport("user32.dll")] public static extern bool PostMessageW(IntPtr button, uint msg, IntPtr w, IntPtr l);
}
'@
            function Click-Setup($window, $number) {
                $button = [SetupWindow]::GetDlgItem($window, $number)
                if (!$button.ToInt64() -or ![SetupWindow]::PostMessageW($button, 0xf5, [IntPtr]::Zero, [IntPtr]::Zero)) {
                    throw "Cannot click dialog button $number"
                }
            }
            function Check-Refusal($kind) {
                # _?= keeps the actual uninstaller in the process that we wait for.
                $legacy = $kind -eq 'legacy'
                if ($legacy) {
                    $run = Start-Process $setup -PassThru
                    $label = 'Install'
                } else {
                    Copy-Item "$($info.InstallLocation)\Uninstall.exe" "$fixture\uninstall.exe" -Force
                    $run = Start-Process "$fixture\uninstall.exe" -ArgumentList "_?=$($info.InstallLocation)" -PassThru
                    $label = 'Uninstall'
                }
                # The first page of the wizard. Button 1 is the one that starts the work.
                $owner = Wait-Until "$kind - $label" {
                    $run.Refresh()
                    if ($run.HasExited) { throw "The wizard ended with $($run.ExitCode)" }
                    $h = $run.MainWindowHandle
                    if ($h.ToInt64() -and [SetupWindow]::GetDlgItem($h, 1).ToInt64()) { $h }
                }
                Click-Setup $owner 1
                $popup = Wait-Until "$kind - refusal dialog" {
                    if ($run.HasExited) { throw 'Unexpected exit' }
                    $h = [SetupWindow]::GetLastActivePopup($owner)
                    if ($h.ToInt64() -and $h -ne $owner) { $h }
                } 45
                $text = Wait-Until "$kind - read dialog" {
                    $box = [AutomationElement]::FromHandle($popup)
                    $names = $box.FindAll([TreeScope]::Descendants, [Condition]::TrueCondition) | ForEach-Object { $_.Current.Name }
                    if ($names -match 'SteamVR') { $names -join ' ' }
                }
                if ($kind -eq 'visible') {
                    if ($text -notmatch 'If SteamVR is running' -or $text -match 'vrserver|StationTool') { throw 'Visible message' }
                } elseif ($legacy) {
                    # The old uninstaller gives no reason.
                    if ($text -notmatch 'If you see no SteamVR window, end vrserver.exe in Task Manager' -or $text -match 'Started by') { throw 'Legacy message' }
                } else {
                    if ($text -notmatch 'running in the background' -or $text -notmatch 'vrserver.exe in Task Manager') { throw 'Missing background guidance' }
                    if (($text -match 'Started by StationTool\.exe') -ne ($kind -ne 'orphan')) { throw 'Wrong launcher' }
                    if ($kind -eq 'orphan' -and $text -match 'Started by') { throw 'Invented launcher' }
                }
                # The only button of a message box has number 2, as Cancel has.
                Click-Setup $popup 2
                if (!$run.WaitForExit(2000)) {
                    $null = $run.CloseMainWindow()
                    if (!$run.WaitForExit(8000)) { throw 'Installer did not close' }
                }
                if (($run.ExitCode -eq 0) -or !(Test-Path $entry) -or !(Test-Path $exe) -or $server.HasExited) {
                    throw 'Refusal changed the installation or stopped the server'
                }
                Write-Host "PASS $kind refusal"
            }

            $tool = Start-Process $utility -PassThru
            try {
                $server = Wait-Until 'Utility starts the windowless server' {
                    $child = Get-Process vrserver -ErrorAction SilentlyContinue
                    if ($child -and (Test-Path "$fixture\server.pid") -and
                        $child.Id -eq [int](Get-Content "$fixture\server.pid" -Raw) -and
                        $child.Path -eq "$fixture\vrserver.exe" -and !$child.MainWindowHandle.ToInt64()) { $child }
                }
                Install-App $setup $plan.version
                $null = New-Item -ItemType Directory -Force "$data\steamvr"
                Remove-App
                if ($tool.HasExited -or $server.HasExited) { throw 'Clean install or empty uninstall stopped a process' }

                Seed-SteamVR
                Install-App $setup $plan.version
                Open-App 'en'
                Press 'Install driver'
                $null = Wait-Until 'Register the driver' { (Get-Drivers) -match 'driver-' }
                $null = Wait-Until 'Hidden server action' { Find 'End SteamVR' }
                $null = Wait-Until 'Verified launcher in the app' { Find 'Started by StationTool.exe' ([ControlType]::Text) }
                Save-Picture 'background-launcher'
                Close-App
                Check-Refusal 'hidden'

                # No monitor process. The server itself owns a visible window.
                Write-Text "$fixture\show-window" ''
                $null = Wait-Until 'Server window' { $server.Refresh(); $server.MainWindowHandle.ToInt64() }
                try {
                    Check-Refusal 'visible'
                    Open-App 'en'
                    $null = Wait-Until 'Visible session' {
                        $root = [AutomationElement]::FromHandle($app.MainWindowHandle)
                        $root.FindFirst([TreeScope]::Descendants, [PropertyCondition]::new([AutomationElement]::NameProperty, 'SteamVR restart required'))
                    }
                    if (Find 'End SteamVR') { throw 'Offered to end a visible session' }
                    Close-App
                } finally {
                    $null = $server.CloseMainWindow()
                    $null = Wait-Until 'Server window closed' { $server.Refresh(); !$server.MainWindowHandle.ToInt64() }
                }
                if ($tool.HasExited -or $server.HasExited) { throw 'An unrelated process was stopped' }

                Write-Text "$fixture\stop-utility" ''
                if (!$tool.WaitForExit(5000)) { throw 'Utility did not stop' }
                Check-Refusal 'orphan'
                Open-App 'en'
                $null = Wait-Until 'Hidden server after the launcher exited' { Find 'End SteamVR' }
                if (Find 'Started by StationTool.exe' ([ControlType]::Text)) { throw 'Stale launcher in the app' }
                Save-Picture 'background-orphan'
                Close-App
            } finally {
                Write-Text "$fixture\stop-utility" ''
                Write-Text "$fixture\stop-server" ''
                if (!$tool.WaitForExit(5000) -or ($server -and !$server.WaitForExit(5000))) { throw 'Fixture did not stop' }
            }
            Install-App $setup $plan.version
        }
        'fresh' {
            Install-App (Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe") $plan.version
            Seed-SteamVR
            foreach ($x in @('en', 'Settings'), @('zh-Hans', "$([char]0x8BBE)$([char]0x7F6E)"), @('zh-Hant', "$([char]0x8A2D)$([char]0x5B9A)"), @('ja', "$([char]0x8A2D)$([char]0x5B9A)"), @('ko', "$([char]0xC124)$([char]0xC815)")) {
                foreach ($look in 'light', 'dark') {
                    Write-Text "$data\state.json" "{`"id`":`"test-id`",`"settings`":{`"appearance`":`"$look`"},`"headsets`":[{`"id`":`"aaaa-1111`",`"name`":`"One`"},{`"id`":`"bbbb-2222`",`"name`":`"Two`"}]}"
                    Open-App $x[0]
                    $null = Wait-Until "Settings in $($x[0])" { Find $x[1] }
                    Save-Picture "$($x[0])-$look-home"
                    Click-Mouse $x[1]
                    Save-Picture "$($x[0])-$look-settings"
                    $null = [AppWindow]::SetCursorPos(5, 5)
                    Save-Picture "$($x[0])-$look-settings-away"
                    Close-App
                }
            }
            Write-Host 'PASS five languages, two looks'
            # An earlier version could save a smaller window.
            Get-ChildItem "$env:APPDATA\Overlap VR", "$env:LOCALAPPDATA\Overlap VR" -Filter 'window-state*.json' -Recurse -ErrorAction SilentlyContinue | ForEach-Object {
                $small = (Get-Content $_.FullName -Raw) -replace '("width":\s*)\d+', '${1}822' -replace '("height":\s*)\d+', '${1}582'
                Write-Text $_.FullName $small
            }
            Open-App 'en'
            Check-Alone 7
            Press 'Install driver'
            $null = Wait-Until 'Register the driver' { (Get-Drivers) -match 'driver-' }
            Write-Host 'PASS driver'
            Close-App
        }
        'installer' {
            Prepare-Previous
            $old = $app
            Install-App (Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe") $plan.version
            $stage = 'The installer closes the previous app'
            if (!$old.WaitForExit(10000)) { throw 'Still open' }
            Open-App 'en'
            Check-Alone 7
            Check-Next
            Save-Picture 'after-installer'
            Close-App
        }
        'photo' {
            # The separate menu fixture has the same popup and a fixed table of states.
            $zip = Get-Package 'test-tray-photo' 'tray-photo.zip'
            if ((Get-FileHash $zip).Hash -ne $plan.photoHash) { throw 'Menu fixture digest' }
            $stage = 'Five languages of the menu fixture'
            $dir = "$env:RUNNER_TEMP\tray-photo"
            Expand-Archive $zip $dir
            # A popup opens by the notification icon. Use its actual rectangle,
            # which need not be near the mouse or even the center of the display.
            $table = Get-Content "$dir\tray.tsv" -Encoding UTF8
            foreach ($lang in 'zh-Hans','zh-Hant','en','ja','ko') {
                $states = @('none','unknown','on','asleep','waking','sleeping','play')
                if ($lang -eq 'zh-Hans') { $states += 'play.dark' }
                foreach ($state in $states) {
                    $stage = "Menu $lang $state"
                    $argsForMenu = @('tray.tsv',$lang) + ($state -split '\.')
                    $null = [AppWindow]::SetCursorPos(5,5)
                    $tool = Start-Process "$dir\traymenu.exe" -WorkingDirectory $dir -ArgumentList $argsForMenu -PassThru
                    try {
                        $window = Wait-Until $stage {
                            if ($tool.HasExited) { throw 'Menu fixture exited' }
                            $hwnd = [AppWindow]::MenuWindow($tool.Id)
                            if ($hwnd.ToInt64()) { $hwnd }
                        } 6
                        Start-Sleep -Milliseconds 400
                        $menu = [AppWindow]::Popup($tool.Id)
                        $count = [AppWindow]::GetMenuItemCount($menu)
                        if ($state -eq 'none') {
                            if ($count -ne 3) { throw 'Unexpected station entries' }
                        } else {
                            $prefix = "$lang" + [char]9 + $argsForMenu[2] + [char]9
                            $cells = ($table | Where-Object { $_.StartsWith($prefix) }) -split '\t'
                            if ($count -ne 6 -or $cells.Count -ne 4 -or ![AppWindow]::Matches($menu,2,$cells[2]) -or ![AppWindow]::Matches($menu,3,$cells[3])) { throw 'Station label or disabled state' }
                        }
                        $r = [AppWindow+Rect]::new()
                        if (![AppWindow]::GetWindowRect($window,[ref]$r)) { throw 'Menu bounds' }
                        $image = [Drawing.Bitmap]::new(($r.Right-$r.Left),($r.Bottom-$r.Top))
                        $g = [Drawing.Graphics]::FromImage($image)
                        try {
                            $g.CopyFromScreen($r.Left,$r.Top,0,0,$image.Size)
                            $image.Save("$pictures\$lang.$state.png", [Drawing.Imaging.ImageFormat]::Png)
                        } finally { $g.Dispose(); $image.Dispose() }
                    } finally {
                        if (!$tool.HasExited) { $tool.Kill(); $null = $tool.WaitForExit(3000) }
                    }
                }
                Write-Host "PASS $lang $($states.Count) native menus, text and enabled states"
            }
            exit 0
        }
        { $_ -match '^look-(zh|ja)(-150)?$' } {
            . .\test\languages.ps1
            $lang = if ($mode -like 'look-zh*') { 'zh-Hans' } else { 'ja' }
            $scale = if ($mode -like '*-150') { 150 } else { 100 }
            Check-Language $lang $scale
        }
        'look' { Check-Room 100 }
        'look-150' { Check-Room 150 }
        'look-200' { Check-Room 200 }
        'power' { Check-Room 100 }
        'update' { Check-Update $false }
        'update-steamvr' { Check-Update $true }
        'tray' {
            Install-App (Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe") $plan.version
            Seed-SteamVR
            Seed-Room
            Open-App 'en'
            Press 'Settings'
            $null = Wait-Until 'No Bluetooth detected' { Named 'No Bluetooth detected' } 10
            Save-Picture 'tray-no-adapter'
            Press 'Done'
            Add-Type -OutputType WindowsApplication -OutputAssembly "$env:RUNNER_TEMP\Cover.exe" -ReferencedAssemblies System,System.Drawing,System.Windows.Forms -TypeDefinition @'
using System.Windows.Forms;
public class Cover { static void Main() { Application.Run(new Form { Text = "Cover", WindowState = FormWindowState.Maximized }); } }
'@
            $cover = Start-Process "$env:RUNNER_TEMP\Cover.exe" -PassThru
            $null = Wait-Until 'The covering window' { $cover.Refresh(); $cover.MainWindowHandle.ToInt64() }
            $wrong = @()
            foreach ($case in 'covered menu', 'covered left', 'minimized left', 'closed left', 'minimized left', 'covered left', 'minimized menu', 'closed left') {
                $state, $how = $case -split ' '
                $app.Refresh()
                if ($state -eq 'minimized') { $null = [AppWindow]::ShowWindow($app.MainWindowHandle, 6) }
                if ($state -eq 'closed') { $null = $app.CloseMainWindow() }
                Start-Sleep -Milliseconds 500
                # Its title bar: the app can be in front of the rest.
                $null = [AppWindow]::SetCursorPos(200, 8)
                [AppWindow]::mouse_event(2, 0, 0, 0, [IntPtr]::Zero)
                [AppWindow]::mouse_event(4, 0, 0, 0, [IntPtr]::Zero)
                $null = Wait-Until "$case - another window in front" { (Get-Front) -eq 'Cover' }
                # The panel of hidden icons closes with the click on the other window. An icon found in it before that is gone.
                Start-Sleep -Milliseconds 1200
                $icon = Get-TrayIcon
                Start-Sleep -Milliseconds 500
                Click-At $icon ($how -eq 'menu')
                if ($how -eq 'menu') {
                    Start-Sleep -Milliseconds 600
                    $popup = [AppWindow]::Popup($app.Id)
                    Save-Screen "menu-$state"
                    if (!$popup.ToInt64() -or ![AppWindow]::Tray($popup)) {
                        $wrong += "$case (wrong menu without Bluetooth)"
                    } else { Write-Host 'PASS open, separator, quit without Bluetooth' }
                    if (!$popup.ToInt64() -or ![AppWindow]::PointAtOpen($popup)) { continue }
                    Start-Sleep -Milliseconds 180
                    [AppWindow]::mouse_event(2, 0, 0, 0, [IntPtr]::Zero)
                    Start-Sleep -Milliseconds 60
                    [AppWindow]::mouse_event(4, 0, 0, 0, [IntPtr]::Zero)
                }
                $clock = [Diagnostics.Stopwatch]::StartNew()
                while ((Get-Front) -ne 'Overlap' -and $clock.Elapsed.TotalSeconds -lt 3) { Start-Sleep -Milliseconds 30 }
                $took = [int]$clock.Elapsed.TotalMilliseconds
                Start-Sleep -Milliseconds 700
                $front = Get-Front
                Save-Screen "tray-$state-$how"
                if ($front -eq 'Overlap') { Write-Host "PASS $case - in front after $took ms" } else {
                    Write-Host "::warning::$case - $front stays in front"
                    $wrong += $case
                    # The next case starts from an open window.
                    $app.Refresh()
                    if (!$app.MainWindowHandle.ToInt64()) { $null = Start-Process $exe }
                    elseif ([AppWindow]::IsIconic($app.MainWindowHandle)) { $null = [AppWindow]::ShowWindow($app.MainWindowHandle, 9) }
                    Start-Sleep -Seconds 1
                }
            }
            $cover.Kill()
            Close-App
            $stage = 'Bring the window to the front from the tray'
            if ($wrong) { throw "Not in front: $($wrong -join ', ')" }
        }
        'beside' {
            # Another driver that patches the pose function must not end SteamVR, also after an update that brings new driver files.
            # 0.13.4 through 0.13.6 hold the same driver, and the app leaves an unchanged driver alone.
            $before = '0.13.3'
            $run = Start-Process (Get-Package "v$before" "Overlap-VR-$before-setup.exe") -ArgumentList '/S' -PassThru
            if (!$run.WaitForExit(90000) -or $run.ExitCode) { throw "Exit code $($run.ExitCode)" }
            $exe = "$env:LOCALAPPDATA\Programs\Overlap VR\Overlap.exe"
            Install-SteamVR
            Initialize-Runtime 'fixture'
            Open-App 'en'
            Press 'Install driver'
            $null = Wait-Until 'Register the previous driver' { (Get-Drivers) -match 'driver-' }
            Copy-Item @(Get-Drivers)[0] C:\vr\previous -Recurse
            Close-App
            # The app before 1.0.0 is removed by hand. It has its own entry in Windows Settings.
            $run = Start-Process (Join-Path (Split-Path $exe) 'Uninstall.exe') -ArgumentList '/S' -PassThru
            if (!$run.WaitForExit(60000)) { throw 'Uninstall' }
            $null = Wait-Until 'The previous app is gone' { !(Test-Path $exe) -and !(Get-Process Overlap -ErrorAction SilentlyContinue) } 45
            if (@(Get-Drivers) -match 'driver-') { throw 'The previous driver is still registered' }
            Install-App (Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe") $plan.version
            Open-App 'en'
            Press 'Install driver'
            $null = Wait-Until 'Register the new driver' { (Get-Drivers) -match "driver-$([regex]::Escape($plan.version))$" }
            Close-App
            # As if the user had switched the add-on off in SteamVR.
            $settings = 'C:\vr\config\steamvr.vrsettings'
            $all = Get-Content $settings -Raw | ConvertFrom-Json
            $all | Add-Member -Force -MemberType NoteProperty -Name driver_overlap -Value @{ enable = $false }
            Write-Text $settings ($all | ConvertTo-Json)
            Open-App 'en'
            $new = @(Get-Drivers)[0]
            if ((Get-FileHash "$new\bin\win64\driver_overlap.dll").Hash -eq (Get-FileHash C:\vr\previous\bin\win64\driver_overlap.dll).Hash) { throw 'The driver is still the previous one' }
            Write-Host "PASS the app registered $(Split-Path $new -Leaf)"
            if ((Get-Content $settings -Raw | ConvertFrom-Json).driver_overlap.enable -ne $false) { throw 'The app switched the add-on on' }
            $null = Wait-Until 'Offer to turn the driver on' { Find 'Turn on driver' }
            Save-Picture 'driver-off'
            Press 'Turn on driver'
            $null = Wait-Until 'The driver is on again' { (Get-Content $settings -Raw | ConvertFrom-Json).driver_overlap.enable -ne $false }
            Write-Host 'PASS an add-on that was off stays off until the user turns it on'
            Close-App
            Build-Fixture
            $stage = 'Get Space Calibrator'
            Invoke-WebRequest https://github.com/hyblocker/OpenVR-SpaceCalibrator/releases/download/v1.5.1/SpaceCalibrator-Installer-v1.5.1.exe -UseBasicParsing -OutFile C:\vr\sc.exe
            if ((Get-FileHash C:\vr\sc.exe).Hash -ne '38381dde51a809c94b0e8f012b339d360a8ebde6dacb947c27b40c0a9182f66e') { throw 'Calibrator' }
            & 7z x C:\vr\sc.exe -oC:\vr\sc -y | Select-Object -Last 1
            $other = (Get-ChildItem C:\vr\sc -Recurse -Filter 'driver_*.dll' | Select-Object -First 1).Directory.Parent.Parent.FullName
            $wrong = @()
            # The previous driver of the last round shows that this test can see the failure.
            foreach ($round in @{ name = 'new driver, first start'; dir = $new }, @{ name = 'new driver, second start'; dir = $new }, @{ name = 'previous driver'; dir = 'C:\vr\previous' }) {
                $stage = $round.name
                Write-Paths @($other, 'C:\vr\fixture', $round.dir)
                Remove-Item C:\vr\counts.txt, C:\vr\logs\vrserver.txt -ErrorAction SilentlyContinue
                $server = Start-Process C:\SteamVR\bin\win64\vrserver.exe -ArgumentList '--keepalive' -PassThru
                $null = $server.Handle
                Start-Sleep 3
                $client = Start-Process powershell -ArgumentList '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', "$env:RUNNER_TEMP\client.ps1" -PassThru -WindowStyle Hidden
                $ended = $server.WaitForExit(35000)
                $text = Get-Content C:\vr\logs\vrserver.txt -ErrorAction SilentlyContinue
                $loaded = @($text | Select-String 'Loaded server driver (overlap|01spacecalibrator|fixture) ').Count
                $fault = @($text | Select-String 'Exception c0').Count
                $line = "$($round.name): drivers $loaded, ended $ended, faults $fault, $(Get-Content C:\vr\counts.txt -ErrorAction SilentlyContinue)"
                $good = $loaded -eq 3 -and ($ended -or $fault) -eq ($round.name -eq 'previous driver')
                if ($good) { Write-Host "PASS $line" } else { Write-Host "::warning::$line"; $wrong += $round.name }
                if (!$client.HasExited) { $client.Kill() }
                Get-Process vrserver, vrmonitor, vrcompositor -ErrorAction SilentlyContinue | Stop-Process -Force
                Start-Sleep 3
            }
            $stage = 'Beside another driver'
            if ($wrong) { throw "Wrong: $($wrong -join ', ')" }
        }
        { $_ -in 'steamvr','steamvr-30' } {
            # The real SteamVR without a headset: a pause of vrserver is no end, a killed one is.
            Install-App (Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe") $plan.version
            Install-SteamVR
            Initialize-Runtime
            Open-App 'en'
            Press 'Install driver'
            $null = Wait-Until 'Register the driver' { (Get-Drivers) -match 'driver-' }
            $log = "$data\log.txt"
            function Count-Lines($text) { @(Select-String -Path $log -SimpleMatch $text).Count }
            # Both pages ask the user to end or restart SteamVR.
            function Count-Pages { @(Select-String -Path $log -Pattern 'page=pc\.driver_(restart|hidden)').Count }
            # vrserver loads its drivers for the first client. In real use that is a game.
            $server = Start-Server
            $null = Wait-Until 'The app finds the driver' { Count-Lines 'SteamVR connected' } 40
            Write-Host "PASS connected to the real driver"
            Start-Sleep -Seconds 10
            if (Count-Lines 'SteamVR has ended') { throw 'Lost without a reason' }
            if (Count-Lines 'SteamVR stalled') { throw 'A stall without a pause' }
            Write-Host "PASS ten quiet seconds"
            $wrong = @()
            $pauses = if ($mode -eq 'steamvr') { 2,8,20 }
            foreach ($pause in $pauses) {
                $ended, $stalled, $restart = (Count-Lines 'SteamVR has ended'), (Count-Lines 'SteamVR stalled'), (Count-Pages)
                $null = [AppWindow]::NtSuspendProcess($server.Handle)
                Start-Sleep -Seconds $pause
                Save-Picture "pause-$pause"
                $null = [AppWindow]::NtResumeProcess($server.Handle)
                Start-Sleep -Seconds 5
                $line = "pause of $pause s - ended $((Count-Lines 'SteamVR has ended') - $ended), stalled $((Count-Lines 'SteamVR stalled') - $stalled), wrong pages $((Count-Pages) - $restart)"
                $good = (Count-Lines 'SteamVR has ended') -eq $ended -and (Count-Pages) -eq $restart -and ($pause -lt 3 -or (Count-Lines 'SteamVR stalled') -gt $stalled)
                if ($good) { Write-Host "PASS $line" } else { Write-Host "::warning::$line"; $wrong += "$pause s" }
            }
            $cases = if ($mode -eq 'steamvr') { 'killed','killed in a pause' } else { 'killed' }
            foreach ($how in $cases) {
                $ended = Count-Lines 'SteamVR has ended'
                if ($how -ne 'killed') { $null = [AppWindow]::NtSuspendProcess($server.Handle); Start-Sleep -Seconds 5 }
                $ownerId = $app.Id
                $clock = [Diagnostics.Stopwatch]::StartNew()
                $server.Kill()
                $null = Wait-Until "$how - the app sees the end" { (Count-Lines 'SteamVR has ended') -gt $ended } 12
                Write-Host "PASS $how - seen after $([math]::Round($clock.Elapsed.TotalSeconds, 1)) s"
                if ($mode -eq 'steamvr-30') {
                    Start-Sleep -Milliseconds ([math]::Max(0, [int](30000-$clock.ElapsedMilliseconds)))
                    $app.Refresh()
                    if ($app.HasExited -or $app.Id -ne $ownerId -or !(Find 'Settings')) { throw 'Lost the window after shutdown' }
                    Write-Host "CHECK same responsive app before restart, delay=$($clock.ElapsedMilliseconds) ms"
                }
                $connected = Count-Lines 'SteamVR connected'
                $server = Start-Server
                $null = Wait-Until "$how - a new session" { (Count-Lines 'SteamVR connected') -gt $connected } 40
                Start-Sleep -Seconds 2
                if ($app.HasExited -or $app.Id -ne $ownerId -or (Count-Lines 'SteamVR has ended') -ne ($ended+1)) { throw 'App or session count changed' }
                Write-Host "PASS $how - one end, connected to a new session in the original app"
            }
            $server.Kill()
            Start-Sleep -Seconds 4
            Close-App
            $stage = 'Tell a stall from the end'
            if ($wrong) { throw "Wrong after a pause of $($wrong -join ', ')" }
        }
        default { throw 'Unknown mode' }
    }
    Remove-App
    exit 0
} catch {
    if ($download) {
        $loaded = @(Select-String -Path C:\vr\logs\vrserver.txt -Pattern 'Loaded server driver (overlap|fixture|01spacecalibrator|null) ' -ErrorAction SilentlyContinue).Count
        Write-Host "CHECK server drivers=$loaded fixture=$(Test-Path C:\vr\counts.txt)"
    }
    $reason = $_.Exception.GetType().Name
    if ($_.Exception -is [Management.Automation.RuntimeException]) { $reason = $_.Exception.Message }
    Write-Host "::error::$stage failed: $reason (line $($_.InvocationInfo.ScriptLineNumber))"
    try { Save-Picture 'failure' } catch { }
    exit 1
}
