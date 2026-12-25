$ErrorActionPreference="Stop"
$PSNativeCommandUseErrorActionPreference=$true
Set-Location $PSScriptRoot
$sdk=if($env:VITURE_SDK_ROOT){$env:VITURE_SDK_ROOT}else{throw 'Set VITURE_SDK_ROOT to the separately obtained SDK directory'}
$android=if($env:ANDROID_SDK_ROOT){$env:ANDROID_SDK_ROOT}elseif($env:ANDROID_HOME){$env:ANDROID_HOME}else{throw 'Set ANDROID_SDK_ROOT or ANDROID_HOME'}
$bin=Join-Path $android 'ndk\27.3.13750724\toolchains\llvm\prebuilt\windows-x86_64\bin'
$dest='app/src/main/jniLibs/arm64-v8a'
New-Item -ItemType Directory -Force $dest,app/src/main/assets/viture | Out-Null
Copy-Item "$sdk\LICENSE","$sdk\NOTICE" app/src/main/assets/viture
Copy-Item "$sdk\android\arm64-v8a\*.so" $dest
& "$bin\clang.exe" --target=aarch64-linux-android30 -std=c17 -fPIC -shared -O2 -Wall -Werror "-I$sdk\include" app/src/main/c/sdk_probe.c "-L$dest" -lglasses -llog "-Wl,-z,defs" "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" -o "$dest/libpmsw.so"
