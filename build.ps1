<#
.SYNOPSIS
    别装 APK 的手动构建脚本（不依赖 Gradle）：编译资源 → 链接 APK → 编译 Java → 转 dex →
    写回 APK → 对齐 → 签名 → 校验。

.DESCRIPTION
    步骤：aapt2 编译 res/ 并链接 manifest/assets，javac 编译 Java，d8 把 classes 与 libs/*.jar 转成 dex，
    把 dex 写入 APK 后 zipalign，最后 apksigner 签名并用 verify 校验。
    依赖：Windows PowerShell 5.1+、JDK 17、Android SDK Build-Tools 34（aapt2/d8/zipalign/apksigner）、
    platforms/android-34/android.jar，以及 libs/ 下的 Shizuku 与 AndroidX jar。
    工具链目录、JDK、keystore 与密码都从参数或环境变量读取（ANDROID_TOOLCHAIN、JAVA_HOME、
    BIEZHUANG_KEYSTORE、BIEZHUANG_KEY_ALIAS、BIEZHUANG_STOREPASS、BIEZHUANG_KEYPASS）。
    仓库不保存私钥和密码；不要把 keystore 或密码写进脚本、提交或日志。
    输出：仓库根目录下的 别装.apk（或 -OutName 指定的文件名），中间产物在 build/（不入库）。
    改版本号要同时改这里的 --version-code/--version-name 与 AndroidManifest.xml 里的 versionCode/versionName。
#>
param(
    # 输出 APK 的文件名（相对仓库根目录）。
    [string]$OutName = '别装.apk',
    # Android 工具链根目录，下面应有 sdk\build-tools\android-14 与 sdk\platforms\android-34。
    [string]$Toolchain = $env:ANDROID_TOOLCHAIN,
    # JDK 目录；不传时默认用工具链目录里的 jdk\jdk-17.0.2。
    [string]$Jdk = $env:JAVA_HOME,
    # 签名用的 keystore 文件；不传时默认用仓库下的 keystore\biezhuang.keystore（被 .gitignore 排除）。
    [string]$Keystore = $env:BIEZHUANG_KEYSTORE,
    # keystore 里的密钥别名。
    [string]$Alias = $env:BIEZHUANG_KEY_ALIAS,
    # keystore 密码；只能从参数或环境变量传入，必填。
    [string]$StorePass = $env:BIEZHUANG_STOREPASS,
    # 单个密钥的密码；不传时与 keystore 密码相同。
    [string]$KeyPass = $env:BIEZHUANG_KEYPASS
)

# 任何外部命令非零退出或路径检查失败都立即停止，不带着半成品继续下一步。
$ErrorActionPreference = 'Stop'

# 需要：Android build-tools 34 / platform android-34 的 android.jar / JDK 17 / 一个自己的签名密钥。
# 本脚本不会生成或内置任何私钥。请用参数或环境变量提供 keystore 与密码，不要提交到仓库。
# 以脚本所在目录为仓库根，避免受当前工作目录影响。
$PROJ = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not $Toolchain) { throw '请通过 -Toolchain 或 ANDROID_TOOLCHAIN 提供 Android 工具链目录（包含 sdk\build-tools\android-14、sdk\platforms\android-34）。' }
if (-not $Jdk) { $Jdk = Join-Path $Toolchain 'jdk\jdk-17.0.2' }
# 工具链子目录名按实际结构写死：换一套工具链要同时改这两个路径。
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

# 把 JDK 与 build-tools 加到本次进程的 PATH 最前面，保证调用的是这套工具而不是系统里碰巧装的其他版本。
$env:JAVA_HOME = $Jdk
$env:Path = "$Jdk\bin;$BT;$env:Path"

# build/ 是中间产物目录，每次构建从空目录开始，避免上次的 class 或 dex 混进来。
Write-Host "== 清理构建目录 ==" -ForegroundColor Cyan
if (Test-Path -LiteralPath $BUILD) { Remove-Item -LiteralPath $BUILD -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$BUILD\gen", "$BUILD\classes", "$BUILD\dex" | Out-Null

Write-Host "== 1/7 编译资源 (aapt2 compile) ==" -ForegroundColor Cyan
# 先把 res/ 下的 XML/图片编译成中间资源包 res.zip，link 阶段再与 manifest、assets 合并。
& "$BT\aapt2.exe" compile --dir "$APP\res" -o "$BUILD\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }

Write-Host "== 2/7 链接 APK (aapt2 link) ==" -ForegroundColor Cyan
# 生成还没有 dex 的 app-unsigned.apk，并把 AndroidManifest 里的 R 类生成到 build\gen。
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
# 源文件 = aapt2 生成的 R.java + app/src/main/java 下的手写 Java。
$javaSources = @()
$javaSources += @(Get-ChildItem "$BUILD\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$javaSources += @(Get-ChildItem "$APP\java" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
# 依赖 jar 全部来自 libs/（Shizuku API 及其伴生 jar、AndroidX Annotation），不从网络下载。
$libJars = @(Get-ChildItem -LiteralPath $LIBS -Filter *.jar | ForEach-Object { $_.FullName })
$compileClasspath = ($libJars -join ';') + ';' + $ANDROID_JAR
Write-Host ("    源文件 " + $javaSources.Count + " 个，库 " + $libJars.Count + " 个")
# -bootclasspath 指向 android.jar 而不是 JDK 自带类库，保证只引用 Android SDK 里的类；
# -source/-target 8 是 Android 工具链兼容的字节码级别；-nowarn 只是不打印警告，警告不代表失败。
& "$Jdk\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 -nowarn `
    -bootclasspath $ANDROID_JAR `
    -classpath $compileClasspath `
    -d "$BUILD\classes" `
    $javaSources
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

Write-Host "== 4/7 打包并转 dex (d8) ==" -ForegroundColor Cyan
# 先把编译出的 .class 打成 classes.jar，再和 libs/*.jar 一起交给 d8 转成 Android 可执行的 dex。
& "$Jdk\bin\jar.exe" cf "$BUILD\classes.jar" -C "$BUILD\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar 打包 class 失败" }
$d8Inputs = @("$BUILD\classes.jar") + $libJars
& "$BT\d8.bat" --lib $ANDROID_JAR --min-api 24 --release --output "$BUILD\dex" $d8Inputs
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }
$dexFiles = @(Get-ChildItem -LiteralPath "$BUILD\dex" -Filter '*.dex')
if ($dexFiles.Count -eq 0) { throw "没有生成 classes.dex" }
$dexFiles | ForEach-Object { Write-Host ("    " + $_.Name + "  " + $_.Length + " bytes") }

Write-Host "== 5/7 打包 dex + zipalign ==" -ForegroundColor Cyan
# aapt2 link 产出的 APK 里还没有 dex：删掉旧的 classes*.dex，再把本次生成的 dex 以不压缩方式写进去。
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

# 4 字节对齐让安装器可以直接 mmap 读取资源；-p 让共享库等按页对齐。对齐之后才能签名，否则签名会被破坏。
& "$BT\zipalign.exe" -f -p 4 "$BUILD\app-unsigned.apk" "$BUILD\app-aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

Write-Host "== 6/7 签名 ==" -ForegroundColor Cyan
# 同名旧 APK 先删掉，避免签名失败时旧文件被误当成新产物。
$apk = Join-Path $PROJ $OutName
if (Test-Path -LiteralPath $apk) { Remove-Item -LiteralPath $apk -Force }
# 签名参数全部来自调用参数或环境变量；min/max SDK 告诉 apksigner 按哪个系统范围选择签名方案。
& "$BT\apksigner.bat" sign `
    --ks $Keystore --ks-key-alias $Alias `
    --ks-pass ("pass:" + $StorePass) --key-pass ("pass:" + $KeyPass) `
    --min-sdk-version 24 --max-sdk-version 34 `
    --out $apk `
    "$BUILD\app-aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner 失败" }

Write-Host "== 7/7 校验 ==" -ForegroundColor Cyan
# 用 verify 再验一次签名；只打印证书输出的前 3 行，非零退出码视为构建失败。
$verifyOutput = & "$BT\apksigner.bat" verify --print-certs $apk 2>&1
$verifyExit = $LASTEXITCODE
$verifyOutput | Select-Object -First 3 | Write-Host
if ($verifyExit -ne 0) { throw "APK 签名校验失败" }
$size = [math]::Round((Get-Item -LiteralPath $apk).Length / 1KB, 1)
Write-Host ""
Write-Host "APK 生成成功: $apk ($size KB)" -ForegroundColor Green
