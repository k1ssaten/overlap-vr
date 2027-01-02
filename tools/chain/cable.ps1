# Give the runner a virtual sound cable: what a program plays on "CABLE Input" can be recorded from "CABLE Output".
$ErrorActionPreference = 'Stop'
if ($env:RUNNER_ENVIRONMENT -ne 'github-hosted') { throw 'This installs a driver. Use it only on a GitHub-hosted runner.' }
Set-Location $env:RUNNER_TEMP
Invoke-WebRequest https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack43.zip -OutFile cable.zip
if ((Get-FileHash cable.zip).Hash -ne '66FD0A4D9F4896FF41632B7E3D53892C085C4561F53E8AE8D0F0BC10EEDD1CDD') { throw 'another file' }
Expand-Archive cable.zip cable
# Without this, Windows asks whether to trust the publisher.
$signature = Get-AuthenticodeSignature cable\vbaudio_cable64_win7.cat
if ($signature.Status -ne 'Valid') { throw 'the driver is not signed' }
$store = [Security.Cryptography.X509Certificates.X509Store]::new('TrustedPublisher', 'LocalMachine')
$store.Open('ReadWrite')
$store.Add($signature.SignerCertificate)
$store.Close()
Start-Process cable\VBCABLE_Setup_x64.exe -ArgumentList '-i', '-h' -Wait
foreach ($root in 'HKLM', 'HKCU') {
  foreach ($apps in '', '\NonPackaged') {
    $path = "${root}:\SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone$apps"
    $null = New-Item $path -Force
    Set-ItemProperty $path Value Allow
  }
}
pip install -q sounddevice numpy
if ($LASTEXITCODE) { throw 'pip' }
foreach ($i in 1..20) {
  if (Get-CimInstance Win32_SoundDevice -Filter "Name like 'VB-Audio%' and Status='OK'") { return }
  Start-Sleep 1
}
throw 'the cable does not come up'
