# One command: prepare + publish a GitHub release in the public releases repo (needs `gh` logged in).
# Usage: .\tools\publish-release.ps1 -Apk C:\path\app-debug.apk -Notes "What changed"
param([Parameter(Mandatory)][string]$Apk, [string]$Notes = "", [string]$Repo = "jmesrafael/pxl-perf-releases")
& "$PSScriptRoot\make-update-manifest.ps1" -Apk $Apk -Notes $Notes -Repo $Repo
$root = Split-Path $PSScriptRoot -Parent
$ver = (Get-Content (Join-Path $root "release\version.json") -Raw | ConvertFrom-Json)
$tag = "v$($ver.versionName)-$($ver.versionCode)"
gh release create $tag (Join-Path $root "release\PixelPerfect-debug.apk") (Join-Path $root "release\version.json") --repo $Repo --title "PixelPerfect $($ver.versionName)" --notes $(if ($Notes) { $Notes } else { "PixelPerfect $($ver.versionName)" }) --latest
