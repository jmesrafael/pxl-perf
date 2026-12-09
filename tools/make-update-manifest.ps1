# Copies the freshly built APK into site/ and writes site/version.json (version from app/build.gradle.kts, SHA-256 of the APK).
# Usage: .\tools\make-update-manifest.ps1 -Apk C:\path\app-debug.apk [-Notes "What changed"]
param([Parameter(Mandatory)][string]$Apk, [string]$Notes = "")
$root = Split-Path $PSScriptRoot -Parent
$gradle = Get-Content (Join-Path $root "app\build.gradle.kts") -Raw
$code = [int]([regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value)
$name = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
$dest = Join-Path $root "site\PixelPerfect-debug.apk"
Copy-Item $Apk $dest -Force
$sha = (Get-FileHash $dest -Algorithm SHA256).Hash.ToLower()
[ordered]@{ versionCode = $code; versionName = $name; apkUrl = "PixelPerfect-debug.apk"; sha256 = $sha; notes = $Notes } |
  ConvertTo-Json | Set-Content (Join-Path $root "site\version.json") -Encoding utf8
"version.json written: $name ($code), sha256 $sha"
