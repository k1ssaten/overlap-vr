# One Windows account, with and without administrator rights: how SteamVR programs reach each other.
$ErrorActionPreference = 'Stop'; $ProgressPreference = 'SilentlyContinue'
$token = $env:GH_TOKEN; Remove-Item Env:GH_TOKEN -ErrorAction SilentlyContinue
$plan = Get-Content test\plan.json -Raw | ConvertFrom-Json
if ($env:RUNNER_ENVIRONMENT -ne 'github-hosted') { throw 'Fresh hosted runner required' }
$mode = $env:SCENARIO; $T = 'C:\t'; $out = "$T\out"
$clock = [Diagnostics.Stopwatch]::StartNew()
function Say($t) { Write-Host ("[{0,4:N0}] {1}" -f $clock.Elapsed.TotalSeconds, $t) }
$null = New-Item -ItemType Directory -Force $T, $out, "$T\config", "$T\logs", "$T\q\m", "$T\q\e", C:\SteamVR
icacls $T /grant '*S-1-1-0:(OI)(CI)F' | Out-Null
icacls C:\SteamVR /grant '*S-1-1-0:(OI)(CI)F' | Out-Null

function Get-Checked($url, $hash, $file) {
    Invoke-WebRequest $url -UseBasicParsing -TimeoutSec 180 -OutFile $file
    if ((Get-FileHash $file).Hash -ne $hash) { throw "Hash of $file" }
}
function Find-Asset($tag, $name) {
    $all = Invoke-RestMethod "https://api.github.com/repos/$env:GITHUB_REPOSITORY/releases?per_page=30" -UseBasicParsing -Headers @{ Authorization = "Bearer $token" }
    $asset = ($all | Where-Object tag_name -ceq $tag).assets | Where-Object name -match $name | Select-Object -First 1
    if (!$asset) { throw "No package $tag" }
    # The storage behind the address refuses a second authorization header, so follow it by hand.
    $ask = [Net.HttpWebRequest]::Create($asset.url); $ask.AllowAutoRedirect = $false; $ask.UserAgent = 'overlap-windows-test'
    $ask.Accept = 'application/octet-stream'; $ask.Headers.Add('Authorization', "Bearer $token")
    $answer = $ask.GetResponse(); $where = $answer.Headers['Location']; $answer.Close()
    return $where
}
if ($mode -eq 'rights-unit') {
    Get-Checked (Find-Asset $plan.tag '^setup\.test\.exe$') 'D312F0DE0037879403E6F9210C90E9C6D3A74B00D4D2D80E1B5945C2BCFD11FB' "$T\unit.exe"
    & "$T\unit.exe" '-test.run' 'TestMayJoin' '-test.v'; if ($LASTEXITCODE) { exit $LASTEXITCODE }
    Get-Checked (Find-Asset $plan.tag '^steamvr\.test\.exe$') '739A6A21CE1963AF764D4CB8F3446B83F5D69250340BCC86C6B5AA559F4C5DE4' "$T\part.exe"
    & "$T\part.exe" '-test.run' 'TestThePartEndsAfter' '-test.v'; exit $LASTEXITCODE
}
# SteamVR without its large pictures and tutorials, straight from Valve.
Get-Checked 'https://github.com/SteamRE/DepotDownloader/releases/download/DepotDownloader_3.4.0/DepotDownloader-windows-x64.zip' '41c9e9f0df54b3ad02e67a11726756e5c73283bd7c2e1b04acfa5ae4c2ed3767' "$T\dd.zip"
Expand-Archive "$T\dd.zip" "$T\dd"
# The real window and dashboard of SteamVR need nearly all of it. The other tests do without the large parts.
$leave = if ($mode -match '^rights-auto') { 'tools[\\/](steamvr_|vrcalib)|bin[\\/]win32' } else { 'tools[\\/](steamvr_|vrcalib|lighthouse)|bin[\\/](vrwebhelper|win32)|resources[\\/](rendermodels|backgrounds)|drivers[\\/]vrlink' }
"regex:^(?!$leave).*`$" | Set-Content "$T\files.txt" -Encoding ASCII
$get = Start-Process "$T\dd\DepotDownloader.exe" -ArgumentList "-app 250820 -os windows -osarch 64 -filelist $T\files.txt -dir C:\SteamVR -max-downloads 16" -PassThru -WindowStyle Hidden -RedirectStandardOutput "$T\dd.txt"
$setup = "$T\setup.exe"
# 'elevated' takes the package of the plan, also from a draft. All others take the last public version that had the fault.
if ($mode -match '^(elevated|admin-app|rights-auto.*|whole.*)$') {
    $version = $plan.version; $tag = if ($plan.tag) { $plan.tag } else { "v$version" }
    Get-Checked (Find-Asset $tag '-setup.*\.exe$') $plan.sha256 $setup
} else {
    $version = '0.13.5'
    Get-Checked 'https://github.com/k1ssaten/overlap-vr/releases/download/v0.13.5/Overlap-VR-0.13.5-setup.exe' '5F59BF1877EC39FD1F1F988163265C507429B7FC55B295C12CBC7384ABE9C2EF' $setup
}
# The merge before the repair of the recovery. It must fail.
if ($mode -eq 'whole-e-before') { Get-Checked (Find-Asset $plan.tag '^merge-only\.exe$') 'FF3000FC23431A4A574991CF7A7A95728FBF54EA5D0B92A87517A69B8211A497' $setup }
if ($mode -eq 'whole-c') {
    Get-Checked 'https://github.com/k1ssaten/overlap-vr/releases/download/v0.13.8/Overlap-VR-0.13.8-setup.exe' '960cf10600a95a2bf47c2fd2e047f3ddc2da0609028fb1b25c1780bb6aaa792a' "$T\previous.exe"
}
if ($mode -match '^rights-raw') { Get-Checked (Find-Asset 'test-raw' '^steamvr2\.test\.exe$') 'CDACDCDFBBFC0DA89B77963BDF036115CAB417539E6AA6ADE0DD0DE3B5FB7C13' "$T\part.exe" }
if ($mode -match '^whole-flaps') { Get-Checked (Find-Asset 'test-raw' '^tick\.exe$') '1D5EAF4C948C5089BEE6B97BF18E2873E62A52389652A578DBC92DE7FF02B5E5' "$T\tick.exe" }
if ($mode -eq 'rights-part') { Get-Checked (Find-Asset $plan.tag '^steamvr\.test\.exe$') '8B6539D170328AEC9581646D7BB8108BF4DDE57E41998765FED2DA39757BD5BB' "$T\part.exe" }
$token = ''
& C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe /nologo /platform:x64 /out:$T\game.exe test\Probe.cs
Copy-Item $T\game.exe $T\watch.exe; Copy-Item C:\Windows\System32\PING.EXE $T\vrmonitor.exe

# A real administrator account has two tokens. Elevation without a question keeps it usable here.
$policy = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Policies\System'
Set-ItemProperty $policy ConsentPromptBehaviorAdmin 0; Set-ItemProperty $policy PromptOnSecureDesktop 0
Say "EnableLUA $((Get-ItemProperty $policy).EnableLUA)"
$word = "T!" + [guid]::NewGuid().ToString('N').Substring(0, 20)
$secret = ConvertTo-SecureString $word -AsPlainText -Force
$null = New-LocalUser split -Password $secret; Add-LocalGroupMember Administrators split
[IO.File]::WriteAllText("$T\agent.ps1", @'
param($side)
if ($side -eq 'm') { Start-Process powershell -Verb RunAs -WindowStyle Hidden -ArgumentList '-NoProfile -ExecutionPolicy Bypass -File C:\t\agent.ps1 e' }
& C:\t\watch.exe rights C:\t\out\rights.txt "agent $side"
while ($true) {
    foreach ($f in Get-ChildItem "C:\t\q\$side\*.job" -ErrorAction SilentlyContinue | Sort-Object Name) {
        try { $line = Get-Content $f -Raw -ErrorAction Stop; Remove-Item $f -ErrorAction Stop } catch { continue }
        $file, $words = $line.Trim() -split '\|', 2
        try {
            if ($words) { Start-Process $file -ArgumentList $words -WindowStyle Hidden } else { Start-Process $file }
        } catch { Add-Content C:\t\out\rights.txt "agent $side cannot start $file : $_" }
    }
    Start-Sleep -Milliseconds 100
}
'@)
Start-Process powershell -Credential ([pscredential]::new('split', $secret)) -LoadUserProfile -WorkingDirectory $T -WindowStyle Hidden -ArgumentList '-NoProfile -ExecutionPolicy Bypass -File C:\t\agent.ps1 m'
$n = 0
function Run($side, $file, $words = '') { $script:n++; [IO.File]::WriteAllText("$T\q\tmp", "$file|$words"); Move-Item "$T\q\tmp" ("$T\q\$side\{0:000}.job" -f $script:n) }
$home2 = 'C:\Users\split\AppData\Local'
for ($i = 0; $i -lt 100 -and @(Get-Content "$out\rights.txt" -ErrorAction SilentlyContinue).Count -lt 2; $i++) { Start-Sleep -Milliseconds 200 }
Get-Content "$out\rights.txt" | ForEach-Object { Say $_ }
function Wait-For($seconds, [scriptblock]$test) {
    $until = $clock.Elapsed.TotalSeconds + $seconds
    while ($clock.Elapsed.TotalSeconds -lt $until) { if (& $test) { return $true }; Start-Sleep -Milliseconds 300 }
    return $false
}
function Run-Setup($file, $words = '/S') {
    [IO.File]::WriteAllText("$T\setup.ps1", "`$p = Start-Process '$file' -ArgumentList '$words' -PassThru; `$p.WaitForExit(); [IO.File]::WriteAllText('$out\setup.txt', `"exit `$(`$p.ExitCode)`")")
    Remove-Item "$out\setup.txt" -ErrorAction SilentlyContinue
    Run m powershell "-NoProfile -ExecutionPolicy Bypass -File $T\setup.ps1"
    $null = Wait-For 90 { Test-Path "$out\setup.txt" }; $r = Get-Content "$out\setup.txt" -ErrorAction SilentlyContinue; Write-Host "  setup: $r"; return "$r"
}
$app = "$home2\Programs\Overlap VR\Overlap.exe"
if ($mode -eq 'whole-c') {
    if ((Run-Setup "$T\previous.exe") -ne 'exit 0') { throw 'Previous install failed' }
    $hash = (Get-FileHash $app).Hash
    if ((Run-Setup $setup) -ne 'exit 1' -or (Get-FileHash $app).Hash -ne $hash) { throw 'Replaced an unregistered app' }
    if ((Run-Setup "$home2\Programs\Overlap VR\Uninstall.exe") -ne 'exit 0' -or !(Wait-For 40 { !(Test-Path $app) })) {
        throw 'Could not uninstall the previous app'
    }
    Say 'PASS setup refused the occupied folder and the previous uninstaller still worked'
}
if ((Run-Setup $setup) -ne 'exit 0' -or !(Test-Path $app)) { throw 'Install failed' }
if (!$get.WaitForExit(240000)) { throw 'SteamVR' }
Say "SteamVR $(Get-Content C:\SteamVR\bin\version.txt)"

# Two steps of SteamVR never succeed on a machine without a graphics card, and then it does not come up. Both programs have a way
# on; let the copies of this machine always take it. Nothing else of SteamVR changes.
function Edit-Program($name, $at, $from, $to) {
    $file = "C:\SteamVR\bin\win64\$name"; $b = [IO.File]::ReadAllBytes($file)
    for ($i = 0; $i -lt $from.Count; $i++) { if ($b[$at + $i] -ne $from[$i]) { throw "Another $name" }; $b[$at + $i] = $to[$i] }
    [IO.File]::WriteAllBytes($file, $b)
}
Edit-Program 'vrcompositor.exe' 0x3d42e 0x75, 0x1c 0x90, 0x90   # the measurement of the graphics card
if ($mode -match '^rights-auto') { Edit-Program 'vrdashboard.exe' 0x3e87 @(0x75) @(0xeb) }   # the view of the desktop; the start of the listed programs comes right after it

# The driver as the app installs it, written by the account without administrator rights.
$utf8 = [Text.UTF8Encoding]::new($false)
[IO.File]::WriteAllText("$T\prepare.ps1", @"
`$ErrorActionPreference = 'Stop'
`$d = "`$env:LOCALAPPDATA\Overlap VR\steamvr\driver-$version"
`$null = New-Item -ItemType Directory -Force `$d, "`$env:LOCALAPPDATA\openvr"
Copy-Item "$home2\Programs\Overlap VR\driver\*" `$d -Recurse -Force
if (!(Test-Path "`$d\bin")) { Copy-Item "$home2\Programs\Overlap VR\resources\driver\*" `$d -Recurse -Force }
`$u = [Text.UTF8Encoding]::new(`$false)
[IO.File]::WriteAllText("`$d\version.txt", '$version', `$u)
[IO.File]::WriteAllText("`$env:LOCALAPPDATA\Overlap VR\state.json", '{"id":"fixture","settings":{"checkUpdates":false,"keepRunning":true,"withSteamVR":true}}', `$u)
[IO.File]::WriteAllText("`$env:LOCALAPPDATA\openvr\openvrpaths.vrpath", (@{ config = @('C:\t\config'); external_drivers = @(`$d); jsonid = 'vrpathreg'; log = @('C:\t\logs'); runtime = @('C:\SteamVR'); version = 1 } | ConvertTo-Json), `$u)
[IO.File]::WriteAllText('C:\t\config\steamvr.vrsettings', '{"steamvr":{"requireHmd":false,"forcedDriver":"null","activateMultipleDrivers":true,"enableHomeApp":false,"ignoreGpuSpeed":true},"GpuSpeed":{"gpuSpeedVendor":"Microsoft Basic Render Driver","gpuSpeedDriver":"Unknown","gpuSpeedVersion":2,"gpuSpeedCount":10,"gpuSpeed0":1000,"gpuSpeed1":1000,"gpuSpeed2":1000,"gpuSpeed3":1000,"gpuSpeed4":1000,"gpuSpeed5":1000,"gpuSpeed6":1000,"gpuSpeed7":1000,"gpuSpeed8":1000,"gpuSpeed9":1000,"gpuSpeedHorsepower":1000,"gpuSpeedRenderTargetScale":1.0,"ignoreGpuSpeed":true},"driver_null":{"enable":true,"loadPriority":1000}}', `$u)
[IO.File]::WriteAllText('C:\t\out\ready.txt', 'ok')
"@, $utf8)
Run m powershell "-NoProfile -ExecutionPolicy Bypass -File $T\prepare.ps1"
for ($i = 0; $i -lt 100 -and !(Test-Path "$out\ready.txt"); $i++) { Start-Sleep -Milliseconds 200 }
Say "prepared $(Test-Path "$out\ready.txt"), driver file $(Test-Path "$home2\Overlap VR\steamvr\driver-$version\bin\win64\driver_overlap.dll")"
$null = New-Item -Force "$out\processes.txt"; $null = Start-Process "$T\watch.exe" -ArgumentList "watch $out\processes.txt" -PassThru -WindowStyle Hidden

function Clear-All {
    Get-Process Overlap, game, vrserver, vrmonitor, vrcompositor, vrstartup, vrdashboard, vrwebhelper -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
    Start-Sleep 2
    Get-ChildItem $T\logs, $out -File -ErrorAction SilentlyContinue | Where-Object Name -ne 'processes.txt' | Remove-Item -Force -ErrorAction SilentlyContinue
    Remove-Item "$home2\Overlap VR\log.txt" -Force -ErrorAction SilentlyContinue
}
function Has($file, $text) { (Test-Path $file) -and [bool](Select-String -Path $file -Pattern $text -Quiet) }
function Start-SteamVR($side) {
    Run $side C:\SteamVR\bin\win64\vrserver.exe '--keepalive'
    Run $side "$T\vrmonitor.exe" '-t 127.0.0.1'
    Start-Sleep 3
    Run $side "$T\game.exe" "loop keeper 3 1 0 300000 $out\keeper.txt"   # the server loads its drivers for the first client
    if (!(Wait-For 20 { Has "$T\logs\vrserver.txt" 'overlap: .*ready' })) { Write-Host '  the driver is not ready' }
}
# New programs that want to use SteamVR: some quick ones, and one that waits as long as a game does.
function Start-Clients($side, $label, $count = 4, $long = 0) {
    Run $side "$T\game.exe" "loop $label 3 $count 300 200 $out\$label.txt 60000"
    $null = Wait-For 150 { Has "$out\$label.txt" 'done' }
    if ($long) {
        Run $side "$T\game.exe" "loop $label-game 0 1 0 200 $out\$label-game.txt 125000"
        $null = Wait-For 130 { Has "$out\$label-game.txt" 'done' }
    }
    foreach ($f in $label, "$label-game") { if (Test-Path "$out\$f.txt") { Get-Content "$out\$f.txt" | ForEach-Object { Write-Host "  $_" } } }
}
function Show-Logs($from) {
    Write-Host '  -- app log'
    if (Test-Path "$home2\Overlap VR\log.txt") { Get-Content "$home2\Overlap VR\log.txt" -Encoding UTF8 | Select-String 'msg=start|panel|connected|level=(WARN|ERROR)|SteamVR|steam_session|update ' | Select-Object -Last 25 | ForEach-Object { Write-Host "  $($_.Line.Substring(0, [math]::Min(260, $_.Line.Length)))" } }
    Write-Host '  -- processes'
    Get-Content "$out\processes.txt" | Select-Object -Skip $from | Select-Object -First 40 | ForEach-Object { Write-Host "  $_" }
    Write-Host '  -- SteamVR logs'
    foreach ($f in Get-ChildItem $T\logs -File) {
        Write-Host "  == $($f.Name) $($f.Length) bytes, owner $((Get-Acl $f.FullName).Owner)"
        $most = if ($f.Name -match 'Overlap|vrserver') { 45 } else { 14 }
        Get-Content $f.FullName | Where-Object { $_ -notmatch 'VR_CompositorPipe' } | Select-String 'NamespaceServer|Unable|namespace data|WaitNamedPipe|elevated|already|Refus|Starting vrserver|vrserver pid|timed out|New Connect|startup with PID|Graceful|Giving up' | ForEach-Object { $_.Line -replace '^\w+ \w+ \d+ \d+ ', '' } | Select-Object -First $most | ForEach-Object { Write-Host "    $($_.Substring(0, [math]::Min(200, $_.Length)))" }
    }
}
# server, game: rights m or e. beside: '' or e/m + app or probe
function Test-Case($name, $server, $game, $beside, $long = 0) {
    Clear-All
    $from = @(Get-Content "$out\processes.txt").Count
    Write-Host "`n######## $name"
    Start-SteamVR $server
    Start-Clients $game 'before' 2
    if ($beside -match 'app') {
        Run $beside.Substring(0, 1) $app '-quiet'
        $tried = Wait-For 40 { @(Get-ChildItem $T\logs\vrclient_Overlap*.txt).Count -gt 0 }
        Start-Sleep 2; Write-Host "  the app tried to join: $tried"
    } elseif ($beside -match 'probe') {
        Run $beside.Substring(0, 1) "$T\game.exe" "loop overlay 2 1 0 500 $out\overlay.txt 40000"; Start-Sleep 5
    } else { Start-Sleep 5 }
    Start-Clients $game 'after' 4 $long
    if (Test-Path "$out\overlay.txt") { Get-Content "$out\overlay.txt" | ForEach-Object { Write-Host "  $_" } }
    Show-Logs $from
}
# The way of a real report: the app waits in the background while SteamVR ends and comes back with other rights.
function Lines($file) { if (Test-Path $file) { @(Get-Content $file -Encoding UTF8) } else { @() } }
$appLog = "$home2\Overlap VR\log.txt"; $clientLog = "$T\logs\vrclient_Overlap.txt"
function Stop-SteamVR {
    $names = 'game', 'vrserver', 'vrmonitor', 'vrcompositor', 'vrstartup', 'vrdashboard', 'vrwebhelper'
    # Its programs start each other again, so one pass is not enough.
    $gone = Wait-For 40 { Get-Process $names -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue; Start-Sleep 1; !(Get-Process $names -ErrorAction SilentlyContinue) }
    if (!$gone) { throw "SteamVR does not end: $((Get-Process $names -ErrorAction SilentlyContinue | ForEach-Object Name) -join ' ')" }
    # Every SteamVR gets its own server log. The other logs go on, so count what the app has written so far.
    $script:round++; $script:toldApp = (Lines $appLog).Count; $script:toldClient = (Lines $clientLog).Count
    $null = New-Item -ItemType Directory -Force "$T\old\$round"
    $moved = Wait-For 10 { Move-Item "$T\logs\vrserver.txt" "$T\old\$round" -Force -ErrorAction SilentlyContinue; !(Test-Path "$T\logs\vrserver.txt") }
    if (!$moved) { throw 'The log of the server is still open' }
    Remove-Item "$out\keeper.txt", "$out\new.txt" -ErrorAction SilentlyContinue
}
function Joined { Has "$T\logs\vrserver.txt" 'New Connect message from .*Overlap\.exe' }
function Check($what, $ok) { Write-Host "$(if ($ok) { 'PASS' } else { 'FAIL' }) $what"; if (!$ok) { $script:bad++ } }
function Test-Elevated {
    $script:round = 0; $script:bad = 0
    $from = @(Get-Content "$out\processes.txt").Count
    Write-Host "`n######## $version stays in the background, SteamVR comes back as administrator"
    Start-SteamVR m
    Run m $app '-quiet'
    Check 'SteamVR without administrator rights: the app joins it' (Wait-For 40 { Joined })
    Stop-SteamVR
    Start-SteamVR e
    # Five good looks, then half a minute for the part, which nobody starts in this test. The old version tries at once.
    $null = Wait-For 50 { [bool]((Lines $appLog | Select-Object -Skip $toldApp) -match 'card_refused') }
    $lines = @(Lines $appLog | Select-Object -Skip $toldApp)
    Check 'SteamVR as administrator: the app still receives the devices' ([bool]($lines -match 'SteamVR connected'))
    Check 'SteamVR as administrator: the app leaves it alone and says so' ([bool]($lines -match 'card_refused\.access_denied|does not let this app join'))
    # OpenVR writes this line at each call. An older call may still be ending.
    $calls = @(Lines $clientLog | Select-Object -Skip $toldClient | Select-String 'startup with PID')
    Check 'SteamVR as administrator: the app did not call OpenVR' ($calls.Count -eq 0)
    Start-Clients e 'new' 3
    Check 'SteamVR as administrator: three new programs join it' (@(Lines "$out\new.txt" | Select-String 'code 0 ').Count -eq 3)
    Check 'SteamVR as administrator: it still takes new programs' (!(Has "$T\logs\vrserver.txt" 'NamespaceServer shutting down'))
    Show-Logs $from
    Stop-SteamVR
    Start-SteamVR m
    Check 'SteamVR without administrator rights again: the app joins by itself' (Wait-For 40 { Joined })
    Check 'one app all the time' (@(Get-Process Overlap -ErrorAction SilentlyContinue).Count -eq 1)
}
# Files that an app with administrator rights has written: can the same person go on without these rights?
[IO.File]::WriteAllText("$T\files.ps1", @'
param($label)
$bad = 0; $all = 0; $owners = @{}
foreach ($root in "$env:LOCALAPPDATA\Overlap VR", "$env:LOCALAPPDATA\Programs\Overlap VR", "$env:APPDATA\Overlap VR", "$env:LOCALAPPDATA\openvr") {
    if (!(Test-Path $root)) { continue }
    foreach ($dir in @(Get-Item $root) + @(Get-ChildItem $root -Recurse -Directory)) {
        try { $a = "$($dir.FullName)\~probe"; Set-Content $a x -ErrorAction Stop; Rename-Item $a '~probe2' -ErrorAction Stop; Remove-Item "$a`2" -ErrorAction Stop }
        catch { $bad++; "  folder refused: $($dir.Name): $($_.Exception.Message)" | Add-Content C:\t\out\files.txt }
    }
    foreach ($f in Get-ChildItem $root -Recurse -File) {
        $all++; $o = (Get-Acl $f.FullName).Owner -replace '^.*\\'; $owners[$o]++
        try { $h = [IO.File]::Open($f.FullName, 'Open', 'ReadWrite', 'ReadWrite, Delete'); $h.Close() }
        catch { $bad++; "  file refused: $($f.Name) ($o): $($_.Exception.InnerException.Message)" | Add-Content C:\t\out\files.txt }
    }
}
"$label files $all, refused $bad, owners $(($owners.GetEnumerator() | ForEach-Object { "$($_.Key) $($_.Value)" }) -join ', ')" | Add-Content C:\t\out\files.txt
'@)
function Get-App { @(Get-Process Overlap -ErrorAction SilentlyContinue) }
function Show-App($what) {
    $list = Get-App | ForEach-Object { $_.Refresh(); $r = (Select-String -Path "$out\processes.txt" -Pattern "\+ Overlap\.exe $($_.Id) " | Select-Object -Last 1).Line -replace '^.*(elevated=\d).*$', '$1'; "$($_.Id) $r window=$($_.MainWindowHandle.ToInt64() -ne 0)" }
    Write-Host "  [$what] running: $(@($list).Count) - $($list -join ' | ')"
}
function End-App { Get-App | Stop-Process -Force; $null = Wait-For 10 { !(Get-App) }; Start-Sleep 1 }
function Test-AdminApp {
    $script:round = 0; $script:bad = 0
    $from = @(Get-Content "$out\processes.txt").Count
    $state = "$home2\Overlap VR\state.json"
    Write-Host "`n######## $version as administrator beside a SteamVR as administrator"
    Start-SteamVR e
    Run m $app '-quiet'; $null = Wait-For 30 { Has $appLog 'card_refused' }; Start-Sleep 1
    Check 'the normal app waits in the background, and its card is refused' ((Get-App).Count -eq 1 -and (Has $appLog 'card_refused\.access_denied'))
    $id = (Get-Content $state -Raw | ConvertFrom-Json).id; $first = (Get-App)[0].Id
    Run e $app; Start-Sleep 6; Show-App 'started as administrator beside the normal one'
    Check 'a normal app in the background keeps the elevated one out' ((Get-App).Count -eq 1 -and (Get-App)[0].Id -eq $first)
    End-App
    $script:toldApp = (Lines $appLog).Count
    Run e $app; $null = Wait-For 60 { Joined }; Start-Sleep 14; Show-App 'started as administrator alone'
    $lines = @(Lines $appLog | Select-Object -Skip $toldApp)
    Check 'the app runs as administrator' ([bool]($lines -match 'msg=start .*elevated=true'))
    Check 'it receives the devices' ([bool]($lines -match 'msg="SteamVR connected"'))
    Check 'both rights are in the line of the session' ([bool]($lines -match 'steam_session .*steamvr_elevated=yes app_elevated=yes'))
    Check 'SteamVR takes its connection' (Joined)
    Check 'its card is in SteamVR' ([bool]($lines -match 'the panel is in SteamVR'))
    Start-Clients e 'new' 3
    Check 'three new programs join' (@(Lines "$out\new.txt" | Select-String 'code 0 ').Count -eq 3)
    $before = (Get-App)[0].Id
    Run m $app; Start-Sleep 6; Show-App 'the normal icon is opened beside it'
    Check 'the elevated app keeps the normal one out' ((Get-App).Count -eq 1 -and (Get-App)[0].Id -eq $before)
    Check 'the identity of this PC stays' ((Get-Content $state -Raw | ConvertFrom-Json).id -eq $id)
    Show-Logs $from
    End-App; Stop-SteamVR
    Run m powershell "-NoProfile -ExecutionPolicy Bypass -File $T\files.ps1 normal"
    $null = Wait-For 40 { Has "$out\files.txt" 'normal files' }; Lines "$out\files.txt" | ForEach-Object { Write-Host "  $_" }
    Check 'the normal account can write all files again' (Has "$out\files.txt" 'normal files \d+, refused 0,')
    $script:toldApp = (Lines $appLog).Count
    Start-SteamVR m
    Run m $app; $null = Wait-For 60 { Joined }; Start-Sleep 12; Show-App 'started as usual with a normal SteamVR'
    $lines = @(Lines $appLog | Select-Object -Skip $toldApp)
    $lines | Select-Object -First 12 | ForEach-Object { Write-Host "  $($_.Substring(0, [math]::Min(260, $_.Length)))" }
    Check 'the next start as usual: same log, normal rights' ([bool]($lines -match 'msg=start .*elevated=false'))
    Check 'the next start as usual: SteamVR takes its connection' (Joined)
    Check 'the next start as usual: same identity' ((Get-Content $state -Raw | ConvertFrom-Json).id -eq $id)
}
# Does SteamVR itself start an app of its list, and with which rights? This uses the whole SteamVR, started as Steam does it.
function Test-Auto($side) {
    Clear-All
    $from = @(Get-Content "$out\processes.txt").Count
    Write-Host "`n######## the real start of SteamVR, rights: $side"
    $file = "$home2\Overlap VR\panel\app.vrmanifest"; $null = New-Item -ItemType Directory -Force (Split-Path $file), "$T\config\vrappconfig"
    [IO.File]::WriteAllText($file, (@{ source = 'builtin'; applications = @(@{ app_key = 'io.github.haor.overlap'; launch_type = 'binary'; binary_path_windows = $app; arguments = '-quiet'; is_dashboard_overlay = $true; strings = @{ en_us = @{ name = 'Overlap VR'; description = 'x' } } }) } | ConvertTo-Json -Depth 6), $utf8)
    [IO.File]::WriteAllText("$T\config\appconfig.json", (@{ manifest_paths = @($file) } | ConvertTo-Json), $utf8)
    [IO.File]::WriteAllText("$T\config\vrappconfig\io.github.haor.overlap.vrappconfig", '{"autolaunch":true}', $utf8)
    Remove-Item "$home2\Overlap VR\steamvr\app.txt" -ErrorAction SilentlyContinue
    Run $side C:\SteamVR\bin\win64\vrstartup.exe
    $seen = Wait-For 75 { Get-App }
    Start-Sleep 12
    Write-Host "  SteamVR started the app: $seen"
    Write-Host '  -- processes'
    Get-Content "$out\processes.txt" | Select-Object -Skip $from | Select-Object -First 40 | ForEach-Object { Write-Host "  $_" }
    Write-Host '  -- app log'; Lines $appLog | Select-Object -Last 14 | ForEach-Object { Write-Host "  $($_.Substring(0, [math]::Min(240, $_.Length)))" }
    Write-Host '  -- all about launching'
    foreach ($f in Get-ChildItem "$T\logs" -File) { Lines $f.FullName | Select-String 'auto.?launch|overlap|launch' | Select-Object -First 14 | ForEach-Object { Write-Host "    $($f.Name): $($_.Line.Substring([math]::Min(24, $_.Line.Length), [math]::Min(200, [math]::Max(0, $_.Line.Length - 24))))" } }
    foreach ($f in 'vrdashboard', 'vrmonitor', 'vrclient_vrmonitor', 'vrstartup') { Write-Host "  -- $f"; Lines "$T\logs\$f.txt" | Select-Object -Last 22 | ForEach-Object { Write-Host "    $($_.Substring(0, [math]::Min(190, $_.Length)))" } }
    Get-ChildItem "$T\config" -Recurse -File | ForEach-Object { Write-Host "  config $($_.FullName.Substring(12)) $($_.Length)" }
    Get-ChildItem "$T\config\vrappconfig", "$T\config\appconfig.json" -ErrorAction SilentlyContinue | ForEach-Object { if (!$_.PSIsContainer) { Write-Host "  == $($_.Name): $((Get-Content $_.FullName -Raw) -replace '\s+', ' ')" } }
}
# ---- The whole SteamVR, started as Steam does it. The app waits in the tray with normal rights, and its card must be there
# whatever rights SteamVR has.
$script:round = 0; $script:bad = 0
$state = "$home2\Overlap VR\state.json"; $entry = "$T\config\vrappconfig\io.github.haor.overlap.vrappconfig"
function Get-Entry { if (!(Test-Path $entry)) { return 'none' }; if ((Get-Content $entry -Raw | ConvertFrom-Json).autolaunch) { 'on' } else { 'off' } }
function Set-Settings($with, $keep = $true) {
    $o = Get-Content $state -Raw | ConvertFrom-Json; $o.settings.withSteamVR = $with; $o.settings.keepRunning = $keep
    [IO.File]::WriteAllText($state, ($o | ConvertTo-Json -Depth 20), $utf8)
}
function Start-Whole($side) {
    $script:toldApp = (Lines $appLog).Count
    Start-SteamVR $side
    Remove-Item "$out\list.txt" -ErrorAction SilentlyContinue
    Run $side "$T\game.exe" "list $out\list.txt"   # SteamVR starts the programs of its list now, as at each start
    $null = Wait-For 30 { Test-Path "$out\list.txt" }
    Write-Host "  $(Get-Content "$out\list.txt" -ErrorAction SilentlyContinue | Select-Object -Last 1); server: $((Lines "$T\logs\vrserver.txt" | Select-String 'auto launch dashboard|Starting process.*Overlap' | ForEach-Object { $_.Line.Substring(24, [math]::Min(150, $_.Line.Length - 24)) }) -join ' | ')"
}
function News { @(Lines $appLog | Select-Object -Skip $toldApp) }
function Rights($id) { (Select-String -Path "$out\processes.txt" -Pattern "\+ Overlap\.exe $id " | Select-Object -Last 1).Line -replace '^.*(elevated=\d).*$', '$1' }
function Apps($rights) { @(Get-App | Where-Object { (Rights $_.Id) -eq $rights }) }
function Card($seconds) { Wait-For $seconds { [bool]((News) -match 'the panel is in SteamVR') } }
function Tell { (News) | Select-String 'panel|card|list of programs|connected|has ended|fault|level=(WARN|ERROR)|msg=start' | ForEach-Object { Write-Host "    app: $($_.Line.Substring(11, [math]::Min(190, $_.Line.Length - 11)))" }; Show-App 'now' }
function Expect-Card($what, $side, $id) {
    $t0 = $clock.Elapsed.TotalSeconds; $ok = Card 75
    Write-Host ("  card after {0:N0} s" -f ($clock.Elapsed.TotalSeconds - $t0))
    Check "$what`: the card is there" $ok
    $through = [bool]((News) -match 'the panel is in SteamVR.*through_part=true')
    if ($side -eq 'e') {
        Check "$what`: through one part with the rights of SteamVR" ($through -and (Apps 'elevated=1').Count -eq 1)
    } else { Check "$what`: directly, by one process" (!$through -and (Get-App).Count -eq 1) }
    $normal = Apps 'elevated=0'
    Check "$what`: the app has its normal rights$(if ($id) { ' and is the same one' })" ($normal.Count -eq 1 -and (!$id -or $normal[0].Id -eq $id))
    Check "$what`: the devices arrive, no fault is told" ([bool]((News) -match 'SteamVR connected') -and !((News) -match 'fault pc|no panel'))
    Remove-Item "$out\new.txt" -ErrorAction SilentlyContinue
    Start-Clients $side 'new' 2
    Lines "$out\new.txt" | Select-String 'start \d' | ForEach-Object { Write-Host "    $($_.Line)" }
    Check "$what`: SteamVR stays open for other programs" (!(Has "$T\logs\vrserver.txt" 'NamespaceServer shutting down'))
    Check "$what`: two other programs join" (@(Lines "$out\new.txt" | Select-String 'code 0 ').Count -eq 2)
    Tell
}
function End-Whole($what, $id) {
    Stop-SteamVR; $null = Wait-For 8 { (Get-App).Count -le $(if ($id) { 1 } else { 0 }) }; Start-Sleep 5
    Check "$what`: after SteamVR $(if ($id) { 'only the same app is left' } else { 'nothing is left' })" $(if ($id) { (Get-App).Count -eq 1 -and (Get-App)[0].Id -eq $id } else { (Get-App).Count -eq 0 })
}
# A desktop with the usual rights of the same person. The one of this machine belongs to another account.
function Set-Desktop {
    Set-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon' AutoRestartShell 0
    Get-Process explorer -ErrorAction SilentlyContinue | Stop-Process -Force; Start-Sleep 2
    Run m C:\Windows\explorer.exe; Start-Sleep 8
    Say "desktop of $((Get-CimInstance Win32_Process -Filter "Name='explorer.exe'" | ForEach-Object { (Invoke-CimMethod -InputObject $_ -MethodName GetOwner).User }) -join ', ')"
}
function Test-WholeA {
    Write-Host "`n######## $version in the tray, SteamVR changes its rights"
    Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 5; $id = (Get-App)[0].Id
    Start-Whole e; $null = Wait-For 40 { [bool]((News) -match 'card_refused') }
    Check 'first time as administrator: SteamVR does not know the app, the reason is told' ([bool]((News) -match 'fault pc.card_refused.access_denied'))
    Tell; End-Whole 'first time as administrator' $id
    Check 'now SteamVR knows the app' ((Get-Entry) -eq 'on')
    foreach ($s in @('second time as administrator', 'e'), @('normal', 'm'), @('administrator again', 'e'), @('normal again', 'm'), @('administrator a third time', 'e')) {
        Write-Host "`n==== $($s[0])"; Start-Whole $s[1]; Expect-Card $s[0] $s[1] $id
        if ($s[0] -match 'second') {
            $part = (Apps 'elevated=1')[0]; $c0 = $part.TotalProcessorTime.TotalMilliseconds; Start-Sleep 15; $part.Refresh()
            Write-Host ("  the part: {0:N1} MB private, {1:N1} MB in memory, {2:N2} % of one core; window {3}" -f ($part.PrivateMemorySize64 / 1MB), ($part.WorkingSet64 / 1MB), (($part.TotalProcessorTime.TotalMilliseconds - $c0) / 150), ($part.MainWindowHandle.ToInt64() -ne 0))
        }
        if ($s[0] -notmatch 'third') { End-Whole $s[0] $id }
    }
    Write-Host "`n==== the app ends in the middle"
    $script:toldApp = (Lines $appLog).Count; Get-Process -Id $id | Stop-Process -Force
    Check 'the part ends with the app' (Wait-For 10 { (Get-App).Count -eq 0 })
    Run m $app '-quiet'; $null = Wait-For 40 { [bool]((News) -match 'card_refused') }
    Check 'opened again: one copy, SteamVR is left alone and open' ((Get-App).Count -eq 1 -and !(Has "$T\logs\vrserver.txt" 'NamespaceServer shutting down')); Tell
}
function Test-WholeB {
    Set-Desktop
    Write-Host "`n######## $version, the setting off"
    Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 5
    Start-Whole e; $null = Wait-For 40 { [bool]((News) -match 'card_refused') }; Stop-SteamVR; Start-Sleep 6; End-App   # SteamVR has been seen with more rights
    Set-Settings $false $false
    Run m $app; $null = Wait-For 20 { Get-App }; Start-Sleep 7; $id = (Get-App)[0].Id
    Check 'off, the app runs: SteamVR may start the part' ((Get-Entry) -eq 'on')
    Start-Whole e; Expect-Card 'off, the app runs' 'e' $id; End-Whole 'off, the app runs' $id
    Start-Sleep 4; $null = (Get-Process -Id $id).CloseMainWindow(); $null = Wait-For 12 { !(Get-App) }
    Check 'off, the app has ended: SteamVR starts nothing' ((Get-App).Count -eq 0 -and (Get-Entry) -eq 'off')
    Start-Whole e; Start-Sleep 45; Check 'off, the app closed: nothing runs' ((Get-App).Count -eq 0); Stop-SteamVR
    Write-Host "`n######## the setting on, the app closed"
    Set-Settings $true $true; Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 7
    Check 'on: SteamVR may start it' ((Get-Entry) -eq 'on'); End-App
    Start-Whole e; Expect-Card 'on, the app closed' 'e' 0
    $id = @(Apps 'elevated=0')[0].Id; End-Whole 'on, the app closed' $id; End-App
    Write-Host "`n######## the app started as administrator by hand"
    Run e $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 6; $id = (Get-App)[0].Id
    Start-Whole e; Check 'app as administrator: the card is there, directly' ((Card 75) -and !((News) -match 'through_part=true')); Start-Sleep 65
    Check 'app as administrator: one copy after a minute' ((Get-App).Count -eq 1 -and (Get-App)[0].Id -eq $id); Tell; End-Whole 'app as administrator' $id
}
function Test-WholeC {
    Write-Host "`n######## repair $version"
    Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 5
    Start-Whole m; Check 'the app is in a normal SteamVR' (Card 75); Tell; Stop-SteamVR; Start-Sleep 4
    Check 'SteamVR knows the app' ((Get-Entry) -eq 'on')
    Check 'repair runs while the app is in the tray' ((Run-Setup $setup) -eq 'exit 0')
    $null = Wait-For 10 { !(Get-App) }; Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 7; $id = (Get-App)[0].Id
    Start-Whole e; Expect-Card 'the first SteamVR as administrator after the repair' 'e' $id
    Write-Host "`n==== setup while the card is there"
    $script:toldApp = (Lines $appLog).Count
    Check 'setup closes the app and its part' ((Run-Setup $setup) -eq 'exit 0'); $null = Wait-For 10 { !(Get-App) }
    Check 'no app or part is left' ((Get-App).Count -eq 0)
    Run m $app '-quiet'; $null = Wait-For 40 { [bool]((News) -match 'card_refused') }; Tell
    Check 'the app runs again, SteamVR stays open' ((Get-App).Count -eq 1 -and !(Has "$T\logs\vrserver.txt" 'NamespaceServer shutting down'))
    $id = (Get-App)[0].Id; End-Whole 'after the repair' $id
    Start-Whole e; Expect-Card 'the next SteamVR' 'e' $id; End-Whole 'the next SteamVR' $id
    Write-Host "`n==== uninstall"
    Write-Host "  before: $((Get-Content "$T\config\appconfig.json" -Raw) -replace '\s+', ' ')"
    $null = Run-Setup "$home2\Programs\Overlap VR\Uninstall.exe"; $null = Wait-For 40 { !(Test-Path $app) }
    Write-Host "  after:  $((Get-Content "$T\config\appconfig.json" -Raw) -replace '\s+', ' ')"
    Check 'uninstalled: no process, no program, no entry in SteamVR' ((Get-App).Count -eq 0 -and !(Test-Path $app) -and (Get-Entry) -eq 'none' -and !(Has "$T\config\appconfig.json" 'Overlap'))
}
# The picture of a normal process in the compositor of an elevated SteamVR.
function Test-Part {
    Clear-All; Start-SteamVR e
    foreach ($role in 'part', 'app', 'direct') { [IO.File]::WriteAllText("$T\$role.cmd", "@set OVERLAP_STEAMVR=C:\SteamVR`r`n@set OVERLAP_PART=$role`r`n@$T\part.exe -test.run TestLivePart -test.v > $out\part-$role.txt 2>&1`r`n@echo ended >> $out\part-$role.txt") }
    Run e "$T\part.cmd"; Start-Sleep 2; Run m "$T\app.cmd"
    $null = Wait-For 90 { (Has "$out\part-part.txt" '^ended') -and (Has "$out\part-app.txt" '^ended') }
    Run e "$T\direct.cmd"; $null = Wait-For 90 { Has "$out\part-direct.txt" '^ended' }
    foreach ($role in 'part', 'app', 'direct') { Write-Host "== $role"; Lines "$out\part-$role.txt" | ForEach-Object { Write-Host "  $_" }; Check "the $role" (Has "$out\part-$role.txt" '^--- PASS') }
}
# Pictures from memory, for a time when the graphics card has no room for the texture of the app. Only the test program says so.
function Test-Raw($side, $what = '') {
    Clear-All
    if ($what -ne 'asleep') {
        $c = Get-Content "$T\config\steamvr.vrsettings" -Raw | ConvertFrom-Json; $c | Add-Member power ([pscustomobject]@{ pauseCompositorOnStandby = $false }) -Force
        [IO.File]::WriteAllText("$T\config\steamvr.vrsettings", ($c | ConvertTo-Json -Depth 9), $utf8)
    }
    $load = Start-Process typeperf -ArgumentList '"\Processor(_Total)\% Processor Time" "\System\Processor Queue Length" "\Memory\Available MBytes" "\PhysicalDisk(_Total)\Avg. Disk Queue Length"', '-si 1', "-o $T\load.csv", '-y' -PassThru -WindowStyle Hidden
    Start-SteamVR $side; Set-Content "$T\end.txt" x; Remove-Item "$T\end.txt"
    $roles = if ($what) { @($what) } elseif ($side -eq 'e') { 'part', 'app' } else { @('direct') }
    foreach ($role in $roles) {
        $end = if ($role -ne 'part') { "@set OVERLAP_END=$T\end.txt`r`n@set OVERLAP_TRACE=$T\trace.txt`r`n" } else { '' }
        [IO.File]::WriteAllText("$T\$role.cmd", "@set OVERLAP_STEAMVR=C:\SteamVR`r`n@set OVERLAP_MEMORY=$role`r`n$end@$T\part.exe -test.run TestLiveMemory -test.v -test.timeout 40m > $out\raw-$role.txt 2>&1`r`n@echo ended >> $out\raw-$role.txt")
        Run $(if ($role -eq 'part' -or ($side -eq 'e' -and $what)) { 'e' } else { 'm' }) "$T\$role.cmd"; Start-Sleep 2
    }
    $last = $roles[-1]
    $there = Wait-For 2000 { (Test-Path "$T\end.txt") -or (Has "$out\raw-$last.txt" '^ended') }
    if ($there -and $what -eq 'asleep') { Write-Host '  another program comes and goes'; Run $side "$T\game.exe" "loop wake 2 3 2000 500 $out\wake.txt" }
    elseif ($there -and !$what) { Start-Sleep 2; Write-Host '  SteamVR is killed'; Get-Process vrserver -ErrorAction SilentlyContinue | Stop-Process -Force }
    foreach ($role in $roles) {
        $null = Wait-For 150 { Has "$out\raw-$role.txt" '^ended' }
        Write-Host "== $role"; Lines "$out\raw-$role.txt" | ForEach-Object { Write-Host "  $_" }
        Check "pictures from memory, $role" (Has "$out\raw-$role.txt" '^--- PASS')
    }
    $load | Stop-Process -Force -ErrorAction SilentlyContinue
    Lines "$T\logs\vrserver.txt" | Select-String 'standby|failed to start 10' | ForEach-Object { Write-Host "  vrserver: $($_.Line)" }
    # All that SteamVR says on this fresh machine, for a closer look.
    $keep = "$env:RUNNER_TEMP\pictures"; $null = New-Item -ItemType Directory -Force $keep
    Copy-Item "$T\logs\*.txt", "$T\trace.txt", "$T\load.csv", "$out\processes.txt", "$out\raw-*.txt" $keep -ErrorAction SilentlyContinue
}
# SteamVR starts the repaired app before the user opens it.
function Test-WholeD {
    Set-Desktop
    Add-Type 'using System; using System.Runtime.InteropServices; public static class Hold { [DllImport("ntdll.dll")] public static extern int NtSuspendProcess(IntPtr p); [DllImport("ntdll.dll")] public static extern int NtResumeProcess(IntPtr p); }'
    Write-Host "`n######## $version used once, repaired and not opened, then SteamVR as administrator"
    Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 5
    Start-Whole m; Check 'the app is in a normal SteamVR' (Card 75); Stop-SteamVR; Start-Sleep 3; End-App
    $words = ((Get-Content "$home2\Overlap VR\panel\app.vrmanifest" -Raw | ConvertFrom-Json).applications[0]).arguments
    Check "the card entry is on: '$words'" ((Get-Entry) -eq 'on' -and $words -eq '-quiet -card')
    Check 'repair without opening the app' ((Run-Setup $setup) -eq 'exit 0' -and (Get-App).Count -eq 0)
    Start-Whole e; Expect-Card 'not opened before' 'e' 0
    Check 'no app has started with the rights of SteamVR' (!((News) -match 'msg=start .*elevated=true'))
    $id = @(Apps 'elevated=0' | ForEach-Object Id)[0]; Stop-SteamVR; $null = Wait-For 8 { (Get-App).Count -le 1 }
    Check 'after SteamVR only the app is left' ((Get-App).Count -eq 1 -and $id -and (Get-App)[0].Id -eq $id)

    Write-Host "`n######## the app is killed while a call of the part into SteamVR hangs"
    End-App; Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 7
    Start-Whole e; Check 'the card is there through the part' ((Card 75) -and (Apps 'elevated=1').Count -eq 1)
    $held = @(Get-Process vrserver, vrcompositor); foreach ($p in $held) { $null = [Hold]::NtSuspendProcess($p.Handle) }; Start-Sleep 6
    Apps 'elevated=0' | Stop-Process -Force; $t0 = $clock.Elapsed.TotalSeconds
    $gone = Wait-For 20 { (Get-App).Count -eq 0 }
    Write-Host ("  the part is gone: {0}, after {1:N1} s" -f $gone, ($clock.Elapsed.TotalSeconds - $t0))
    Check 'the part ends although SteamVR does not answer' $gone
    foreach ($p in $held) { $null = [Hold]::NtResumeProcess($p.Handle) }; Stop-SteamVR; End-App
}
# The card has not left SteamVR: another program finds it there, and the app hears through its session what changes in SteamVR.
# The dashboard cannot open here, because it needs a graphics card.
function Ask-Card($side, $auto = '') {
    Remove-Item "$out\card.txt" -ErrorAction SilentlyContinue; Run $side "$T\game.exe" "card $out\card.txt io.github.haor.overlap.panel $auto".Trim()
    $null = Wait-For 60 { Has "$out\card.txt" 'card end' }; Lines "$out\card.txt" | ForEach-Object { Write-Host "    $_" }
    if ((Lines "$out\card.txt") -join ' ' -match 'of process (\d+)') { [int]$Matches[1] } else { 0 }
}
# An app that waits for the processor sees the gap late. Give it time before asking for the card.
function Left-Card { [bool]((News) -match 'the panel has left SteamVR') }
function Setting($want) { try { (Get-Content $state -Raw | ConvertFrom-Json).settings.withSteamVR -eq $want } catch { $false } }
function Expect-Alive($what, $side, $id) {
    $owner = if ($side -eq 'e') { @(Apps 'elevated=1' | ForEach-Object Id)[0] } else { $id }
    $has = Ask-Card $side 'off'; $off = Wait-For 40 { Setting $false }; $null = Ask-Card $side 'on'; $on = Wait-For 40 { Setting $true }
    if (Left-Card) { Check "$what`: the card has left after all, and it comes back" (Card 120); return }
    Check "$what`: SteamVR still has the card of the same process" ($has -and $has -eq $owner)
    Check "$what`: the app hears through its session what changes in SteamVR" ($off -and $on)
}
# The driver seems to be gone for a moment, while SteamVR goes on. The app closes its session and must get the card back.
function Test-Flap($side, $id) {
    $part = @(Apps 'elevated=1' | ForEach-Object Id)[0]; $script:toldApp = (Lines $appLog).Count
    Remove-Item "$out\flap.txt", "$out\pace.txt" -ErrorAction SilentlyContinue
    Run e "$T\game.exe" "pace $out\pace.txt $id 25000"; Start-Sleep 2
    Run m "$T\game.exe" "flap $out\flap.txt $(if ($mode -match '4$') { 4000 } else { 1500 })"
    $left = Wait-For 15 { [bool]((News) -match 'the panel has left SteamVR') }
    $null = Wait-For 30 { Has "$out\pace.txt" 'pace end' }; $left = Wait-For 45 { Left-Card }
    foreach ($line in @(Lines "$out\flap.txt") + @(Lines "$out\pace.txt")) { Write-Host "  $line" }
    (News) | ForEach-Object { Write-Host "    log: $($_.Substring(11, [math]::Min(200, $_.Length - 11)))" }
    # An app without a processor for seconds can miss the gap. Its session goes on then, and the card must be there all the time.
    if ($left) { Expect-Card 'after that' $side $id } else { Expect-Alive 'the app has missed the gap' $side $id }
    if ($side -eq 'e') { Check 'after that: it is still the same part' ($part -and @(Apps 'elevated=1' | ForEach-Object Id)[0] -eq $part) }
}
# The same short gap many times, most of them in the first minute of a SteamVR, when this machine has the least time for the app.
# Two things can be missed: the gap itself, or only the look of the card, which comes twice a second while the driver is away for
# two seconds. The card has not left SteamVR then, and must still be there.
function Test-Flaps {
    Set-Settings $true $false; Run m "$T\tick.exe" "$out\tick.txt"
    Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 5; $id = (Get-App)[0].Id
    $at = { param($text) $l = (News) -match $text | Select-Object -First 1; if ("$l" -match 'T(\d\d:\d\d:\d\d\.\d+)') { $Matches[1] } else { '-' } }
    $count = 0; $unseen = 0; $stayed = 0; $lostCard = 0
    foreach ($cycle in 1..$(if ($mode -match 'q') { 2 } else { 4 })) {
        Start-Whole m; Check "SteamVR $cycle`: the card is there" (Card 90)
        foreach ($round in 1..3) {
            $count++; $script:toldApp = (Lines $appLog).Count; Remove-Item "$out\flap.txt", "$out\pace.txt" -ErrorAction SilentlyContinue
            Run e "$T\game.exe" "pace $out\pace.txt $id 14000"; $null = Wait-For 30 { Has "$out\pace.txt" 'pace begin' }
            Run m "$T\game.exe" "flap $out\flap.txt 1500"; $null = Wait-For 60 { (Has "$out\pace.txt" 'pace end') -and (Has "$out\flap.txt" 'flap') }
            $pace = @(Lines "$out\pace.txt"); $gaps = @($pace | Select-String 'did not run.*, (\d+) ms' | ForEach-Object { [int]$_.Matches[0].Groups[1].Value })
            $null = Wait-For 45 { Left-Card }; $seen = & $at 'has ended'; $left = & $at 'panel has left'; $back = $false
            if ($left -ne '-') { $back = Card 90 }
            Write-Host "  SteamVR $cycle round $round`: noticed $seen, card left $left, back $(& $at 'panel is in SteamVR'), longest time without the processor $(($gaps | Measure-Object -Maximum).Maximum) ms"
            if ($left -eq '-') { Expect-Alive "SteamVR $cycle round $round" m $id; if (Left-Card) { $seen = & $at 'has ended'; $left = & $at 'panel has left'; $back = Card 1 } }
            if ($seen -eq '-') { $unseen++ } elseif ($left -eq '-') { $stayed++ } elseif (!$back) { $lostCard++ }
            if ($seen -eq '-' -or $left -eq '-' -or !$back) {
                $pace | ForEach-Object { Write-Host "    $_" }; (News) | ForEach-Object { Write-Host "    log: $($_.Substring(11, [math]::Min(180, $_.Length - 11)))" }
            }
        }
        Stop-SteamVR; Start-Sleep 3
    }
    # Both answers of the proof itself: with the card, and without the app.
    Start-Whole m; $null = Card 90; $script:toldApp = (Lines $appLog).Count; Expect-Alive 'proof with a card' m $id
    $tick = @(Lines "$out\tick.txt"); $tick -match 'updates=' | Select-Object -Last 1 | ForEach-Object { Write-Host "  a program that is not ours: $_" }
    $tick -match 's late' | ForEach-Object { Write-Host "    $_" }
    # Without "keep running" the closed window ends the app, and it writes what it has measured.
    Run m $app; $null = Wait-For 30 { (Get-App)[0].MainWindowHandle.ToInt64() -ne 0 }; Start-Sleep 3; $null = (Get-App)[0].CloseMainWindow(); $null = Wait-For 40 { !(Get-App) }
    Lines $appLog | Select-String 'msg=cost' | ForEach-Object { Write-Host "  the app: $($_.Line -replace '^.*msg=cost ')" }
    End-App; Check 'proof without the app: SteamVR has no card' ((Ask-Card m) -eq 0)
    Write-Host "  $count gaps: $unseen not seen, $stayed seen but the card stayed, $lostCard without the card afterwards"
    Check 'the card is back after each gap that has closed it' ($lostCard -eq 0)
    $keep = "$env:RUNNER_TEMP\pictures"; $null = New-Item -ItemType Directory -Force $keep; Copy-Item $appLog, "$out\tick.txt", "$out\processes.txt", "$T\logs\*.txt" $keep -ErrorAction SilentlyContinue
}
# The app gets no processor at all, because it is held: during the whole gap, or from the moment that it has seen the gap.
function Test-WholeG {
    Add-Type 'using System; using System.Runtime.InteropServices; public static class Hold { [DllImport("ntdll.dll")] public static extern int NtSuspendProcess(IntPtr p); [DllImport("ntdll.dll")] public static extern int NtResumeProcess(IntPtr p); }'
    Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 5; $held = (Get-App)[0]; $id = $held.Id
    Start-Whole m; Check 'the card is there' (Card 90); Start-Sleep 60   # the dashboard of this machine has given up by then
    foreach ($round in 1..3) {
        $script:toldApp = (Lines $appLog).Count; Remove-Item "$out\flap.txt" -ErrorAction SilentlyContinue
        $null = [Hold]::NtSuspendProcess($held.Handle); Run m "$T\game.exe" "flap $out\flap.txt 1500"
        $null = Wait-For 40 { Has "$out\flap.txt" 'flap 0' }; $null = [Hold]::NtResumeProcess($held.Handle); Start-Sleep 5
        $seen = [bool]((News) -match 'has ended'); $left = [bool]((News) -match 'panel has left')
        Write-Host "  held during the gap $round`: noticed $seen, card left $left"
        Check "held during the gap $round`: the app cannot see it, and the card does not leave" (!$seen -and !$left)
        Expect-Alive "held during the gap $round" m $id
    }
    foreach ($round in 1..6) {
        $script:toldApp = (Lines $appLog).Count; Remove-Item "$out\flap.txt" -ErrorAction SilentlyContinue
        Run m "$T\game.exe" "flap $out\flap.txt 1500"; $until = $clock.Elapsed.TotalSeconds + 40
        while ($clock.Elapsed.TotalSeconds -lt $until -and !((News) -match 'has ended')) { Start-Sleep -Milliseconds 15 }
        $null = [Hold]::NtSuspendProcess($held.Handle); Start-Sleep 3; $null = [Hold]::NtResumeProcess($held.Handle); Start-Sleep 4
        $seen = [bool]((News) -match 'has ended'); $left = [bool]((News) -match 'panel has left')
        Write-Host "  held after the gap was seen $round`: noticed $seen, card left $left"
        if ($left) { Check "held after the gap was seen $round`: the card comes back" (Card 60) } else { Expect-Alive "held after the gap was seen $round" m $id }
    }
    End-App; Check 'proof without the app: SteamVR has no card, and nobody hears it' ((Ask-Card m 'off') -eq 0 -and !(Wait-For 8 { Setting $false }))
    $keep = "$env:RUNNER_TEMP\pictures"; $null = New-Item -ItemType Directory -Force $keep; Copy-Item $appLog, "$out\processes.txt", "$T\logs\*.txt" $keep -ErrorAction SilentlyContinue
}
# SteamVR dies without a word and starts again at once. The app stays in the tray.
function Test-Crash($what, $side, $id) {
    Write-Host "`n==== $what"; $script:toldApp = (Lines $appLog).Count; $t0 = $clock.Elapsed.TotalSeconds
    Get-Process vrserver | Stop-Process -Force
    Check "$what`: the app sees it" (Wait-For 15 { [bool]((News) -match 'the panel has left SteamVR') })
    Write-Host ("  after {0:N1} s" -f ($clock.Elapsed.TotalSeconds - $t0))
    Stop-SteamVR; Start-Whole $side; Expect-Card $what $side $id
}
function Test-WholeE($side) {
    $load = Start-Process typeperf -ArgumentList '"\Processor(_Total)\% Processor Time" "\System\Processor Queue Length"', '-si 1', "-o $T\load.csv", '-y' -PassThru -WindowStyle Hidden
    Write-Host "`n######## $version, the card comes back, SteamVR $(if ($side -eq 'e') { 'as administrator' } else { 'normal' })"
    Run m $app '-quiet'; $null = Wait-For 20 { Get-App }; Start-Sleep 5; $id = (Get-App)[0].Id
    if ($side -eq 'e') { Start-Whole e; $null = Wait-For 40 { [bool]((News) -match 'card_refused') }; Stop-SteamVR; Start-Sleep 3 }
    Start-Whole $side; Expect-Card 'at first' $side $id
    Write-Host "`n==== the driver seems to be gone"; Test-Flap $side $id
    Test-Crash 'SteamVR dies' $side $id
    if ($side -eq 'e') {
        Write-Host "`n==== only the part dies"; $script:toldApp = (Lines $appLog).Count
        if (Apps 'elevated=1') { Apps 'elevated=1' | Stop-Process -Force }
        # The app makes and removes a file in this folder at each attempt to get the card.
        $folder = "$home2\Overlap VR\panel"; $last = [IO.Directory]::GetLastWriteTimeUtc($folder); $began = [DateTime]::UtcNow; $tries = @()
        while (([DateTime]::UtcNow - $began).TotalSeconds -lt 75) {
            $at = [IO.Directory]::GetLastWriteTimeUtc($folder)
            if ($at -ne $last) { if (!$tries -or ($at - $tries[-1]).TotalMilliseconds -gt 500) { $tries += $at }; $last = $at }
            Start-Sleep -Milliseconds 50
        }
        $steps = for ($i = 1; $i -lt $tries.Count; $i++) { ($tries[$i] - $tries[$i - 1]).TotalSeconds }
        Write-Host ("  attempts after s: {0}" -f (($tries | ForEach-Object { '{0:N1}' -f ($_ - $began).TotalSeconds }) -join ' ')); Tell
        Check "the part dies: $($tries.Count) attempts in 75 s, never two within 8 s" ($tries.Count -ge 2 -and @($steps | Where-Object { $_ -lt 8 }).Count -eq 0)
        Check 'the part dies: the app stays, and tells it once' (@((News) -match 'card_refused').Count -eq 1 -and (Get-App).Count -eq 1 -and (Get-App)[0].Id -eq $id)
        Start-Clients e 'new' 2
        Check 'the part dies: SteamVR stays open' (!(Has "$T\logs\vrserver.txt" 'NamespaceServer shutting down'))
        Stop-SteamVR; Start-Whole e; Expect-Card 'the next SteamVR after that' e $id
    } else { Test-Crash 'SteamVR dies again' $side $id }
    End-Whole 'at the end' $id
    $load | Stop-Process -Force -ErrorAction SilentlyContinue
    $keep = "$env:RUNNER_TEMP\pictures"; $null = New-Item -ItemType Directory -Force $keep
    Copy-Item "$T\logs\*.txt", "$T\load.csv", "$out\processes.txt", $appLog $keep -ErrorAction SilentlyContinue
}
switch -Regex ($mode) {
    # Can the real compositor run on a machine without a graphics card?
    '^rights-compositor$' {
        Clear-All
        Run e C:\SteamVR\bin\win64\vrserver.exe '--keepalive'; Start-Sleep 3
        Run e "$T\game.exe" "loop overlay 2 1 0 60000 $out\overlay.txt 90000"
        $null = Wait-For 70 { Has "$T\logs\vrcompositor.txt" 'Startup Complete|graceful|Failed' }
        Get-Process vrcompositor -ErrorAction SilentlyContinue | ForEach-Object { Say "compositor cpu $($_.CPU) s, $([int]($_.WorkingSet64/1MB)) MB" }
        Get-Content "$out\overlay.txt" | ForEach-Object { Write-Host "  $_" }
        Lines "$T\logs\vrcompositor.txt" | Select-Object -Last 90 | ForEach-Object { Write-Host "    $($_.Substring(0, [math]::Min(200, $_.Length)))" }
    }
    '^rights-probe' {
        foreach ($round in 1..$(if ($mode -eq 'rights-probe1') { 1 } else { 2 })) {
            Clear-All
            if ($round -eq 2) {
                $get = Start-Process "$T\dd\DepotDownloader.exe" -ArgumentList '-app 250820 -os windows -osarch 64 -dir C:\SteamVR -max-downloads 32' -PassThru -WindowStyle Hidden -RedirectStandardOutput "$T\dd2.txt"
                $null = $get.WaitForExit(400000); Say 'all of SteamVR is here'; Get-Content "$T\dd2.txt" | Select-Object -Last 2
            }
            Run m C:\SteamVR\bin\win64\vrserver.exe '--keepalive'; Start-Sleep 5
            Say "round $round, running: $(@(Get-Process vrserver -ErrorAction SilentlyContinue).Count)"
            Get-Content "$T\logs\vrserver.txt" | Select-Object -First 90 | ForEach-Object { Write-Host "    $($_.Substring(0, [math]::Min(220, $_.Length)))" }
        }
    }
    '^rights-auto-e$' { Test-Auto e }
    '^rights-auto-m$' { Test-Auto m }
    '^whole-a' { Test-WholeA; if ($bad) { throw "$bad checks failed" } }
    '^rights-raw-e' { Test-Raw e; if ($bad) { throw "$bad checks failed" } }
    '^rights-raw-c' { Test-Raw e control; if ($bad) { throw "$bad checks failed" } }
    '^rights-raw-s' { Test-Raw m asleep; if ($bad) { throw "$bad checks failed" } }
    '^rights-raw-m' { Test-Raw m; if ($bad) { throw "$bad checks failed" } }
    '^rights-part$' { Test-Part; if ($bad) { throw "$bad checks failed" } }
    '^whole-d$' { Test-WholeD; if ($bad) { throw "$bad checks failed" } }
    '^whole-e(-before)?$' { Test-WholeE e; if ($bad) { throw "$bad checks failed" } }
    '^whole-g' { Test-WholeG; if ($bad) { throw "$bad checks failed" } }
    '^whole-flaps' { Test-Flaps; if ($bad) { throw "$bad checks failed" } }
    '^whole-f[24]?$' { Test-WholeE m; if ($bad) { throw "$bad checks failed" } }
    '^whole-c$' { Test-WholeC; if ($bad) { throw "$bad checks failed" } }
    '^whole-b$' { Test-WholeB; if ($bad) { throw "$bad checks failed" } }
    '^admin-app$' { Test-AdminApp; if ($bad) { throw "$bad checks failed" } }
    '^elevated$' { Test-Elevated; if ($bad) { throw "$bad checks failed" } }
    '^elevated-control$' { Test-Elevated; if (!$bad) { throw 'The fault of 0.13.5 did not show, so this test proves nothing' }; Write-Host "the control fails as it must: $bad checks" }
    '^rights-a$' { Test-Case 'SteamVR elevated, app 0.13.5 without rights, new programs elevated' e e 'mapp' 1 }
    '^rights-b$' {
        Test-Case 'SteamVR elevated, no app, new programs elevated' e e '' 1
        Test-Case 'SteamVR elevated, no app, new programs without rights' e m '' 0
        Test-Case 'all elevated, app 0.13.5 elevated' e e 'eapp' 1
    }
    '^rights-c$' {
        Test-Case 'nobody elevated, app 0.13.5' m m 'mapp' 1
        Test-Case 'SteamVR elevated, a plain overlay client without rights instead of the app' e e 'mprobe' 0
    }
}
Say 'end'
exit 0
