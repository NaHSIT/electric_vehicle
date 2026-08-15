param(
    [switch]$Clean
)

$ErrorActionPreference = "Stop"
$project = Join-Path $PSScriptRoot "..\app"
if (-not $env:JAVA_HOME) {
    Write-Error "Set JAVA_HOME to a local JDK/JBR before building."
    exit 1
}
$env:GRADLE_USER_HOME = Join-Path $env:USERPROFILE ".gradle"

if (-not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    throw "找不到 Android Studio JDK：$env:JAVA_HOME"
}

Push-Location $project
try {
    if ($Clean) {
        & .\gradlew.bat clean
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    & .\gradlew.bat :app:assembleRelease --no-daemon
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    Write-Host "正式 APK：$project\app\build\outputs\apk\release\app-release.apk"
}
finally {
    Pop-Location
}
