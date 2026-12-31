$ErrorActionPreference='Stop'
$env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'
$sdk="$env:LOCALAPPDATA\Android\Sdk"
$bt="$sdk\build-tools\36.0.0"
$jar="$sdk\platforms\android-37.0\android.jar"
$clang="$sdk\ndk\30.0.16248370\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android28-clang.cmd"
$src=$PSScriptRoot
$keys="$env:LOCALAPPDATA\PortalAlexaWake"
Add-Type -AssemblyName System.Security
Add-Type -AssemblyName System.IO.Compression.FileSystem
$work=New-Item -Type Directory "$env:TEMP\listener-$([guid]::NewGuid())"
Push-Location $work.FullName
try {
if ((Get-FileHash "$src/vendor/model.zip").Hash -ne '30F26242C4EB449F948E42CB302DD7A686CB29A3423A8367F99FF41780942498') {throw 'Model mismatch'}
if ((Get-FileHash "$src/vendor/vosk.aar").Hash -ne 'E3B82BB877753569F5E5F007807E4BC6165C34BA04E772D1DF93552AF0D27FFA') {throw 'Runtime mismatch'}
New-Item -ItemType Directory lib/arm64-v8a,assets | Out-Null
Copy-Item "$src/vendor/model.zip" assets/model.zip
$z=[IO.Compression.ZipFile]::OpenRead("$src/vendor/vosk.aar")
[IO.Compression.ZipFileExtensions]::ExtractToFile($z.GetEntry('jni/arm64-v8a/libvosk.so'),"$pwd/lib/arm64-v8a/libvosk.so")
$z.Dispose()
& $clang -O2 -shared -fPIC '-Wl,--no-undefined' -o lib/arm64-v8a/liblistener.so "$src/recognizer.c" -Llib/arm64-v8a -lvosk
if ($LASTEXITCODE) {throw 'JNI build failed'}
& "$env:JAVA_HOME/bin/javac.exe" --release 8 -classpath $jar -d . "$src/Listener.java" "$src/SpeechLab.java" "$src/WakeProfile.java" "$src/VoiceBank.java" "$src/PersonalDetector.java"
if ($LASTEXITCODE) {throw 'Java build failed'}
& "$bt/d8.bat" --lib $jar --min-api 28 @(Get-ChildItem local/portal/listener/*.class -Name | ForEach-Object {"local/portal/listener/$_"})
if ($LASTEXITCODE) {throw 'D8 failed'}
& "$bt/aapt2.exe" compile --dir "$src/res" -o compiled-res.zip
if ($LASTEXITCODE) {throw 'Resource compilation failed'}
& "$bt/aapt2.exe" link -I $jar --manifest "$src/AndroidManifest.xml" -A "$src/sounds" -0 wav -o unsigned.apk compiled-res.zip
if ($LASTEXITCODE) {throw 'Manifest failed'}
& "$bt/aapt.exe" add unsigned.apk classes.dex lib/arm64-v8a/libvosk.so lib/arm64-v8a/liblistener.so assets/model.zip
if ($LASTEXITCODE) {throw 'Packaging failed'}
if (Test-Path "$keys\pass.dpapi") {
    [Convert]::ToBase64String([Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes("$keys\pass.dpapi"),$null,'CurrentUser')) |
        & "$bt/apksigner.bat" sign --ks "$keys\signing.p12" --ks-pass stdin --out listener.apk unsigned.apk
} else {
    & "$bt/apksigner.bat" sign --ks "$keys\signing.p12" --out listener.apk unsigned.apk
}
if ($LASTEXITCODE) {throw 'Signing failed'}
& "$bt/apksigner.bat" verify listener.apk
if ($LASTEXITCODE) {throw 'Verification failed'}
Copy-Item listener.apk "$src/PortalListener.apk" -Force
} finally {
    Pop-Location
    if ($work.Parent.FullName -eq (Get-Item -LiteralPath $env:TEMP).FullName -and
        $work.Name -match '^listener-[0-9a-f-]{36}$') {
        Remove-Item -LiteralPath $work.FullName -Recurse -Force
    }
}
