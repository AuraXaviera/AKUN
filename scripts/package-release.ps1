# Collects the files of a GitHub release in dist/<version>/: both APKs, the Windows PC tool and
# their SHA-256 checksums. Run scripts/verify-all.ps1 first; this only packs what it built.
$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$gradle = Get-Content (Join-Path $repoRoot "android\app\build.gradle.kts") -Raw
if ($gradle -notmatch 'versionName = "([^"]+)"') { throw "versionName not found in build.gradle.kts" }
$version = $Matches[1]
if (-not (Test-Path (Join-Path $repoRoot "android\keystore.properties"))) {
    throw "android/keystore.properties is missing, so the APKs are signed with the public debug key. Do not release them."
}

$apkDir = Join-Path $repoRoot "android\app\build\outputs\apk\release"
$built = (Get-Content (Join-Path $apkDir "output-metadata.json") -Raw | ConvertFrom-Json).elements[0].versionName
if ($built -ne $version) { throw "The built APKs are version $built, not $version. Run scripts/verify-all.ps1." }

$tool = Join-Path $repoRoot "rust\target\release\akun-mcp.exe"
$out = Join-Path $repoRoot "dist\$version"
New-Item -ItemType Directory -Force -Path $out | Out-Null
foreach ($abi in "arm64-v8a", "x86_64") {
    Copy-Item (Join-Path $apkDir "app-$abi-release.apk") (Join-Path $out "AKUN-$version-$abi.apk") -Force
}
$zip = Join-Path $out "akun-mcp-$version-windows-x64.zip"
Compress-Archive -LiteralPath $tool, (Join-Path $repoRoot "LICENSE") -DestinationPath $zip -Force

$names = "AKUN-$version-arm64-v8a.apk", "AKUN-$version-x86_64.apk", "akun-mcp-$version-windows-x64.zip"
$sums = foreach ($n in $names) {
    "{0}  {1}" -f (Get-FileHash (Join-Path $out $n) -Algorithm SHA256).Hash.ToLower(), $n
}
[IO.File]::WriteAllText((Join-Path $out "SHA256SUMS.txt"), ($sums -join "`n") + "`n")
Get-ChildItem $out | Select-Object Name, Length
