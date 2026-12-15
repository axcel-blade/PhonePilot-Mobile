# Creates the private key that signs PhonePilot's APK, outside this repository.
# Run it once. Android only accepts updates that are signed with the same key, so back the folder up.
$ErrorActionPreference = 'Stop'

$folder = Join-Path $env:USERPROFILE '.phonepilot-signing'
$store = Join-Path $folder 'phonepilot.p12'
$settings = Join-Path $folder 'signing.properties'
if ((Test-Path $store) -or (Test-Path $settings)) {
    throw "$folder already has a key. A new one could not update apps signed with the old one."
}
$keytool = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\keytool.exe' } else { 'keytool' }

# Only this Windows user may open the folder.
New-Item -ItemType Directory -Force $folder | Out-Null
$user = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
icacls $folder /inheritance:r /grant:r "*${user}:(OI)(CI)F" | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Could not protect $folder." }

$bytes = New-Object byte[] 32
$random = [Security.Cryptography.RandomNumberGenerator]::Create()
$random.GetBytes($bytes)
$password = -join ($bytes | ForEach-Object { $_.ToString('x2') })

# Passed in the environment, because other programs can see command lines.
$env:PHONEPILOT_KEY_PASSWORD = $password
try {
    # keytool reports progress as errors, which would stop this script.
    $ErrorActionPreference = 'Continue'
    & $keytool -genkeypair -keystore $store -storetype PKCS12 -alias phonepilot -keyalg RSA `
        -keysize 4096 -validity 10950 -dname 'CN=PhonePilot' '-storepass:env' PHONEPILOT_KEY_PASSWORD
    $code = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    if ($code -ne 0) { throw 'keytool could not create the key.' }
} finally {
    Remove-Item Env:PHONEPILOT_KEY_PASSWORD
}
[IO.File]::WriteAllText($settings, "storeFile=phonepilot.p12`nkeyAlias=phonepilot`npassword=$password`n")
Write-Output "Created $store"
Write-Output 'Back up this whole folder somewhere safe and private. Never commit or share it.'
