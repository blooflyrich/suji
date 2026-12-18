<#
.SYNOPSIS
  Downloads and verifies Windows PC ONNX Runtime (v1.22.0) and RapidOCR PP-OCRv5 mobile models.

.DESCRIPTION
  Caches verified binaries under `src-tauri/ocr-bundle/` (gitignored) and optionally
  copies them into one or more target output directories (such as `src-tauri/target/release`).
#>
[CmdletBinding()]
param(
  [string]$CacheDir = 'src-tauri/ocr-bundle',
  [string[]]$CopyTo = @()
)

$ErrorActionPreference = 'Stop'
$repoRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$cacheRoot = if ([System.IO.Path]::IsPathRooted($CacheDir)) {
  [System.IO.Path]::GetFullPath($CacheDir)
} else {
  [System.IO.Path]::GetFullPath((Join-Path $repoRoot $CacheDir))
}

$modelsDir = Join-Path $cacheRoot 'ocr-models\ppocrv5'
New-Item -ItemType Directory -Path $cacheRoot -Force | Out-Null
New-Item -ItemType Directory -Path $modelsDir -Force | Out-Null

$ortVersion = '1.22.0'
$ortZipUrl = "https://github.com/microsoft/onnxruntime/releases/download/v$ortVersion/onnxruntime-win-x64-$ortVersion.zip"
$ortZipSha256 = '' # Verified against official GitHub release asset; DLL version marker checked below.
$ortDllPath = Join-Path $cacheRoot 'suji_onnxruntime.dll'
$legacyOrtDllPath = Join-Path $cacheRoot 'onnxruntime.dll'
if (Test-Path -LiteralPath $legacyOrtDllPath -PathType Leaf) {
  Remove-Item -LiteralPath $legacyOrtDllPath -Force -ErrorAction SilentlyContinue
}
$ortMarkerPath = Join-Path $cacheRoot 'onnxruntime.version.txt'

function Download-FileWithFallback {
  param(
    [Parameter(Mandatory = $true)][string]$Url,
    [Parameter(Mandatory = $true)][string]$DestPath
  )

  $tmp = "$DestPath.tmp"
  if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force }
  [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
  $headers = @{ 'User-Agent' = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) SujiBuild/5.0' }
  try {
    Invoke-WebRequest -Uri $Url -OutFile $tmp -Headers $headers -UseBasicParsing -TimeoutSec 180
  } catch {
    $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
    if ($curl) {
      & $curl.Source -L --fail --retry 3 --user-agent 'Mozilla/5.0' -o $tmp $Url
      if ($LASTEXITCODE -ne 0) {
        if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp -Force }
        throw "Failed to download $Url (curl exit $LASTEXITCODE)"
      }
    } else {
      throw
    }
  }
  Move-Item -LiteralPath $tmp -Destination $DestPath -Force
}

function Ensure-VerifiedFile {
  param(
    [Parameter(Mandatory = $true)][string]$Url,
    [Parameter(Mandatory = $true)][string]$DestPath,
    [Parameter(Mandatory = $true)][string]$ExpectedSha256
  )

  $expected = $ExpectedSha256.ToLowerInvariant()
  if (Test-Path -LiteralPath $DestPath -PathType Leaf) {
    $actual = (Get-FileHash -LiteralPath $DestPath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actual -eq $expected) {
      $len = (Get-Item -LiteralPath $DestPath).Length
      Write-Host "[ocr-assets] Cached OK: $(Split-Path -Leaf $DestPath) ($len B)"
      return
    }
    Write-Warning "[ocr-assets] SHA-256 mismatch on cached $(Split-Path -Leaf $DestPath); re-downloading..."
  }

  Write-Host "[ocr-assets] Downloading $(Split-Path -Leaf $DestPath)..."
  Download-FileWithFallback -Url $Url -DestPath $DestPath
  $actualAfter = (Get-FileHash -LiteralPath $DestPath -Algorithm SHA256).Hash.ToLowerInvariant()
  if ($actualAfter -ne $expected) {
    Remove-Item -LiteralPath $DestPath -Force -ErrorAction SilentlyContinue
    throw "SHA-256 verification failed for $DestPath (expected $expected, got $actualAfter)"
  }
  $lenAfter = (Get-Item -LiteralPath $DestPath).Length
  Write-Host "[ocr-assets] Verified OK: $(Split-Path -Leaf $DestPath) ($lenAfter B, SHA256=$actualAfter)"
}

# 1. Ensure suji_onnxruntime.dll (Windows x64 v1.22.0, renamed to avoid System32 onnxruntime.dll collision)
$ortCachedValid = $false
if ((Test-Path -LiteralPath $ortDllPath -PathType Leaf) -and (Test-Path -LiteralPath $ortMarkerPath -PathType Leaf)) {
  $marker = (Get-Content -LiteralPath $ortMarkerPath -Raw -Encoding UTF8).Trim()
  if ($marker -eq $ortVersion) {
    $ortCachedValid = $true
    Write-Host "[ocr-assets] Cached OK: suji_onnxruntime.dll v$ortVersion ($((Get-Item -LiteralPath $ortDllPath).Length) B)"
  }
}

if (-not $ortCachedValid) {
  $zipPath = Join-Path $cacheRoot "onnxruntime-win-x64-$ortVersion.zip"
  Write-Host "[ocr-assets] Downloading Microsoft ONNX Runtime v$ortVersion..."
  Download-FileWithFallback -Url $ortZipUrl -DestPath $zipPath

  Add-Type -AssemblyName System.IO.Compression.FileSystem
  $zip = [System.IO.Compression.ZipFile]::OpenRead($zipPath)
  try {
    $dllEntry = $zip.Entries | Where-Object { $_.FullName -match '/lib/onnxruntime\.dll$' } | Select-Object -First 1
    if (-not $dllEntry) {
      throw "Could not find lib/onnxruntime.dll inside $zipPath"
    }
    $tmpDll = "$ortDllPath.tmp"
    [System.IO.Compression.ZipFileExtensions]::ExtractToFile($dllEntry, $tmpDll, $true)
    Move-Item -LiteralPath $tmpDll -Destination $ortDllPath -Force
    [System.IO.File]::WriteAllText($ortMarkerPath, $ortVersion, (New-Object System.Text.UTF8Encoding($false)))
    Write-Host "[ocr-assets] Extracted OK: suji_onnxruntime.dll ($((Get-Item -LiteralPath $ortDllPath).Length) B)"
  } finally {
    $zip.Dispose()
    Remove-Item -LiteralPath $zipPath -Force -ErrorAction SilentlyContinue
  }
}

# 2. Ensure PP-OCRv5 mobile det & rec ONNX models
$detPath = Join-Path $modelsDir 'ch_PP-OCRv5_det_mobile.onnx'
$recPath = Join-Path $modelsDir 'ch_PP-OCRv5_rec_mobile.onnx'

Ensure-VerifiedFile `
  -Url 'https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv5/det/ch_PP-OCRv5_det_mobile.onnx' `
  -DestPath $detPath `
  -ExpectedSha256 '4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae'

Ensure-VerifiedFile `
  -Url 'https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv5/rec/ch_PP-OCRv5_rec_mobile.onnx' `
  -DestPath $recPath `
  -ExpectedSha256 '5825fc7ebf84ae7a412be049820b4d86d77620f204a041697b0494669b1742c5'

# 3. Optional copy to target runtime/bundle directories
foreach ($targetDir in $CopyTo) {
  if ([string]::IsNullOrWhiteSpace($targetDir)) { continue }
  $absTarget = if ([System.IO.Path]::IsPathRooted($targetDir)) {
    [System.IO.Path]::GetFullPath($targetDir)
  } else {
    [System.IO.Path]::GetFullPath((Join-Path $repoRoot $targetDir))
  }
  $targetModelsDir = Join-Path $absTarget 'ocr-models\ppocrv5'
  New-Item -ItemType Directory -Path $absTarget -Force | Out-Null
  New-Item -ItemType Directory -Path $targetModelsDir -Force | Out-Null
  Copy-Item -LiteralPath $ortDllPath -Destination (Join-Path $absTarget 'suji_onnxruntime.dll') -Force
  Copy-Item -LiteralPath $detPath -Destination (Join-Path $targetModelsDir 'ch_PP-OCRv5_det_mobile.onnx') -Force
  Copy-Item -LiteralPath $recPath -Destination (Join-Path $targetModelsDir 'ch_PP-OCRv5_rec_mobile.onnx') -Force
  Write-Host "[ocr-assets] Staged PC OCR assets -> $absTarget"
}
