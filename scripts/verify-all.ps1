$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$cargoBin = Join-Path $env:USERPROFILE ".cargo\bin"
if (Test-Path $cargoBin) { $env:PATH = "$cargoBin;$env:PATH" }

$env:LIBSQLITE3_FLAGS = "-DSQLITE_OMIT_LOAD_EXTENSION -DSQLITE_OMIT_DEPRECATED -DSQLITE_OMIT_PROGRESS_CALLBACK"

Write-Host "=== 1. Rust Workspace Tests ===" -ForegroundColor Cyan
Push-Location (Join-Path $repoRoot "rust")
try {
    & cargo test --workspace
    if ($LASTEXITCODE -ne 0) { throw "cargo test failed" }
    & cargo build --release -p akun-mcp
    if ($LASTEXITCODE -ne 0) { throw "akun-mcp release build failed" }
    $mcpBin = Join-Path $repoRoot "rust\target\release\akun-mcp.exe"
    $mcpMb = [Math]::Round((Get-Item $mcpBin).Length / 1MB, 3)
    Write-Host "akun-mcp.exe size: $mcpMb MB (gate <= 3.5 MB)" -ForegroundColor Green
}
finally {
    Pop-Location
}

Write-Host "=== 2. Build Android Rust JNI Libraries ===" -ForegroundColor Cyan
& (Join-Path $repoRoot "scripts\build-rust-android.ps1") -Targets @("arm64-v8a", "x86_64")

Write-Host "=== 3. Android Verification, Hallmark Audit & Release APK ===" -ForegroundColor Cyan
Push-Location (Join-Path $repoRoot "android")
try {
    & .\gradlew.bat verifyHallmarkTokens testDebugUnitTest lintRelease assembleRelease
    if ($LASTEXITCODE -ne 0) { throw "Gradle verification failed" }

    $apk = Join-Path $repoRoot "android\app\build\outputs\apk\release\app-arm64-v8a-release.apk"
    $apkRoot = Join-Path $repoRoot "AKUN-arm64-release.apk"
    Copy-Item -LiteralPath $apk -Destination $apkRoot -Force
    $apkMb = [Math]::Round((Get-Item $apkRoot).Length / 1MB, 3)
    Write-Host "arm64-v8a Release APK size: $apkMb MB -> $apkRoot (gate <= 4.0 MB)" -ForegroundColor Green
}
finally {
    Pop-Location
}
