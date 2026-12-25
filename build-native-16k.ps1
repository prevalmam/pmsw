param(
 [Parameter(Mandatory)][string]$FreeRdpSource,
 [Parameter(Mandatory)][string]$OpenSslPrefix,
 [Parameter(Mandatory)][string]$Ndk,
 [Parameter(Mandatory)][string]$OutputPrefix,
 [Parameter(Mandatory)][string]$WorkDir,
 [string]$Cmake='cmake',
 [string]$Ninja='ninja'
)
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
$FreeRdpSource=(Resolve-Path -LiteralPath $FreeRdpSource).Path
$OpenSslPrefix=(Resolve-Path -LiteralPath $OpenSslPrefix).Path
$Ndk=(Resolve-Path -LiteralPath $Ndk).Path
$OutputPrefix=[IO.Path]::GetFullPath($OutputPrefix)
$WorkDir=[IO.Path]::GetFullPath($WorkDir)
$revision='61927fa6a2a2176434cf9135bb70a0081da05e48'
if((& git -C $FreeRdpSource rev-parse HEAD).Trim() -ne $revision){throw 'Unexpected FreeRDP revision'}
if((Test-Path -LiteralPath $OutputPrefix) -or (Test-Path -LiteralPath $WorkDir)){throw 'Use new output and work directories'}
New-Item -ItemType Directory -Path $WorkDir,$OutputPrefix|Out-Null
New-Item -ItemType Directory -Path "$OutputPrefix/include","$OutputPrefix/lib","$OutputPrefix/licenses"|Out-Null
Copy-Item -LiteralPath "$OpenSslPrefix/include/openssl" -Destination "$OutputPrefix/include" -Recurse
Copy-Item -LiteralPath "$OpenSslPrefix/lib/libcrypto.so","$OpenSslPrefix/lib/libssl.so" -Destination "$OutputPrefix/lib"
Copy-Item -LiteralPath "$OpenSslPrefix/licenses/OpenSSL.txt" -Destination "$OutputPrefix/licenses/OpenSSL.txt"
Copy-Item -LiteralPath "$FreeRdpSource/LICENSE" -Destination "$OutputPrefix/licenses/FreeRDP.txt"
Copy-Item -LiteralPath "$FreeRdpSource/winpr/libwinpr/sysinfo/cpufeatures/NOTICE" -Destination "$OutputPrefix/licenses/Android-cpufeatures-NOTICE.txt"
[IO.File]::WriteAllText("$OutputPrefix/licenses/FreeRDP-source-revision.txt",$revision+[char]10)
$archive=Join-Path $WorkDir 'uriparser-1.0.2.tar.xz'
Invoke-WebRequest -Uri 'https://github.com/uriparser/uriparser/releases/download/uriparser-1.0.2/uriparser-1.0.2.tar.xz' -OutFile $archive
if((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant() -ne '7b2496f9622b4b201186a3d159d278605f1fb7262402a10cc1c0824889798b00'){throw 'uriparser checksum mismatch'}
& tar.exe -xf $archive -C $WorkDir
$uri=Join-Path $WorkDir 'uriparser-1.0.2'
Copy-Item -LiteralPath "$uri/COPYING.BSD-3-Clause" -Destination "$OutputPrefix/licenses/uriparser.txt"
$flags='-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384'
$common=@('-G','Ninja',"-DCMAKE_MAKE_PROGRAM=$Ninja","-DCMAKE_TOOLCHAIN_FILE=$Ndk/build/cmake/android.toolchain.cmake",'-DANDROID_ABI=arm64-v8a','-DANDROID_PLATFORM=android-30','-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON','-DCMAKE_BUILD_TYPE=Release','-DBUILD_SHARED_LIBS=ON',"-DCMAKE_INSTALL_PREFIX=$OutputPrefix","-DCMAKE_SHARED_LINKER_FLAGS=$flags","-DCMAKE_MODULE_LINKER_FLAGS=$flags","-DCMAKE_EXE_LINKER_FLAGS=$flags")
& $Cmake -S $uri -B "$WorkDir/uriparser" @common '-DURIPARSER_BUILD_DOCS=OFF' '-DURIPARSER_BUILD_TESTS=OFF' '-DURIPARSER_BUILD_TOOLS=OFF'
& $Cmake --build "$WorkDir/uriparser" --parallel 6 --target install
$deps=@("-DCMAKE_PREFIX_PATH=$OutputPrefix","-DCMAKE_FIND_ROOT_PATH=$OutputPrefix","-DOPENSSL_ROOT_DIR=$OutputPrefix","-DOPENSSL_INCLUDE_DIR=$OutputPrefix/include","-DOPENSSL_CRYPTO_LIBRARY=$OutputPrefix/lib/libcrypto.so","-DOPENSSL_SSL_LIBRARY=$OutputPrefix/lib/libssl.so","-Duriparser_DIR=$OutputPrefix/lib/cmake/uriparser-1.0.2")
$opts=@('-DWITHOUT_WINPR_3x_DEPRECATED=ON','-DWITHOUT_FREERDP_3x_DEPRECATED=ON','-DWITH_CLIENT_SDL=OFF','-DWITH_SAMPLE=OFF','-DWITH_SERVER=OFF','-DWITH_MANPAGES=OFF','-DWITH_SYSTEMD=OFF','-DWITH_INTERNAL_RC4=ON','-DWITH_INTERNAL_MD4=ON','-DWITH_INTERNAL_MD5=ON','-DWITH_OPENSSL=ON','-DWITH_MEDIACODEC=OFF','-DWITH_FFMPEG=OFF','-DWITH_SWSCALE=OFF','-DWITH_OPENH264=OFF','-DWITH_VAAPI_H264_ENCODING=OFF','-DWINPR_UTILS_IMAGE_PNG=OFF','-DWINPR_UTILS_IMAGE_WEBP=OFF','-DWINPR_UTILS_IMAGE_JPEG=OFF','-DWITH_OPUS=OFF','-DWITH_CJSON_REQUIRED=OFF','-DCHANNEL_PRINTER_CLIENT=ON','-DCHANNEL_RDPECAM_CLIENT=ON','-DWITH_VERBOSE_WINPR_ASSERT=OFF','-DBUILD_TESTING=OFF','-DWITH_X11=OFF','-DWITH_WAYLAND=OFF','-DWITH_PULSE=OFF','-DWITH_ALSA=OFF','-DWITH_CUPS=OFF','-DWITH_PCSC=OFF','-DWITH_KRB5=OFF','-DWITH_GSSAPI=OFF','-DWITH_FUSE=OFF','-DWITH_LIBUSB=OFF','-DWITH_CLIENT=ON','-DCMAKE_INSTALL_LIBDIR=lib')
& $Cmake -S $FreeRdpSource -B "$WorkDir/freerdp" @common @deps @opts
& $Cmake --build "$WorkDir/freerdp" --parallel 8 --target install
$readelf=Join-Path $Ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-readelf.exe'
foreach($name in @('libcrypto.so','libssl.so','liburiparser.so','libfreerdp3.so','libwinpr3.so')){
 $segments=@(& $readelf -lW "$OutputPrefix/lib/$name" | Select-String '^\s+LOAD\s' | ForEach-Object{ ($_.Line.Trim() -split '\s+')[-1] })
 if(!$segments.Count -or @($segments | Where-Object{[Convert]::ToInt64($_.Substring(2),16) -lt 16384}).Count){throw "Unaligned ELF: $name"}
 Write-Host "$name 16 KiB PASS"
}