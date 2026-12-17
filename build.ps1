# build.ps1 — 无 Gradle 手工构建 Android APK（aapt2 + javac + d8 + zipalign + apksigner）
$ErrorActionPreference = "Stop"
$proj = Split-Path -Parent $MyInvocation.MyCommand.Path
$main = Join-Path $proj "app\src\main"
$bt   = Join-Path $proj "_buildtools"
$jdk  = Get-ChildItem (Join-Path $bt "jdk") -Directory | Select-Object -First 1 -ExpandProperty FullName
$androidJar = Get-ChildItem (Join-Path $bt "android-36") -Recurse -Filter android.jar | Select-Object -First 1 -ExpandProperty FullName
$btdir = Get-ChildItem (Join-Path $bt "buildtools") -Directory | Select-Object -First 1 -ExpandProperty FullName

$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$btdir;$env:PATH"

$out = Join-Path $proj "build"
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$out\gen","$out\classes","$out\dex" | Out-Null

Write-Host "[1/6] aapt2 compile"
& "$btdir\aapt2.exe" compile --dir "$main\res" -o "$out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/6] aapt2 link"
& "$btdir\aapt2.exe" link -o "$out\base.apk" -I $androidJar --manifest "$main\AndroidManifest.xml" -A "$main\assets" "$out\res.zip" --java "$out\gen" --min-sdk-version 26 --target-sdk-version 34 --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] javac"
$sources = @(Get-ChildItem "$main\java" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$sources += @(Get-ChildItem "$out\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& "$jdk\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 -nowarn -classpath $androidJar -d "$out\classes" $sources 2>&1 | Where-Object { $_ -notmatch "obsolete|bootstrap classpath|warning" }
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] d8"
& "$jdk\bin\jar.exe" cf "$out\classes.jar" -C "$out\classes" .
& "$btdir\d8.bat" --lib $androidJar --release --min-api 26 --output "$out\dex" "$out\classes.jar"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }
if (-not (Test-Path "$out\dex\classes.dex")) { throw "classes.dex missing" }

Write-Host "[5/6] add dex + zipalign"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open((Join-Path $out "base.apk"), [System.IO.Compression.ZipArchiveMode]::Update)
$entry = $zip.GetEntry("classes.dex"); if ($entry) { $entry.Delete() }
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, (Join-Path $out "dex\classes.dex"), "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
$zip.Dispose()
& "$btdir\zipalign.exe" -f 4 "$out\base.apk" "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] sign"
$ks = Join-Path $proj "zeeho.keystore"
if (-not (Test-Path $ks)) {
  & "$jdk\bin\keytool.exe" -genkeypair -keystore $ks -alias zeeho -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=ZeehoDiag, OU=Dev, O=ZeehoDiag, L=GZ, C=CN" 2>&1 | Out-Null
}
$dist = Join-Path $proj "dist"; New-Item -ItemType Directory -Force -Path $dist | Out-Null; $final = Join-Path $dist "ZeehoDiag-v1.1.2-android.apk"
& "$btdir\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android --ks-key-alias zeeho --v4-signing-enabled false --out $final "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }
& "$btdir\apksigner.bat" verify --verbose $final | Select-Object -First 6
Write-Host "DONE: $final ($([math]::Round((Get-Item $final).Length/1KB,1)) KB)"