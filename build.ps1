param(
    [string]$OutName = '别装.apk',
    [string]$Toolchain = $env:ANDROID_TOOLCHAIN,
    [string]$Jdk = $env:JAVA_HOME,
    [string]$Keystore = $env:BIEZHUANG_KEYSTORE,
    [string]$Alias = $env:BIEZHUANG_KEY_ALIAS,
    [string]$StorePass = $env:BIEZHUANG_STOREPASS,
    [string]$KeyPass = $env:BIEZHUANG_KEYPASS
)

$ErrorActionPreference = 'Stop'

# 需要：Android build-tools 34 / platform android-34 的 android.jar / JDK 17 / 一个自己的签名密钥。
# 本脚本不会生成或内置任何私钥。请用参数或环境变量提供 keystore 与密码，不要提交到仓库。
$PROJ = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not $Toolchain) { throw '请通过 -Toolchain 或 ANDROID_TOOLCHAIN 提供 Android 工具链目录（包含 sdk\build-tools\android-14、sdk\platforms\android-34）。' }
if (-not $Jdk) { $Jdk = Join-Path $Toolchain 'jdk\jdk-17.0.2' }
$BT = Join-Path $Toolchain 'sdk\build-tools\android-14'
$PLAT = Join-Path $Toolchain 'sdk\platforms\android-34'
$ANDROID_JAR = Join-Path $PLAT 'android.jar'
if (-not (Test-Path -LiteralPath (Join-Path $Jdk 'bin\javac.exe'))) { throw "找不到 JDK：$Jdk" }
if (-not (Test-Path -LiteralPath $ANDROID_JAR)) { throw "找不到 android.jar：$ANDROID_JAR" }

if (-not $Keystore) { $Keystore = Join-Path $PROJ 'keystore\biezhuang.keystore' }
if (-not $Alias) { $Alias = 'biezhuang' }
if (-not $StorePass) { throw '请设置 -StorePass 或 BIEZHUANG_STOREPASS；不要把密码写进仓库。' }
if (-not $KeyPass) { $KeyPass = $StorePass }
if (-not (Test-Path -LiteralPath $Keystore)) { throw "找不到签名密钥：$Keystore（请先生成自己的 key，不要使用作者的签名密钥）" }

$APP   = "$PROJ\app\src\main"
$BUILD = "$PROJ\build"
$LIBS  = "$PROJ\libs"

$env:JAVA_HOME = $Jdk
$env:Path = "$Jdk\bin;$BT;$env:Path"

Write-Host "== 清理构建目录 ==" -ForegroundColor Cyan
if (Test-Path -LiteralPath $BUILD) { Remove-Item -LiteralPath $BUILD -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$BUILD\gen", "$BUILD\classes", "$BUILD\dex" | Out-Null

Write-Host "== 1/7 编译资源 (aapt2 compile) ==" -ForegroundColor Cyan
& "$BT\aapt2.exe" compile --dir "$APP\res" -o "$BUILD\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }

Write-Host "== 2/7 链接 APK (aapt2 link) ==" -ForegroundColor Cyan
& "$BT\aapt2.exe" link `
    -o "$BUILD\app-unsigned.apk" `
    -I $ANDROID_JAR `
    --manifest "$APP\AndroidManifest.xml" `
    -A "$APP\assets" `
    --java "$BUILD\gen" `
    --min-sdk-version 24 `
    --target-sdk-version 34 `
    --version-code 1 `
    --version-name "1.0" `
    --auto-add-overlay `
    "$BUILD\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

Write-Host "== 3/7 编译 Java ==" -ForegroundColor Cyan
$javaSources = @()
$javaSources += @(Get-ChildItem "$BUILD\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$javaSources += @(Get-ChildItem "$APP\java" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$libJars = @(Get-ChildItem -LiteralPath $LIBS -Filter *.jar | ForEach-Object { $_.FullName })
$compileClasspath = ($libJars -join ';') + ';' + $ANDROID_JAR
Write-Host ("    源文件 " + $javaSources.Count + " 个，库 " + $libJars.Count + " 个")
& "$Jdk\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 -nowarn `
    -bootclasspath $ANDROID_JAR `
    -classpath $compileClasspath `
    -d "$BUILD\classes" `
    $javaSources
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

Write-Host "== 4/7 打包并转 dex (d8) ==" -ForegroundColor Cyan
& "$Jdk\bin\jar.exe" cf "$BUILD\classes.jar" -C "$BUILD\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar 打包 class 失败" }
$d8Inputs = @("$BUILD\classes.jar") + $libJars
& "$BT\d8.bat" --lib $ANDROID_JAR --min-api 24 --release --output "$BUILD\dex" $d8Inputs
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }
$dexFiles = @(Get-ChildItem -LiteralPath "$BUILD\dex" -Filter '*.dex')
if ($dexFiles.Count -eq 0) { throw "没有生成 classes.dex" }
$dexFiles | ForEach-Object { Write-Host ("    " + $_.Name + "  " + $_.Length + " bytes") }

Write-Host "== 5/7 打包 dex + zipalign ==" -ForegroundColor Cyan
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$BUILD\app-unsigned.apk", 'Update')
try {
    foreach ($entry in @($zip.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })) { $entry.Delete() }
    foreach ($dex in $dexFiles) {
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $dex.FullName, $dex.Name,
            [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null
    }
} finally { $zip.Dispose() }

& "$BT\zipalign.exe" -f -p 4 "$BUILD\app-unsigned.apk" "$BUILD\app-aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

Write-Host "== 6/7 签名 ==" -ForegroundColor Cyan
$apk = Join-Path $PROJ $OutName
if (Test-Path -LiteralPath $apk) { Remove-Item -LiteralPath $apk -Force }
& "$BT\apksigner.bat" sign `
    --ks $Keystore --ks-key-alias $Alias `
    --ks-pass ("pass:" + $StorePass) --key-pass ("pass:" + $KeyPass) `
    --min-sdk-version 24 --max-sdk-version 34 `
    --out $apk `
    "$BUILD\app-aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner 失败" }

Write-Host "== 7/7 校验 ==" -ForegroundColor Cyan
$verifyOutput = & "$BT\apksigner.bat" verify --print-certs $apk 2>&1
$verifyExit = $LASTEXITCODE
$verifyOutput | Select-Object -First 3 | Write-Host
if ($verifyExit -ne 0) { throw "APK 签名校验失败" }
$size = [math]::Round((Get-Item -LiteralPath $apk).Length / 1KB, 1)
Write-Host ""
Write-Host "APK 生成成功: $apk ($size KB)" -ForegroundColor Green
