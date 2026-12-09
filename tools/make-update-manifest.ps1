# Prepares a release: copies the built APK + writes version.json into release\ (version read from app\build.gradle.kts).
# Usage: .\tools\make-update-manifest.ps1 -Apk C:\path\app-debug.apk [-Notes "What changed"] [-Repo jmesrafael/pxl-perf-releases]
param([Parameter(Mandatory)][string]$Apk, [string]$Notes = "", [string]$Repo = "jmesrafael/pxl-perf-releases")
$root = Split-Path $PSScriptRoot -Parent
$gradle = Get-Content (Join-Path $root "app\build.gradle.kts") -Raw
$code = [int]([regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value)
$name = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
$out = Join-Path $root "release"; New-Item -ItemType Directory -Force $out | Out-Null
$dest = Join-Path $out "PixelPerfect-debug.apk"
Copy-Item $Apk $dest -Force
$sha = (Get-FileHash $dest -Algorithm SHA256).Hash.ToLower()
[ordered]@{ versionCode = $code; versionName = $name; apkUrl = "https://github.com/$Repo/releases/latest/download/PixelPerfect-debug.apk"; sha256 = $sha; notes = $Notes } |
  ConvertTo-Json | Set-Content (Join-Path $out "version.json") -Encoding utf8
"Prepared v$name (code $code) in $out ; sha256 $sha"
