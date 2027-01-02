# Install, open, update and remove the packaged app on a fresh Windows runner.
using namespace System.Windows.Automation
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

function Open-App($language) {
    $env:MYGO_LOCALE = $language
    $script:app = Start-Process $exe -PassThru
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
    # A window that draws nothing has one color.
    $colors = @(0..60 | ForEach-Object { $image.GetPixel([int]($_ * ($image.Width - 1) / 60), [int]($image.Height * .2 + $_ * $image.Height / 200)).ToArgb() } | Sort-Object -Unique)
    $size = "$($image.Width)x$($image.Height)"
    $image.Dispose()
    Write-Host "picture $name $size, $($colors.Count) colors on a line"
    if ($colors.Count -lt 2) { throw 'Empty picture' }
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
    Get-Process | Where-Object { $_.MainWindowHandle.ToInt64() } | ForEach-Object { Write-Host "window of $($_.ProcessName): $($_.MainWindowTitle)" }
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

function Prepare-Previous {
    Seed-SteamVR
    Write-Text "$data\state.json" (@{ id = 'test-id'; settings = @{ checkUpdates = $true; keepRunning = $true; withSteamVR = $true; together = $false }; headsets = @(@{ id = 'test-headset'; name = 'Fixture' }) } | ConvertTo-Json -Depth 5)
    Install-App (Get-Package "v$($plan.previous)" "Overlap-VR-$($plan.previous)-setup.exe") $plan.previous
    Open-App 'en'
    Press 'Install driver'
    $null = Wait-Until 'Register the previous driver' { (Get-Drivers) -match "driver-$([regex]::Escape($plan.previous))$" }
    Write-Host "PASS driver of $($plan.previous)"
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
    [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr hwnd, IntPtr dc, uint flags);
}
'@
    $null = New-Item -ItemType Directory -Force $pictures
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
    [DllImport("user32.dll")] public static extern bool SetProcessDpiAwarenessContext(IntPtr c);
    public static AppRect Work(IntPtr h) { var i = new Mon(); i.Size = Marshal.SizeOf(i); GetMonitorInfoW(MonitorFromWindow(h, 2), ref i); return i.Work; }
}
'@
$null = [Display]::SetProcessDpiAwarenessContext([IntPtr]-4)
$version = $plan.version
$file = Get-Package "v$version" "Overlap-VR-$version-setup.exe"
Write-Host "Setup SHA256 $((Get-FileHash $file).Hash)"
Seed-SteamVR
$folder = 'D:\Program Files'
$dir = "$folder\Overlap VR"
$null = New-Item -ItemType Directory -Force $folder
icacls $folder /inheritance:r /grant '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-545:(OI)(CI)RX' | Out-Null
function Setup-At($payload,$to) {
    $r = Start-Process $payload -ArgumentList "/S /D=$to" -PassThru
    if (!$r.WaitForExit(70000)) { throw 'Setup timeout' }
    return $r.ExitCode
}
function Remove-Limited {
    Copy-Item "$dir\Uninstall.exe" C:\vr\remove.exe -Force
    Remove-Item C:\vr\result.txt -ErrorAction SilentlyContinue
    Write-Text C:\vr\remove.cmd ('@start "" /wait "C:\vr\remove.exe" /S _?=' + $dir + [Environment]::NewLine + '@>C:\vr\result.txt echo %errorlevel%')
    runas.exe /trustlevel:0x20000 'cmd /c C:\vr\remove.cmd' | Out-Null
    $null = Wait-Until 'Restricted removal' { Test-Path C:\vr\result.txt } 60
    Start-Sleep 1
    return [int](Get-Content C:\vr\result.txt)
}
$stage = 'An old installation'
$old = Get-Package 'v0.13.4' 'Overlap-VR-0.13.4-setup.exe'
if ((Get-FileHash $old).Hash -ne '43B424B099F907A65310D18FCE866360514A2A2AC89529C21B12C7439BAEF20E') { throw 'Installer' }
if ((Setup-At $old $dir) -ne 0) { throw 'Older setup' }
$exe = "$dir\Overlap.exe"
$code = Remove-Limited
Write-Host "Older removal exit $code, entry $(Test-Path $entry), shortcut $(Test-Path $link), files $(@(Get-ChildItem $dir -Recurse -File).Count)"
if ((Test-Path $entry) -or !(Test-Path $exe)) { throw 'Reproduce' }
$stage = 'Repair existing files'
$code = Setup-At $file $dir
Write-Host "Repair exit $code, entry $(Test-Path $entry)"
if ($code -ne 0) { throw 'Repair' }
$info = Get-ItemProperty $entry
if ($info.InstallLocation -ne $dir -or $info.DisplayVersion -ne $version -or !(Test-Path $link)) { throw 'Repair path' }
Open-App 'en'
Press 'Install driver'
$null = Wait-Until 'Driver registered' { (Get-Drivers) -match 'driver-' }
Close-App
$files = @(Get-ChildItem $dir -Recurse -File | Get-FileHash).Hash -join ','
$code = Remove-Limited
$kept = (Test-Path $entry) -and (Test-Path $link) -and (Test-Path $exe) -and ((Get-Drivers) -match 'driver-') -and ($files -eq (@(Get-ChildItem $dir -Recurse -File | Get-FileHash).Hash -join ','))
Write-Host "Removal exit $code, entry $(Test-Path $entry), shortcut $(Test-Path $link), driver $([bool]((Get-Drivers) -match 'driver-')), kept all $kept"
if ($code -ne 1 -or !$kept) { throw 'Removal' }
Remove-App
$null = Wait-Until 'Clean removal' { !(@(Get-Drivers).Count) -and !(Test-Path "$dir\Uninstall.exe") -and !(Test-Path "$dir\driver") }
Write-Host 'PASS normal uninstall removed registration, driver and package'
# The profile contains two test stations and an explicit update preference.
Install-App $file $version
$stateFile = "$data\state.json"
$seed = @{
    id = 'fixture-pc'
    settings = @{ checkUpdates = $false; stationPower = $true; appearance = 'light' }
    powerRoom = @{ 'LHB-11111111' = 1; 'LHB-22222222' = 2 }
}
Write-Text $stateFile ($seed | ConvertTo-Json -Depth 5)
$hold = [IO.File]::Open($stateFile, 'Open', 'Read', 'None')
try {
    $clock = [Diagnostics.Stopwatch]::StartNew()
    Open-App 'en'
    $firstWindow = $app.MainWindowHandle
    $firstMs = $clock.ElapsedMilliseconds
    Write-Host "Initial window at $firstMs ms"
    $null = Wait-Until 'Checking page' { (Get-Texts $firstWindow) -match 'Checking SteamVR' } 4
    $checkMs = $clock.ElapsedMilliseconds
    $null = Wait-Until 'Read error action' { Find 'Open folder' } 10
    $noticeMs = $clock.ElapsedMilliseconds
    $page = (Get-Texts $firstWindow) -replace '\s+', ' '
    Write-Host "Checking at $checkMs ms, error page at $noticeMs ms. $page"
    Save-Picture 'settings-held'
    if ($firstMs -ge 2000 -or $noticeMs -lt 4900 -or $noticeMs -gt 7000 -or $page -notmatch 'Cannot read the settings') { throw 'Startup page or timing' }
    $shell = New-Object -ComObject Shell.Application
    function Find-Folder {
        foreach ($win in $shell.Windows()) {
            if ($win.Document.Folder.Self.Path -eq $data) { return $win }
        }
    }
    if (Find-Folder) { throw 'Profile was already open' }
    Press 'Open folder'
    $opened = Wait-Until 'Settings folder in Explorer' { Find-Folder } 10
    Write-Host "PASS Open folder reached the exact profile in $($opened.Name)"
    $opened.Quit()
} finally { $hold.Dispose() }
$clock.Restart()
$null = Wait-Until 'Automatic recovery' { Find 'Install driver' } 10
$recoveredMs = $clock.ElapsedMilliseconds
if ($app.MainWindowHandle -ne $firstWindow -or (Find 'Open folder')) { throw 'Unexpected window' }
Write-Host "PASS recovered in $recoveredMs ms in the same window"
# Force a real write and read the new snapshot to distinguish recovery from leaving an untouched file.
Press 'Settings'
$choice = Wait-Until 'Appearance control' {
    [AutomationElement]::FromHandle($firstWindow).FindFirst([TreeScope]::Descendants, [PropertyCondition]::new([AutomationElement]::NameProperty, 'Appearance Dark'))
}
$null = [AppWindow]::SetForegroundWindow($firstWindow)
Start-Sleep -Milliseconds 500
Click-At $choice
$null = Wait-Until 'Save after the lock' { (Get-Content $stateFile -Raw | ConvertFrom-Json).settings.appearance -eq 'dark' } 8
$state = Get-Content $stateFile -Raw | ConvertFrom-Json
if ($state.id -ne $seed.id -or $state.settings.checkUpdates -ne $false -or !$state.settings.stationPower -or
    @($state.powerRoom.PSObject.Properties).Count -ne 2 -or $state.powerRoom.'LHB-11111111' -ne 1 -or $state.powerRoom.'LHB-22222222' -ne 2) { throw 'Lost saved data' }
Write-Host 'PASS saved the new appearance and kept the PC identity, preferences and both stations'
Press 'Done'
foreach ($attempt in 1,2) {
    $null = Wait-Until 'Install action' { Find 'Install driver' }
    if (@(Get-Drivers).Count -or (Test-Path "$paths.new-*")) { throw 'Previous registration' }
    $lock = [IO.File]::Open($paths, 'Open', 'Read', 'ReadWrite')
    try {
        Press 'Install driver'
        $null = Wait-Until 'Registration pending' { Test-Path "$paths.new-*" } 5
        $clock.Restart()
        $responsive = [bool](Find 'Settings')
        $uiMs = $clock.ElapsedMilliseconds
        Start-Sleep -Milliseconds 1000
        if (@(Get-Drivers).Count -or !(Test-Path "$paths.new-*")) { throw 'Registration did not wait for the file' }
        $heldMs = $clock.ElapsedMilliseconds
    } finally { $lock.Dispose() }
    $null = Wait-Until 'Driver registration after one press' { (Get-Drivers) -match 'driver-0\.13\.5$' } 8
    $registeredMs = $clock.ElapsedMilliseconds
    $drivers = @(Get-Drivers)
    if (!$responsive -or $uiMs -gt 750 -or $drivers.Count -ne 1 -or !(Test-Path "$($drivers[0])\bin\win64\driver_overlap.dll")) { throw 'Driver install' }
    $null = Wait-Until 'Installation acknowledged' { !(Find 'Install driver') }
    Write-Host "PASS install $attempt, one press, responsive in $uiMs ms, pending for $heldMs ms, registered at $registeredMs ms"
    Close-App
    if ($attempt -eq 1) {
        $remove = Start-Process $exe -ArgumentList '-remove-driver' -PassThru
        if (!$remove.WaitForExit(15000) -or $remove.ExitCode -or @(Get-Drivers).Count) { throw 'Driver removal between installs' }
        Open-App 'en'
    }
}
foreach ($case in '1366x768 125','1920x1080 175') {
    $size, $scale = $case -split ' '; $w, $h = $size -split 'x'
    $stage = $case
    if ([Display]::Set($w, $h) -ne 0) { throw 'Resolution' }
    Start-Sleep 1
    if ([Display]::Scale([int]$scale) -ne 'ok') { throw 'Scale' }
    Start-Sleep 2
    foreach ($kind in 'first','restored') {
        $saved = "$env:APPDATA\Overlap VR\window-state.json"
        if ($kind -eq 'first') { Remove-Item $saved -ErrorAction SilentlyContinue }
        else { Write-Text $saved '{"main":{"x":5,"y":5,"width":1512,"height":1024}}' }
        Open-App 'en'
        Start-Sleep 2
        $app.Refresh(); $win = $app.MainWindowHandle
        $r = New-Object 'Display+AppRect'; $null = [Display]::GetWindowRect($win, [ref]$r); $k = [Display]::Work($win); $d = [Display]::GetDpiForWindow($win)
        $out = $r.Left -lt $k.Left -or $r.Top -lt $k.Top -or $r.Right -gt $k.Right -or $r.Bottom -gt $k.Bottom
        Write-Host "$case $kind dpi $d, window $($r.Left),$($r.Top) $($r.Right - $r.Left)x$($r.Bottom - $r.Top), free $($k.Right - $k.Left)x$($k.Bottom - $k.Top), outside $out"
        if ($d -ne 96*[int]$scale/100 -or $out) { throw 'Fit' }
        Close-App
    }
}

Remove-App
exit 0
} catch {
    Write-Host "::error::$stage failed: $($_.Exception.Message) (line $($_.InvocationInfo.ScriptLineNumber))"
    try { Save-Picture 'failure' } catch { }
    if (Test-Path "$data\log.txt") { Get-Content "$data\log.txt" -Tail 15 }
    exit 1
}
