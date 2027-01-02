# One second is within the replacement deadline, five and thirty are beyond it.
# This process holds a real handle. The installed app is a separate process.
function Check-Lock($kind, [int]$seconds) {
    $version = if ($kind -eq 'control') { '0.13.4' } else { $plan.version }
    $setup = Get-Package "v$version" "Overlap-VR-$version-setup.exe"
    $log = "$data\log.txt"
    $auto = $kind -in 'renew','repair'
    $dll = $kind -eq 'repair'
    $target = $paths
    $pending = "$paths.new-*"
    $action = if ($auto) { 'driver renewed' } else { 'driver installed' }
    if (Get-Process vrserver,vrmonitor,vrcompositor -ErrorAction SilentlyContinue) { throw 'Unexpected VR session' }
    Seed-SteamVR
    if ($auto) {
        # Renew starts with genuinely different driver files. Repair starts
        # with a valid registration in the same folder but a changed manifest.
        Install-App $setup $version
        Open-App 'en'
        Press 'Install driver'
        $null = Wait-Until 'First installation' { (Get-Drivers) -match 'driver-' }
        $old = @(Get-Drivers)[0]
        $null = Wait-Until 'First installation acknowledged' { !(Find 'Install driver') }
        Close-App
        if ($dll) {
            $target = "$old\bin\win64\driver_overlap.dll"
            $manifest = "$old\driver.vrdrivermanifest"
            $expected = (Get-FileHash $manifest).Hash
            $original = (Get-FileHash $target).Hash
            [IO.File]::AppendAllText($manifest, [Environment]::NewLine)
            $pending = "$(Split-Path $old)\.install-*"
        } else { Set-OlderDriver }
    } else {
        Install-App $setup $version
        Open-App 'en'
        $button = Wait-Until 'First install button' { Find 'Install driver' }
    }

    function Complete-Driver {
        $drivers = @(Get-Drivers)
        if ($drivers.Count -ne 1 -or (Split-Path $drivers[0] -Leaf) -ne "driver-$version") { return $false }
        if (!(Test-Path "$($drivers[0])\bin\win64\driver_overlap.dll")) { return $false }
        if ($dll) { return (Get-FileHash $manifest).Hash -eq $expected -and (Get-FileHash $target).Hash -eq $original }
        return $true
    }
    function Result-Line { (Select-String -Path $log -SimpleMatch $action | Select-Object -Last 1).Line }
    function Error-Kind($line) {
        foreach ($code in 5,32) {
            $message = [ComponentModel.Win32Exception]::new($code).Message
            if ($line -and $line.Contains($message)) { return "matches-$code" }
        }
        if ($line -match 'error=<nil>') { return 'none' }
        return 'other'
    }

    $script:stage = 'Hold the target against replacement'
    $hold = [IO.File]::Open($target,'Open','Read','ReadWrite')
    $clock = [Diagnostics.Stopwatch]::StartNew()
    try {
        if ($auto) { Open-App 'en' }
        else { $button.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke() }
        # From the first observable pending write or the immediate failure.
        $null = Wait-Until 'The app attempts the change' { (Test-Path $pending) -or (Result-Line) } 10
        $start = $clock.ElapsedMilliseconds
        $seen = Test-Path $pending
        $resultAt = -1
        $timer = [Diagnostics.Stopwatch]::StartNew()
        while ($timer.ElapsedMilliseconds -lt 1000*$seconds) {
            if ($resultAt -lt 0 -and (Result-Line)) { $resultAt = $timer.ElapsedMilliseconds }
            if (!$captured -and $seconds -ge 5 -and $timer.ElapsedMilliseconds -gt 2600) {
                $captured = $true
                $visible = (Get-Texts $app.MainWindowHandle) -match 'Another program is using the file'
                Save-Picture "$kind-$seconds-held"
                Write-Host "CHECK held-message=$visible"
            }
            Start-Sleep -Milliseconds 80
        }
        $duration = $timer.ElapsedMilliseconds
    } finally { $hold.Dispose() }

    $null = Wait-Until 'The driver operation returns' { Result-Line } 6
    $line = Result-Line
    $code = Error-Kind $line
    $released = $timer.ElapsedMilliseconds - $duration
    $name = Split-Path $target -Leaf
    Write-Host "CHECK $kind target=$name pending=$seen start=${start}ms held=${duration}ms resultDuringHold=${resultAt}ms afterRelease=${released}ms result=$code"
    $script:stage = 'Check the outcome without pressing again'
    Start-Sleep -Milliseconds 750
    $ready = Complete-Driver
    $text = Get-Texts $app.MainWindowHandle
    $permission = $text -match 'No write permission'
    $generic = $text -match 'unknown reason'
    $retry = Find 'Install driver'
    Write-Host "CHECK after release: complete=$ready retry=$([bool]$retry) permission=$permission generic=$generic"
    Save-Picture "$kind-$seconds-released"
    if ($seconds -ge 5 -and (!$visible -or $permission)) { throw 'Missing file-in-use guidance' }
    if ($auto -and !$ready) {
        $null = Wait-Until 'Background recovery without a press' { Complete-Driver } 33
        $ready = $true
        $ms = $timer.ElapsedMilliseconds - $duration
        Write-Host "PASS background renewal after release in $ms ms"
        Save-Picture "$kind-$seconds-auto"
    }
    if (!$auto -and $seconds -ge 5 -and $ready) { throw 'Unexpected manual install completion' }
    if (!$ready) {
        Start-Sleep 4
        $ready = Complete-Driver
        Write-Host "CHECK five seconds after release: complete=$ready retry=$([bool](Find 'Install driver'))"
        if (!$ready) {
            if ($auto -and @(Get-Drivers)[0] -ne $old) { throw 'The failed renewal lost the old registration' }
            if (!$auto -and @(Get-Drivers).Count) { throw 'Partial first registration' }
            if (Test-Path $pending) { throw 'Pending files left behind' }
            if (!(Find 'Install driver')) { throw 'No way to retry' }
            Click-Mouse 'Install driver'
            $null = Wait-Until 'One new press repairs the driver' { Complete-Driver } 8
            Write-Host 'PASS one manual retry after release'
        }
    }
    $null = Wait-Until 'Show the next page' { !(Find 'Install driver') -and (Find 'Settings') } 6
    if (!$ready) { Save-Picture "$kind-$seconds-retried" }
    if ($kind -ne 'control' -and $seconds -eq 1 -and (!$ready -or !$seen)) { throw 'Short lock not handled' }
    Write-Host "PASS $kind $seconds s, recovered without another press=$ready"
    Close-App
}

function Check-Access($readonly) {
    Seed-SteamVR
    Install-App (Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe") $plan.version
    Open-App 'en'
    $null = Wait-Until 'Install action ready' { Find 'Install driver' }
    $script:stage = 'Prepare the permission control'
    $parentDir = Split-Path $paths
    $before = Get-Acl $paths
    $dirAcl = Get-Acl $parentDir
    $sid = [Security.Principal.WindowsIdentity]::GetCurrent().User
    try {
        if ($readonly) { (Get-Item $paths).IsReadOnly = $true }
        else {
            # Deny replacement of this file. Keep creation of other files possible.
            $acl = Get-Acl $paths
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid,'WriteData,AppendData,Delete','Deny'))
            Set-Acl $paths $acl
            $acl = Get-Acl $parentDir
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid,'DeleteSubdirectoriesAndFiles','Deny'))
            Set-Acl $parentDir $acl
            Write-Text "$parentDir\other.txt" 'ok'
            if ((Get-Item $paths).IsReadOnly) { throw 'ACL test is read-only' }
        }
        Press 'Install driver'
        $null = Wait-Until 'No write permission' { (Get-Texts $app.MainWindowHandle) -match 'No write permission' } 9
        if ((Get-Texts $app.MainWindowHandle) -match 'Another program is using the file' -or @(Get-Drivers).Count) { throw 'False file-in-use report or registration' }
        Save-Picture $mode
        Write-Host "PASS $mode permission message and no false sharing error"
    } finally {
        if ($readonly) { (Get-Item $paths).IsReadOnly = $false }
        else { Set-Acl $parentDir $dirAcl; Set-Acl $paths $before }
    }
    Press 'Install driver'
    $null = Wait-Until 'Install after restoring permission' { (Get-Drivers) -match 'driver-' }
    Close-App
}

function Check-Running($upgrade) {
    $version = $plan.version
    $setup = Get-Package "v$version" "Overlap-VR-$version-setup.exe"
    Install-SteamVR
    Initialize-Runtime
    if ($upgrade) { Install-App (Get-Package 'v0.13.3' 'Overlap-VR-0.13.3-setup.exe') '0.13.3' }
    else { Install-App $setup $version }
    Open-App 'en'
    Press 'Install driver'
    $null = Wait-Until 'First driver ready' { (Get-Drivers) -match 'driver-' }
    $old = @(Get-Drivers)[0]
    $null = Wait-Until 'First driver acknowledged' { !(Find 'Install driver') }
    Close-App
    if ($upgrade) { Install-App $setup $version }
    else { [IO.File]::AppendAllText("$old\driver.vrdrivermanifest", [Environment]::NewLine) }
    $server = Start-Server
    try {
        $null = Wait-Until 'Active Overlap DLL' { Select-String -Path C:\vr\logs\vrserver.txt -Pattern 'Loaded server driver overlap ' -Quiet } 25
        if ($upgrade) { $hold = [IO.File]::Open($paths,'Open','Read','ReadWrite') }
        try {
            Open-App 'en'
            $reason = if ($upgrade) { 'Another program is using the file' } else { 'Quit SteamVR and try again' }
            $null = Wait-Until 'Startup explains failed renewal' { (Find 'Install driver') -and (Get-Texts $app.MainWindowHandle) -match $reason } 12
            Save-Picture "$mode-before"
            Click-Mouse 'Install driver'
            $null = Wait-Until 'Manual install failed' { Select-String -Path "$data\log.txt" -Pattern 'a press failed' -Quiet } 8
            foreach ($n in 1..6) {
                Start-Sleep -Seconds 1
                if ($server.HasExited -or (Get-Texts $app.MainWindowHandle) -notmatch $reason) { throw "Message disappeared at $n s" }
                if ($n -in 1,6) {
                    Save-Picture "$mode-$n"
                    $img = [Drawing.Bitmap]::new("$pictures\$mode-$n.png")
                    $red = 0
                    try {
                        for ($y=150; $y -lt $img.Height-55; $y+=2) {
                            for ($x=12; $x -lt $img.Width*.38; $x+=2) {
                                $c = $img.GetPixel($x,$y)
                                if ($c.R -gt 175 -and ($c.R-$c.G) -gt 80 -and ($c.R-$c.B) -gt 70) { $red++ }
                            }
                        }
                    } finally { $img.Dispose() }
                    Write-Host "CHECK $mode at $n s, red=$red"
                    if ($red -lt 20) { throw 'No red message' }
                }
            }
            Write-Host "PASS $mode red error remains until the next action"
        } finally { if ($hold) { $hold.Dispose() } }
    } finally {
        $failedAt = $script:stage
        Stop-Server
        $script:stage = $failedAt
    }
    Close-App
}
