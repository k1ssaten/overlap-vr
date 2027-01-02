# The runner receives a compiled test program only. Keep the binary's
# revision and digest separate from the installer version.
function Test-PowerSuite {
    $file = Get-Package $plan.powerTag 'power.test.exe'
    if ((Get-FileHash $file).Hash -ne $plan.powerHash) { throw 'Power test digest' }
    $script:stage = 'Windows station power tests'
    $cases = @(& $file '-test.list=^Test' | Where-Object { $_ -match '^Test[A-Za-z0-9_]+$' })
    if ($LASTEXITCODE -or !$cases.Count) { throw 'No tests discovered' }
    $lines = & $file '-test.run=^Test' '-test.count=1' '-test.v' '-test.timeout=120s' 2>&1
    $code = $LASTEXITCODE
    $passed = @($lines -match '^--- PASS: Test')
    $skipped = @($lines -match '^--- SKIP: Test')
    $failed = @($lines -match '^--- FAIL: Test')
    Write-Host "CHECK Windows power discovered=$($cases.Count) passed=$($passed.Count) skipped=$($skipped.Count) failed=$($failed.Count) exit=$code"
    foreach ($line in $failed) {
        if ($line -match '^--- FAIL: (Test[A-Za-z0-9_]+) ') { Write-Host "FAIL $($Matches[1])" }
    }
    if ($code -or $passed.Count -ne $cases.Count) { throw 'Power tests' }
    Write-Host "PASS Windows station power $($passed.Count) tests"
}

function Test-ReturnToPrevious($from) {
    $statePath = "$data\state.json"
    $previous = Get-Package 'v0.13.5' 'Overlap-VR-0.13.5-setup.exe'
    $start = if ($from -eq '0.13.5') { $previous } else { Get-Package "v$from" "Overlap-VR-$from-setup.exe" }
    $next = Get-Package "v$($plan.version)" "Overlap-VR-$($plan.version)-setup.exe"
    Seed-SteamVR
    Seed-Room
    $seed = Get-Content $statePath -Raw | ConvertFrom-Json
    $seed.settings | Add-Member NoteProperty together $false
    $seed.settings | Add-Member NoteProperty withSteamVR $true
    $pair = [guid]::NewGuid().ToString('N')
    $seed | Add-Member NoteProperty headsets @(@{ id='fixture-1234'; model='Fixture'; name='Fixture'; key=$pair })
    Write-Text $statePath ($seed | ConvertTo-Json -Depth 8)
    $station = 'LHB-{0:00000000}' -f 1

    function Check-Profile($theme) {
        $state = Get-Content $statePath -Raw | ConvertFrom-Json
        if ($state.id -ne $seed.id -or @($state.headsets).Count -ne 1 -or $state.headsets[0].id -ne 'fixture-1234' -or
            $state.headsets[0].key -cne $pair -or $state.headsets[0].name -ne 'Fixture' -or $state.headsets[0].model -ne 'Fixture') { throw 'Pairing changed' }
        $prefs = $state.settings
        if ($prefs.checkUpdates -ne $false -or !$prefs.stationPower -or !$prefs.keepRunning -or !$prefs.withSteamVR -or
            $prefs.together -ne $false -or $prefs.appearance -ne $theme) { throw 'Settings changed' }
        if (@($state.powerRoom.PSObject.Properties).Count -ne 2) { throw 'Room size' }
        foreach ($n in 1,2) {
            $id = 'LHB-{0:00000000}' -f $n
            if ($state.powerRoom.$id -is [string] -or $state.powerRoom.$id -ne 2) { throw 'Legacy power room changed' }
        }
    }
    function Save-Theme($theme) {
        $choice = Wait-Until "Appearance $theme" { Named "Appearance $theme" } 10
        Start-Sleep -Milliseconds 650
        Click-At $choice
        $null = Wait-Until "Save $theme through the installed app" {
            (Get-Content $statePath -Raw | ConvertFrom-Json).settings.appearance -eq $theme
        } 8
        Check-Profile $theme
    }
    function Inspect-Settings($name) {
        Press 'Settings'
        $null = Wait-Until 'The previous pairing is displayed' {
            $text = Get-Texts $app.MainWindowHandle
            $text -match 'Paired headsets' -and $text -match 'Remove'
        } 10
        Save-Picture $name
    }

    Install-App $start $from
    Open-App 'en'
    Inspect-Settings 'original-light'
    Save-Theme 'Dark'
    Close-App
    Write-Host "PASS original $from saved the room, preferences and pairing"
    Install-App $next $plan.version
    Open-App 'en'
    Inspect-Settings 'upgrade-dark'
    Check-Profile 'dark'
    Close-App

    # An adapter-free VM cannot send a real sleep command. Use a synthetic
    # success for one saved station, then require the new app to rewrite it.
    $snapshot = Get-Content $statePath -Raw | ConvertFrom-Json
    $snapshot | Add-Member -Force NoteProperty powerSleep @{ $station = $true }
    Write-Text $statePath ($snapshot | ConvertTo-Json -Depth 10)
    Open-App 'en'
    Inspect-Settings 'new-with-sleep'
    Save-Theme 'Light'
    Close-App
    $snapshot = Get-Content $statePath -Raw | ConvertFrom-Json
    if ($snapshot.powerSleep.$station -isnot [bool] -or !$snapshot.powerSleep.$station) { throw 'New app did not preserve the sleep flag' }
    Write-Host 'PASS new version wrote powerSleep and preserved legacy data'

    Install-App $previous '0.13.5'
    $snapshot = Get-Content $statePath -Raw | ConvertFrom-Json
    if (!$snapshot.powerSleep.$station) { throw 'Installer replaced the profile before the old app could read it' }
    Open-App 'en'
    Inspect-Settings 'rollback-light'
    Check-Profile 'light'
    Save-Theme 'Dark'
    Close-App
    $kept = [bool](Get-Content $statePath -Raw | ConvertFrom-Json).powerSleep.$station
    Write-Host "CHECK 0.13.5 retained the new optional flag after a save=$kept"
    Open-App 'en'
    Inspect-Settings 'rollback-reopened-dark'
    Check-Profile 'dark'
    Close-App
    Write-Host "PASS $from to $($plan.version) to 0.13.5, preferences and pairing intact after edit and restart"
}
