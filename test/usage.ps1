$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Remove-Item Env:GH_TOKEN -ErrorAction SilentlyContinue
$entry = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\io.github.haor.overlap'
$normal = "$env:LOCALAPPDATA\Overlap VR"
$demo = "$env:LOCALAPPDATA\Overlap VR Demo"
if ($env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or (Test-Path $entry) -or (Test-Path $normal) -or (Test-Path $demo)) { throw 'Requires an empty hosted runner' }
$sha = [ordered]@{
    '0.13.3' = '66e4be371fd2eafa11b3368557903ee825c7e592296c8eb2e235cb6af63b27b1'
    '0.13.4' = '43b424b099f907a65310d18fce866360514a2a2ac89529c21b12c7439baef20e'
    '0.13.5' = '5f59bf1877ec39fd1f1f988163265c507429b7fc55b295c12cbc7384abe9c2ef'
}
Add-Type @'
using System;
using System.Runtime.InteropServices;
public class Focus {
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr win);
    [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr win);
}
'@
Add-Type -AssemblyName System.Windows.Forms
function Sample-Desktop($kind) {
    Start-Sleep -Seconds 2
    $app.Refresh()
    if ($app.HasExited) { throw 'Unexpected exit' }
    $cpu = $app.TotalProcessorTime.TotalMilliseconds
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $focus = 0
    $visible = 0
    $bytes = @()
    foreach ($i in 1..18) {
        Start-Sleep -Seconds 1
        [System.Windows.Forms.Application]::DoEvents()
        $app.Refresh()
        if ($app.HasExited) { throw 'Unexpected exit' }
        $win = $app.MainWindowHandle
        if ($win -ne [IntPtr]::Zero -and ![Focus]::IsIconic($win)) {
            $visible++
            if ([Focus]::GetForegroundWindow() -eq $win) { $focus++ }
        }
        $bytes += $app.PrivateMemorySize64
    }
    $total = $watch.Elapsed.TotalSeconds
    $cost = ($app.TotalProcessorTime.TotalMilliseconds - $cpu) / $total / 10
    $mem = ($bytes | Measure-Object -Average).Average / 1MB
    Write-Host ('{0} {1} cpu={2:F3}% private={3:F2}MiB elapsed={4:F2} visible={5} focused={6}' -f $version,$kind,$cost,$mem,$total,$visible,$focus)
}
$env:MYGO_LOCALE='en'
foreach ($version in $sha.Keys) {
    $file = "Overlap-VR-$version-setup.exe"
    $setup = "$env:RUNNER_TEMP\$file"
    Invoke-WebRequest "https://github.com/$env:GITHUB_REPOSITORY/releases/download/v$version/$file" -UseBasicParsing -OutFile $setup -TimeoutSec 120
    if ((Get-FileHash $setup).Hash -ne $sha[$version]) { throw 'Wrong file' }
    $installer = Start-Process $setup -ArgumentList '/S' -PassThru
    if (!$installer.WaitForExit(90000) -or $installer.ExitCode) { throw 'Setup' }
    $info = Get-ItemProperty $entry
    if ($info.DisplayVersion -ne $version) { throw 'Registration' }
    $exe = Join-Path $info.InstallLocation 'Overlap.exe'
    $null = New-Item $normal -ItemType Directory -Force
    [IO.File]::WriteAllText("$normal\state.json", '{"id":"fixture","settings":{"checkUpdates":false,"keepRunning":true}}')
    $app = Start-Process $exe -ArgumentList '-quiet' -PassThru
    try { Sample-Desktop 'idle' } finally { if (!$app.HasExited) { $app.Kill(); $null=$app.WaitForExit(5000) } }
    $app = Start-Process $exe -ArgumentList '-demo' -PassThru
    try {
        $log = "$demo\log.txt"
        $watch = [Diagnostics.Stopwatch]::StartNew()
        do {
            Start-Sleep 1
            if ($app.HasExited -or $watch.Elapsed.TotalSeconds -gt 80) { throw 'Demo startup' }
        } until ((Test-Path $log) -and (Select-String -Path $log -Pattern 'the panel is closed' -Quiet) -and (Select-String -Path $log -Pattern ' -> aligned' -Quiet))
        Write-Host "$version synchronized, simulated panel closed"
        $app.Refresh()
        $null = [Focus]::SetForegroundWindow($app.MainWindowHandle)
        Sample-Desktop 'foreground'
        $form = New-Object System.Windows.Forms.Form
        try {
            $form.Text = 'Other window'
            $form.Show()
            $form.Activate()
            [System.Windows.Forms.Application]::DoEvents()
            $null = [Focus]::SetForegroundWindow($form.Handle)
            Sample-Desktop 'background'
        } finally { $form.Close(); $form.Dispose() }
        if (!$app.CloseMainWindow()) { throw 'Tray' }
        Sample-Desktop 'tray'
        $last = Get-Content $log | Select-String ' -> [a-z_]+' | Select-Object -Last 1
        if ($last.Line -notmatch ' -> aligned') { throw 'No longer aligned' }
    } finally { if (!$app.HasExited) { $app.Kill(); $null=$app.WaitForExit(5000) } }
    Move-Item $demo "$demo-$version"
    $remove = Start-Process (Join-Path $info.InstallLocation 'Uninstall.exe') -ArgumentList '/S' -PassThru
    if (!$remove.WaitForExit(60000)) { throw 'Remove' }
    Start-Sleep 2
    if ((Test-Path $entry) -or (Test-Path $exe)) { throw 'Removal incomplete' }
}
exit 0
