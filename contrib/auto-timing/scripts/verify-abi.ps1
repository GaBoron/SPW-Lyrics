param(
    [string]$SpmodPath = "",
    [string]$SpwHostArchive = "",
    [switch]$RequireHost
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$srcMain = Join-Path $repoRoot "src\main\kotlin"

Write-Host "=== 1. 静态规范检查 ==="
$scatteredSymbols = Get-ChildItem -LiteralPath $srcMain -Recurse -File -Filter "*.kt" |
    Where-Object { $_.Name -ne "SpwHostSymbols.kt" } |
    Select-String -CaseSensitive -Pattern '\\u0[0-9A-Fa-f]{3}|"[A-Za-z][A-Za-z0-9]*-(?=[A-Za-z0-9_-]{7}")[A-Za-z0-9_-]*[A-Z0-9_][A-Za-z0-9_-]*"'

if ($scatteredSymbols) {
    Write-Error "发现散落在 SpwHostSymbols.kt 之外的混淆符号字面量：`n$($scatteredSymbols | Out-String)"
}
Write-Host "  [OK] SpwHostSymbols 集中管理检查通过（0 处散落混淆符号）"

$forbiddenHttpServer = Get-ChildItem -LiteralPath $srcMain -Recurse -File -Filter "*.kt" |
    Select-String -Pattern 'com\.sun\.net\.httpserver'

if ($forbiddenHttpServer) {
    Write-Error "发现禁止使用的 jdk.httpserver 引用：`n$($forbiddenHttpServer | Out-String)"
}
Write-Host "  [OK] SPW 精简 JRE 模块约束检查通过（0 处 jdk.httpserver 引用）"

Write-Host "=== 2. 定位构建产物与 SPW 宿主归档 ==="
if ([string]::IsNullOrWhiteSpace($SpmodPath)) {
    $latestSpmod = Get-ChildItem -LiteralPath (Join-Path $repoRoot "build\libs") -Filter "*.spmod" -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if (-not $latestSpmod) {
        Write-Error "未找到 .spmod 构建产物，请先运行 .\gradlew.bat plugin"
    }
    $SpmodPath = $latestSpmod.FullName
}
Write-Host "  spmod: $SpmodPath"

if ([string]::IsNullOrWhiteSpace($SpwHostArchive)) {
    $pkg = Get-AppxPackage -Name "*SaltPlayer*" -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($pkg -and $pkg.InstallLocation) {
        $candidate = Join-Path $pkg.InstallLocation "app\ffmpeg-x64.dll"
        if (Test-Path -LiteralPath $candidate) {
            $SpwHostArchive = $candidate
        }
    }
    if ([string]::IsNullOrWhiteSpace($SpwHostArchive)) {
        $steamPath = (Get-ItemProperty -Path 'HKCU:\Software\Valve\Steam' -ErrorAction SilentlyContinue).SteamPath
        $steamLibs = @()
        if ($steamPath) {
            $steamLibs += $steamPath
            $vdf = Join-Path $steamPath 'steamapps\libraryfolders.vdf'
            if (Test-Path -LiteralPath $vdf) {
                Select-String -LiteralPath $vdf -Pattern '"path"\s+"([^"]+)"' | ForEach-Object {
                    $steamLibs += ($_.Matches[0].Groups[1].Value -replace '\\\\', '\')
                }
            }
        }
        foreach ($lib in ($steamLibs | Select-Object -Unique)) {
            $cand = Join-Path $lib 'steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll'
            if (Test-Path -LiteralPath $cand) {
                $SpwHostArchive = $cand
                break
            }
        }
    }
}

if ([string]::IsNullOrWhiteSpace($SpwHostArchive) -or -not (Test-Path -LiteralPath $SpwHostArchive)) {
    if ($RequireHost) { Write-Error "要求完整 ABI 校验，但未找到 SPW 宿主归档。请传入 -SpwHostArchive。" }
    Write-Warning "未自动定位到本机 SPW 宿主归档；跳过字节码 ABI 与宿主符号检查。完整门禁请传 -RequireHost -SpwHostArchive <路径>。"
    exit 0
}
Write-Host "  host : $SpwHostArchive"

# 定位 JDK 25+ java.exe（java.lang.classfile 需 JDK 24+）
$javaExe = $null
$jdkRoots = @(
    (Join-Path $env:USERPROFILE ".gradle\jdks"),
    (Join-Path $env:USERPROFILE ".jdks"),
    "C:\Program Files\Eclipse Adoptium",
    "C:\Program Files\Java",
    "C:\Program Files\Microsoft"
)
foreach ($jdkRoot in $jdkRoots) {
    if (-not $javaExe -and (Test-Path -LiteralPath $jdkRoot)) {
        $javaExe = Get-ChildItem -LiteralPath $jdkRoot -Recurse -Depth 3 -Filter "java.exe" -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -match '2[4-9]|3[0-9]' } |
            Select-Object -First 1 -ExpandProperty FullName
    }
}
if (-not $javaExe -and $env:JAVA_HOME) {
    $cand = Join-Path $env:JAVA_HOME "bin\java.exe"
    if (Test-Path -LiteralPath $cand) { $javaExe = $cand }
}
if (-not $javaExe) {
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if ($cmd) { $javaExe = $cmd.Source }
}
if (-not $javaExe) {
    Write-Error "未找到 JDK 25 java.exe（请确认已安装 JDK 25 或设置 JAVA_HOME）"
}

Write-Host "=== 3. 执行 Compose ABI 与宿主符号契约校验 ==="
$verifier = Join-Path $PSScriptRoot "VerifyComposeAbi.java"
& $javaExe '-Dstdout.encoding=UTF-8' $verifier $SpmodPath $SpwHostArchive
if ($LASTEXITCODE -ne 0) {
    Write-Error "ABI 或宿主符号契约校验失败（退出码 $LASTEXITCODE）。"
}
Write-Host "=== ABI、宿主符号与静态规范校验全部通过 ==="
