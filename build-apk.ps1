param(
    [string]$ProjectRoot = $PSScriptRoot,
    [string]$JdkHome = $env:JAVA_HOME,
    [string]$AndroidSdkRoot = $(if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "" })
)

$ErrorActionPreference = "Stop"

$proj = (Resolve-Path $ProjectRoot).Path
$parentWorkspace = Split-Path -Parent $proj

if (-not $JdkHome -or -not (Test-Path "$JdkHome\bin\javac.exe")) {
    $jdkCandidates = @(
        (Get-ChildItem "$parentWorkspace\android-toolchain\jdk" -Directory -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName),
        (Get-ChildItem "$env:ProgramFiles\Java", "$env:ProgramFiles\Eclipse Adoptium", "$env:ProgramFiles\Microsoft" -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName)
    ) | Where-Object { $_ -and (Test-Path "$_\bin\javac.exe") }
    if ($jdkCandidates) {
        $JdkHome = $jdkCandidates | Select-Object -First 1
    } else {
        $javacCmd = Get-Command javac -ErrorAction SilentlyContinue
        if ($javacCmd) { $JdkHome = Split-Path -Parent (Split-Path -Parent $javacCmd.Source) }
    }
}
if (-not $JdkHome -or -not (Test-Path "$JdkHome\bin\javac.exe")) {
    throw "JDK 17+ not found. Pass -JdkHome or set JAVA_HOME."
}
$jdkHome = (Resolve-Path $JdkHome).Path

if (-not $AndroidSdkRoot -or -not (Test-Path $AndroidSdkRoot)) {
    $sdkCandidates = @(
        (Join-Path $parentWorkspace "android-toolchain\android-sdk"),
        "$env:LOCALAPPDATA\Android\Sdk",
        "C:\Android\Sdk"
    ) | Where-Object { $_ -and (Test-Path $_) }
    if ($sdkCandidates) { $AndroidSdkRoot = $sdkCandidates | Select-Object -First 1 }
}
if (-not $AndroidSdkRoot -or -not (Test-Path $AndroidSdkRoot)) {
    throw "Android SDK not found. Pass -AndroidSdkRoot or set ANDROID_SDK_ROOT / ANDROID_HOME."
}
$sdkRoot = (Resolve-Path $AndroidSdkRoot).Path

$bt = Get-ChildItem "$sdkRoot\build-tools" -Directory -ErrorAction SilentlyContinue |
    Sort-Object { [version]($_.Name -replace '[^0-9.].*$', '') } -Descending |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $bt) { throw "No Android build-tools found under $sdkRoot\build-tools" }

$androidJar = Get-ChildItem "$sdkRoot\platforms\android-*\android.jar" -ErrorAction SilentlyContinue |
    Sort-Object { [int]($_.Directory.Name -replace '[^0-9]', '') } -Descending |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $androidJar) { throw "No platforms\android-*\android.jar found under $sdkRoot" }

$env:JAVA_HOME = $jdkHome
$env:PATH = "$jdkHome\bin;$env:PATH"

$aapt2 = "$bt\aapt2.exe"
$aapt = "$bt\aapt.exe"
$d8 = "$bt\d8.bat"
$zipalign = "$bt\zipalign.exe"
$apksigner = "$bt\apksigner.bat"
$dexdump = "$bt\dexdump.exe"
$javac = "$jdkHome\bin\javac.exe"
$keytool = "$jdkHome\bin\keytool.exe"

$androidDir = "$proj\android"
$buildDir = "$androidDir\build"
$distDir = "$proj\dist"

Write-Host "[1/6] Staging resources, assets, and package-namespaced sources..."
if (Test-Path $buildDir) { Remove-Item -Recurse -Force $buildDir }
New-Item -ItemType Directory -Force "$buildDir\gen_src\app\psi\reader", "$buildDir\gen_r", "$buildDir\classes", "$buildDir\dex", "$buildDir\assets\public", "$androidDir\res\mipmap-xxxhdpi", $distDir | Out-Null

Copy-Item -Recurse -Force "$proj\public\*" "$buildDir\assets\public\"

# Copy backend sources into package app.psi.reader (UTF-8 without BOM)
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
Get-ChildItem "$proj\src\*.java" | ForEach-Object {
    $srcText = [System.IO.File]::ReadAllText($_.FullName, $utf8NoBom)
    $dstText = "package app.psi.reader;`r`n" + $srcText
    [System.IO.File]::WriteAllText("$buildDir\gen_src\app\psi\reader\$($_.Name)", $dstText, $utf8NoBom)
}
Copy-Item -Force "$androidDir\src\app\psi\reader\MainActivity.java" "$buildDir\gen_src\app\psi\reader\MainActivity.java"

Write-Host "[2/6] Compiling Android resources & linking APK base..."
& $aapt2 compile --dir "$androidDir\res" -o "$buildDir\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& $aapt2 link `
    --manifest "$androidDir\AndroidManifest.xml" `
    -I $androidJar `
    --min-sdk-version 26 `
    --target-sdk-version 34 `
    --java "$buildDir\gen_r" `
    -o "$buildDir\base.apk" `
    "$buildDir\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] Compiling Java sources against Android API 36 + JDK 17..."
$javaFiles = @(Get-ChildItem -Recurse -Filter *.java "$buildDir\gen_r", "$buildDir\gen_src" | ForEach-Object { $_.FullName })
& $javac -encoding UTF-8 --release 17 -cp $androidJar -d "$buildDir\classes" $javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] Translating bytecode to Dalvik DEX (min-api 26)..."
$classFiles = @(Get-ChildItem -Recurse -Filter *.class "$buildDir\classes" | ForEach-Object { $_.FullName })
& $d8 --min-api 26 --lib $androidJar --output "$buildDir\dex" $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

$bad = & $dexdump -d "$buildDir\dex\classes.dex" | Select-String -Pattern "URLEncoder;\.encode:\(Ljava/lang/String;Ljava/nio/charset/Charset;|URLDecoder;\.decode:\(Ljava/lang/String;Ljava/nio/charset/Charset;|Path;\.of:"
if ($bad) {
    $bad | ForEach-Object { Write-Error $_.Line }
    throw "Detected un-backported API > 26 calls in classes.dex!"
}

Write-Host "[5/6] Packaging assets/public (POSIX /) + classes.dex and aligning APK..."
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$buildDir\base.apk", [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $oldDex = $zip.GetEntry("classes.dex")
    if ($oldDex) { $oldDex.Delete() }
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$buildDir\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null

    $pubRoot = (Resolve-Path "$proj\public").Path
    Get-ChildItem -Recurse -File $pubRoot | ForEach-Object {
        $rel = $_.FullName.Substring($pubRoot.Length).TrimStart('\', '/').Replace('\', '/')
        $entryName = "assets/public/$rel"
        $oldA = $zip.GetEntry($entryName)
        if ($oldA) { $oldA.Delete() }
        $lvl = if ($_.Extension -eq ".png") { [System.IO.Compression.CompressionLevel]::NoCompression } else { [System.IO.Compression.CompressionLevel]::Optimal }
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, $entryName, $lvl) | Out-Null
    }
    $androidAssets = "$androidDir\assets"
    if (Test-Path $androidAssets) {
        $aaRoot = (Resolve-Path $androidAssets).Path
        Get-ChildItem -Recurse -File $aaRoot | ForEach-Object {
            $rel = $_.FullName.Substring($aaRoot.Length).TrimStart('\', '/').Replace('\', '/')
            $entryName = "assets/public/$rel"
            $oldA = $zip.GetEntry($entryName)
            if ($oldA) { $oldA.Delete() }
            [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, $entryName, [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
        }
    }
} finally {
    $zip.Dispose()
}

& $zipalign -p -f 4 "$buildDir\base.apk" "$buildDir\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] Signing & verifying dist\Psi.apk..."
$keystoreProps = @{}
$propsFile = "$androidDir\keystore.properties"
if (Test-Path $propsFile) {
    Get-Content $propsFile | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
            $kv = $line.Split("=", 2)
            $keystoreProps[$kv[0].Trim()] = $kv[1].Trim()
        }
    }
}

$keystore = if ($env:PSI_KEYSTORE_PATH) { $env:PSI_KEYSTORE_PATH } elseif ($keystoreProps["storeFile"]) {
    $sf = $keystoreProps["storeFile"]
    if ([System.IO.Path]::IsPathRooted($sf)) { $sf } else { Join-Path $androidDir $sf }
} else {
    "$androidDir\psi-debug.jks"
}
$keyAlias = if ($env:PSI_KEY_ALIAS) { $env:PSI_KEY_ALIAS } elseif ($keystoreProps["keyAlias"]) { $keystoreProps["keyAlias"] } else { "psidebug" }
$storePass = if ($env:PSI_KEYSTORE_PASS) { $env:PSI_KEYSTORE_PASS } elseif ($keystoreProps["storePassword"]) { $keystoreProps["storePassword"] } else { "android" }
$keyPass = if ($env:PSI_KEY_PASS) { $env:PSI_KEY_PASS } elseif ($keystoreProps["keyPassword"]) { $keystoreProps["keyPassword"] } else { $storePass }

$usingCustomReleaseKey = ($env:PSI_KEYSTORE_PATH -or $keystoreProps["storeFile"])
if (-not (Test-Path $keystore)) {
    if ($usingCustomReleaseKey) {
        throw "Configured release keystore not found at: $keystore"
    }
    Write-Host "Creating default signing keystore at android\psi-debug.jks (untracked)..."
    & $keytool -genkeypair -v -keystore $keystore -storepass $storePass -alias $keyAlias -keypass $keyPass -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Psi,O=PsiApp,C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
} elseif (-not $usingCustomReleaseKey) {
    Write-Host "Using existing android\psi-debug.jks (alias '$keyAlias') to preserve upgrade compatibility."
} else {
    Write-Host "Using configured release keystore (alias '$keyAlias')."
}

$outApk = "$distDir\Psi.apk"
$env:PSI_SIGN_STORE_PASS = $storePass
$env:PSI_SIGN_KEY_PASS = $keyPass
try {
    & $apksigner sign --ks $keystore --ks-key-alias $keyAlias --ks-pass env:PSI_SIGN_STORE_PASS --key-pass env:PSI_SIGN_KEY_PASS --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --out $outApk "$buildDir\aligned.apk"
    if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }
} finally {
    Remove-Item Env:PSI_SIGN_STORE_PASS -ErrorAction SilentlyContinue
    Remove-Item Env:PSI_SIGN_KEY_PASS -ErrorAction SilentlyContinue
}

& $zipalign -c -p 4 $outApk
if ($LASTEXITCODE -ne 0) { throw "zipalign verification failed" }

& $apksigner verify --verbose --print-certs $outApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Write-Host "=== Exact JAR Entries in dist\Psi.apk ==="
& "$jdkHome\bin\jar.exe" tf $outApk

Write-Host "=== APK Badging ==="
& $aapt dump badging $outApk | Select-Object -First 15
Write-Host "=== Packaged APK Stats ==="
Get-Item $outApk | Select-Object FullName, Length
