param(
    [switch]$Release,
    [string[]]$Targets = @("arm64-v8a", "x86_64")
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$CoreDir = Join-Path $RepoRoot "core"
$JniLibsDir = Join-Path $RepoRoot "android\app\src\main\jniLibs"
$KotlinOutDir = Join-Path $RepoRoot "android\app\src\main\java"

New-Item -ItemType Directory -Force -Path $JniLibsDir, $KotlinOutDir | Out-Null

$ndkArgs = @("ndk", "--platform", "26", "-o", $JniLibsDir)
foreach ($t in $Targets) {
    $ndkArgs += @("-t", $t)
}
$ndkArgs += @("build", "--offline")
if ($Release) {
    $ndkArgs += "--release"
}

Write-Host "Building Rust native libraries for: $($Targets -join ', ')"
Push-Location $CoreDir
try {
    & cargo @ndkArgs
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    Pop-Location
}

$firstLib = Join-Path $JniLibsDir "$($Targets[0])\libtoothpick_core.so"
Write-Host "Generating UniFFI Kotlin bindings from $firstLib"
Push-Location $CoreDir
try {
    & cargo run --offline --bin uniffi-bindgen -- generate --library $firstLib --language kotlin --out-dir $KotlinOutDir
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    Pop-Location
}

Write-Host "Rust build + UniFFI bindings complete."
