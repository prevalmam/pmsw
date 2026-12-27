param(
  [Parameter(Mandatory)][string]$Prefix,
  [Parameter(Mandatory)][string]$Ndk
)
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
Set-Location -LiteralPath $PSScriptRoot
$root=(Resolve-Path -LiteralPath $Prefix).Path
$include=Join-Path $root 'include'
$lib=Join-Path $root 'lib'
if(!(Test-Path -LiteralPath (Join-Path $include 'freerdp3\freerdp\freerdp.h'))){throw 'FreeRDP headers not found'}
$llvm=Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin'
$dest=Join-Path $PSScriptRoot 'app\src\main\jniLibs\arm64-v8a'
New-Item -ItemType Directory -Path $dest -Force | Out-Null
$out=Join-Path $dest 'libpmsw_direct_rdp.so'
& "$llvm\clang.exe" --target=aarch64-linux-android30 -std=c17 -fPIC -shared -O2 -Wall -Wextra -Werror -Wno-deprecated-declarations "-I$include" "-I$include/freerdp3" "-I$include/winpr3" '.\app\src\main\c\direct_rdp.c' "-L$lib" -lfreerdp3 -lwinpr3 -lcrypto -ljnigraphics -llog "-Wl,-z,defs" "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" -o $out
$system=@('libandroid.so','libc.so','libdl.so','liblog.so','libm.so','libjnigraphics.so','libz.so','libmediandk.so','libaaudio.so')
$done=@{}
function CopyDeps([string]$path) {
 foreach($line in (& "$llvm\llvm-readelf.exe" -d $path)) {
  if($line -notmatch '\(NEEDED\).*?\[([^\]]+)\]'){continue}
  $name=$Matches[1]
  if($name -in $system -or $done.ContainsKey($name)){continue}
  if($name -notmatch '^lib[a-zA-Z0-9_.+-]+\.so$'){throw "Unsupported Android library filename: $name"}
  $source=Join-Path $lib $name
  if(!(Test-Path -LiteralPath $source) -and $name -eq 'libc++_shared.so'){
   $source=Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android\libc++_shared.so'
  }
  if(!(Test-Path -LiteralPath $source)){throw "Missing required Android library: $name"}
  $done[$name]=$true
  Copy-Item -LiteralPath $source -Destination (Join-Path $dest $name) -Force
  CopyDeps $source
 }
}
CopyDeps $out
Write-Output ('Verified native dependency closure: '+($done.Keys -join ', '))

# Package the license texts from the exact native dependency prefix.
$licenseRoot=Join-Path $root 'licenses'
$licenseDest=Join-Path $PSScriptRoot 'app/src/main/assets/third-party'
New-Item -ItemType Directory -Force -Path $licenseDest | Out-Null
foreach($name in @('FreeRDP.txt','OpenSSL.txt','uriparser.txt','FreeRDP-source-revision.txt','Android-cpufeatures-NOTICE.txt')){
 $source=Join-Path $licenseRoot $name
 if(!(Test-Path -LiteralPath $source -PathType Leaf)){throw "Missing native dependency license or revision: $name"}
 Copy-Item -LiteralPath $source -Destination (Join-Path $licenseDest $name) -Force
}

# libc++_shared is not required by the current prefix. If a future prefix uses
# it, include notices from the exact runtime provider, not a guessed version.
if(Test-Path -LiteralPath (Join-Path $dest 'libc++_shared.so') -PathType Leaf){
 $ndkRuntime=Join-Path $Ndk 'toolchains/llvm/prebuilt/windows-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so'
 if((Test-Path -LiteralPath $ndkRuntime -PathType Leaf) -and
    ((Get-FileHash -LiteralPath (Join-Path $dest 'libc++_shared.so')).Hash -eq (Get-FileHash -LiteralPath $ndkRuntime).Hash)){
  Copy-Item -LiteralPath (Join-Path $Ndk 'NOTICE') -Destination (Join-Path $licenseDest 'Android-NDK-NOTICE.txt') -Force
  Copy-Item -LiteralPath (Join-Path $Ndk 'NOTICE.toolchain') -Destination (Join-Path $licenseDest 'Android-NDK-toolchain-NOTICE.txt') -Force
 }else{
  $notice=Join-Path $licenseRoot 'libc++_shared-NOTICE.txt'
  if(!(Test-Path -LiteralPath $notice -PathType Leaf)){throw 'The supplied libc++_shared runtime requires its matching license and notices (licenses/libc++_shared-NOTICE.txt)'}
  Copy-Item -LiteralPath $notice -Destination (Join-Path $licenseDest 'libc++_shared-NOTICE.txt') -Force
 }
}
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'LICENSE') -Destination (Join-Path $licenseDest 'PMSW-LICENSE.txt') -Force

# Reject a dependency prefix that regresses to 4 KiB ELF alignment.
foreach($name in @('libpmsw_direct_rdp.so') + @($done.Keys)){
 $path=Join-Path $dest $name
 $segments=@(& "$llvm\llvm-readelf.exe" -lW $path | Select-String '^\s+LOAD\s' | ForEach-Object { ($_.Line.Trim() -split '\s+')[-1] })
 if(!$segments.Count -or @($segments | Where-Object { [Convert]::ToInt64($_.Substring(2),16) -lt 16384 }).Count){
  throw "16 KiB ELF alignment required: $name"
 }
}
