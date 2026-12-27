param(
  [string]$LibUsbOverride,
  [string]$LibUsbSourceArchive
)
$ErrorActionPreference="Stop"
$PSNativeCommandUseErrorActionPreference=$true
Set-Location -LiteralPath $PSScriptRoot
$sdk=if($env:VITURE_SDK_ROOT){(Resolve-Path -LiteralPath $env:VITURE_SDK_ROOT).Path}else{throw 'Set VITURE_SDK_ROOT to the separately obtained SDK directory'}
$android=if($env:ANDROID_SDK_ROOT){$env:ANDROID_SDK_ROOT}elseif($env:ANDROID_HOME){$env:ANDROID_HOME}else{throw 'Set ANDROID_SDK_ROOT or ANDROID_HOME'}
$bin=Join-Path $android 'ndk\27.3.13750724\toolchains\llvm\prebuilt\windows-x86_64\bin'
$dest='app/src/main/jniLibs/arm64-v8a'
$noticeDest='app/src/main/assets/third-party'
$compliance='build/sdk-compliance'
if([bool]$LibUsbOverride -ne [bool]$LibUsbSourceArchive){
  throw 'Supply both -LibUsbOverride and its complete corresponding -LibUsbSourceArchive, or neither.'
}
$usbBinary=if($LibUsbOverride){(Resolve-Path -LiteralPath $LibUsbOverride).Path}else{Join-Path $sdk 'android/arm64-v8a/libusb-1.0.so'}
$usbSource=if($LibUsbSourceArchive){(Resolve-Path -LiteralPath $LibUsbSourceArchive).Path}else{Join-Path $sdk 'third_party/libusb-1.0.29-source.zip'}
foreach($file in @($usbBinary,$usbSource,(Join-Path $sdk 'LICENSE'),(Join-Path $sdk 'NOTICE'))){
  if(!(Test-Path -LiteralPath $file -PathType Leaf)){throw "Required SDK component or corresponding source missing: $file"}
}
if([IO.Path]::GetExtension($usbSource) -ne '.zip'){throw 'libusb corresponding source must be a ZIP archive with source and build scripts.'}
# Check replacement compatibility: 64-bit Android arm64 ELF, name and 16 KiB alignment.
$header=& "$bin\llvm-readelf.exe" -h $usbBinary
if(!($header -match 'Class:\s+ELF64') -or !($header -match 'Machine:\s+AArch64')){throw 'Expected an Android arm64-v8a libusb shared library'}
if(!((& "$bin\llvm-readelf.exe" -d $usbBinary) -match '\(SONAME\).*\[libusb-1\.0\.so\]')){throw 'Expected libusb-1.0.so SONAME'}
$segments=@(& "$bin\llvm-readelf.exe" -lW $usbBinary | Select-String '^\s+LOAD\s' | ForEach-Object { ($_.Line.Trim() -split '\s+')[-1] })
if(!$segments.Count -or @($segments | Where-Object { [Convert]::ToInt64($_.Substring(2),16) -lt 16384 }).Count){throw '16 KiB ELF alignment required for libusb'}
New-Item -ItemType Directory -Force $dest,app/src/main/assets/viture,$noticeDest,$compliance | Out-Null
Copy-Item -LiteralPath "$sdk\LICENSE","$sdk\NOTICE" -Destination app/src/main/assets/viture -Force
Copy-Item -LiteralPath LICENSE -Destination "$noticeDest/PMSW-LICENSE.txt" -Force
Copy-Item "$sdk\android\arm64-v8a\*.so" $dest -Force
if($LibUsbOverride){Copy-Item -LiteralPath $usbBinary -Destination "$dest/libusb-1.0.so" -Force}
# Keep the exact corresponding source out of Git and adjacent to the eventual APK.
Copy-Item -LiteralPath $usbSource -Destination "$compliance/libusb-corresponding-source.zip" -Force
$metadata=[ordered]@{
  binarySha256=(Get-FileHash -LiteralPath "$dest/libusb-1.0.so" -Algorithm SHA256).Hash
  sourceSha256=(Get-FileHash -LiteralPath "$compliance/libusb-corresponding-source.zip" -Algorithm SHA256).Hash
  modified=[bool]$LibUsbOverride
}
[IO.File]::WriteAllText((Join-Path $PSScriptRoot "$compliance/libusb-provenance.json"),($metadata | ConvertTo-Json))
& "$bin\clang.exe" --target=aarch64-linux-android30 -std=c17 -fPIC -shared -O2 -Wall -Werror "-I$sdk\include" app/src/main/c/sdk_probe.c "-L$dest" -lglasses -llog "-Wl,-z,defs" "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" -o "$dest/libpmsw.so"
