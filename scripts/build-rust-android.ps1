param(
    [string[]]$Targets = @("arm64-v8a", "x86_64"),
    [switch]$Debug
)

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$rustDir = Join-Path $repoRoot "rust"
$jniOut = Join-Path $repoRoot "android\app\src\main\jniLibs"

# Ensure cargo is on PATH
$cargoBin = Join-Path $env:USERPROFILE ".cargo\bin"
if (Test-Path $cargoBin) {
    $env:PATH = "$cargoBin;$env:PATH"
}

# Locate Android NDK
$ndkRoot = $env:ANDROID_NDK_HOME
if (-not $ndkRoot -or -not (Test-Path $ndkRoot)) {
    $sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }
    $ndkDir = Get-ChildItem (Join-Path $sdkRoot "ndk") -Directory | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $ndkDir) { throw "Android NDK not found under $sdkRoot\ndk" }
    $ndkRoot = $ndkDir.FullName
}

$llvmBin = Join-Path $ndkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin"
if (-not (Test-Path $llvmBin)) { throw "NDK LLVM bin not found: $llvmBin" }

# Amalgamation-safe SQLite flags (strictly excludes OMIT_DESERIALIZE / FOREIGN_KEY / ALTERTABLE / TRIGGER)
$env:LIBSQLITE3_FLAGS = "-DSQLITE_OMIT_LOAD_EXTENSION -DSQLITE_OMIT_DEPRECATED -DSQLITE_OMIT_PROGRESS_CALLBACK"

$profile = if ($Debug) { "debug" } else { "release" }
$profileFlag = if ($Debug) { @() } else { @("--release") }

$abiMap = @{
    "arm64-v8a" = @{ Triple = "aarch64-linux-android"; Clang = "aarch64-linux-android26-clang.cmd" }
    "x86_64"    = @{ Triple = "x86_64-linux-android";  Clang = "x86_64-linux-android26-clang.cmd" }
}

Push-Location $rustDir
try {
    foreach ($abi in $Targets) {
        if (-not $abiMap.ContainsKey($abi)) { throw "Unsupported ABI: $abi" }
        $triple = $abiMap[$abi].Triple
        $clang = Join-Path $llvmBin $abiMap[$abi].Clang
        $ar = Join-Path $llvmBin "llvm-ar.exe"
        $envTripleUpper = $triple.Replace("-", "_").ToUpperInvariant()
        $envTripleLower = $triple.Replace("-", "_")

        Set-Item -Path "Env:CARGO_TARGET_${envTripleUpper}_LINKER" -Value $clang
        Set-Item -Path "Env:CC_${envTripleLower}" -Value $clang
        Set-Item -Path "Env:AR_${envTripleLower}" -Value $ar

        Write-Host "Building akun-ffi for $abi ($triple, $profile)..." -ForegroundColor Cyan
        if ($Debug) {
            & cargo build -p akun-ffi --target $triple
        } else {
            & cargo build -p akun-ffi --target $triple --release
        }
        if ($LASTEXITCODE -ne 0) { throw "cargo build failed for $abi" }

        $soSrc = Join-Path $rustDir "target\$triple\$profile\libakun_core.so"
        $abiOut = Join-Path $jniOut $abi
        New-Item -ItemType Directory -Force -Path $abiOut | Out-Null
        Copy-Item -LiteralPath $soSrc -Destination (Join-Path $abiOut "libakun_core.so") -Force

        $bytes = (Get-Item (Join-Path $abiOut "libakun_core.so")).Length
        $mb = [Math]::Round($bytes / 1MB, 3)
        Write-Host "Copied $abi/libakun_core.so ($mb MB / $bytes bytes)" -ForegroundColor Green
    }
}
finally {
    Pop-Location
}
