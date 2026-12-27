param(
  [string]$Apk = 'app/build/outputs/apk/debug/app-debug.apk',
  [Parameter(Mandatory)][string]$OutputDirectory
)
$ErrorActionPreference='Stop'
Set-Location -LiteralPath $PSScriptRoot
$apkPath=(Resolve-Path -LiteralPath $Apk).Path
$sourcePath=(Resolve-Path -LiteralPath 'build/sdk-compliance/libusb-corresponding-source.zip').Path
$metadata=Get-Content -LiteralPath 'build/sdk-compliance/libusb-provenance.json' -Raw | ConvertFrom-Json
if((Get-FileHash -LiteralPath $sourcePath -Algorithm SHA256).Hash -ne $metadata.sourceSha256){
  throw 'libusb corresponding source does not match the build manifest; rerun build-sdk.ps1 and rebuild the APK.'
}
$output=[IO.Path]::GetFullPath($OutputDirectory,$PSScriptRoot)
if(Test-Path -LiteralPath $output){throw 'OutputDirectory must not already exist.'}
# Read the APK itself, not a potentially stale staging directory.
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip=[IO.Compression.ZipFile]::OpenRead($apkPath)
try{
  $libusb=$zip.GetEntry('lib/arm64-v8a/libusb-1.0.so')
  if(!$libusb){throw 'APK does not contain arm64-v8a libusb.'}
  $stream=$libusb.Open()
  try{$binaryHash=(Get-FileHash -InputStream $stream -Algorithm SHA256).Hash}
  finally{$stream.Dispose()}
  if($binaryHash -ne $metadata.binarySha256){
    throw 'APK libusb does not match the staged source; build-sdk.ps1 and APK rebuild are required.'
  }
  $notices=@('assets/viture/LICENSE','assets/viture/NOTICE',
    'assets/third-party/PMSW-LICENSE.txt','assets/third-party/FreeRDP.txt',
    'assets/third-party/OpenSSL.txt','assets/third-party/uriparser.txt',
    'assets/third-party/FreeRDP-source-revision.txt','assets/third-party/Android-cpufeatures-NOTICE.txt')
  if($zip.GetEntry('lib/arm64-v8a/libc++_shared.so')){
    if($zip.GetEntry('assets/third-party/libc++_shared-NOTICE.txt')){
      $notices+='assets/third-party/libc++_shared-NOTICE.txt'
    }else{
      $notices+=@('assets/third-party/Android-NDK-NOTICE.txt','assets/third-party/Android-NDK-toolchain-NOTICE.txt')
    }
  }
  foreach($notice in $notices){
    if(!$zip.GetEntry($notice)){throw "APK missing required notice: $notice"}
  }
  New-Item -ItemType Directory -Path $output | Out-Null
  Copy-Item -LiteralPath $apkPath -Destination (Join-Path $output 'PMSW.apk')
  Copy-Item -LiteralPath $sourcePath -Destination (Join-Path $output 'libusb-corresponding-source.zip')
  foreach($notice in $notices){
    $relative=$notice.Substring('assets/'.Length)
    $path=Join-Path (Join-Path $output 'notices') $relative
    New-Item -ItemType Directory -Force -Path (Split-Path $path -Parent) | Out-Null
    [IO.Compression.ZipFileExtensions]::ExtractToFile($zip.GetEntry($notice),$path,$false)
  }
  Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'BUILD.md') -Destination (Join-Path $output 'BUILD.md')
  $hashes=Get-ChildItem -LiteralPath $output -File -Recurse | Sort-Object FullName | ForEach-Object {
    $hash=(Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    $relative=[IO.Path]::GetRelativePath($output,$_.FullName).Replace('\','/')
    "$hash  $relative"
  }
  [IO.File]::WriteAllLines((Join-Path $output 'SHA256SUMS.txt'),[string[]]$hashes)
  Write-Host "Local distribution materials prepared: $output"
  Write-Host 'This is not permission to distribute. Review all license obligations and signing before publishing.'
}
finally{$zip.Dispose()}
