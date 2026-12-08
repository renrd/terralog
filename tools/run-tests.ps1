#!/usr/bin/env pwsh
# 在 ASCII 路径的镜像里跑单元测试。
#
# 原因：Gradle 测试 worker 在含中文的路径下会 ClassNotFoundException
# （构建 assembleDebug 不受影响）。所以把源码镜像到 D:\arkprogress-test 再跑。
#
# 用法：powershell -ExecutionPolicy Bypass -File tools/run-tests.ps1

$ErrorActionPreference = "Stop"
$src = Split-Path -Parent $PSScriptRoot
$dst = "D:\arkprogress-test"

if (-not $env:JAVA_HOME) {
    $candidates = @(
        "C:\Program Files\Microsoft\jdk-21.0.9.10-hotspot",
        "C:\Program Files\Android\Android Studio\jbr"
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { $env:JAVA_HOME = $c; break }
    }
}

if (-not (Test-Path $dst)) { New-Item -ItemType Directory -Force -Path $dst | Out-Null }

robocopy $src $dst /E /XD build .gradle .git /NFL /NDL /NJH /NJS /NP | Out-Null
& "$dst\gradlew.bat" -p $dst :app:testDebugUnitTest --console=plain
exit $LASTEXITCODE
