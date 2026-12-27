<#
.SYNOPSIS
    Builds the E2E test build of W10Wheel (an app-image of jpackage) for the E2E tests of
    W10Wheel.NET (E2E/Run-E2E.ps1), run in Windows Sandbox.

.DESCRIPTION
    sbt -DW10WheelE2E=true: the inputs of the test agent are taken as physical (src/e2e/scala). Never a
    release: its jpackage input is staged in target/jpackage-e2e, not in target/jpackage, and the app
    image goes to OutDir only.

.EXAMPLE
    pwsh dist/build-e2e.ps1 -OutDir C:\work\e2e\java
#>
param(
    # The folder of the app image (W10Wheel.exe in it): emptied first
    [Parameter(Mandatory)][string]$OutDir,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$SbtCommand = "sbt"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot

# As build-portable-zip.ps1
if ([string]::IsNullOrWhiteSpace($JavaHome) -or -not (Test-Path (Join-Path $JavaHome "bin\jpackage.exe"))) {
    $FallbackJavaHome = "C:\Program Files\Java\jdk-25.0.5.1"
    if (Test-Path (Join-Path $FallbackJavaHome "bin\jpackage.exe")) {
        $JavaHome = $FallbackJavaHome
    }
    else {
        throw "jpackage.exe not found. Set -JavaHome or JAVA_HOME to a JDK 25 installation."
    }
}
$env:JAVA_HOME = $JavaHome
$env:PATH = "$JavaHome\bin;$env:PATH"

if ($SbtCommand -eq "sbt" -and -not (Get-Command sbt -ErrorAction SilentlyContinue)) {
    $FallbackSbt = "C:\sbt\bin\sbt.bat"
    if (-not (Test-Path $FallbackSbt)) {
        throw "sbt command not found on PATH and fallback '$FallbackSbt' does not exist."
    }
    $SbtCommand = $FallbackSbt
}

Push-Location $RepoRoot
try {
    & $SbtCommand -DW10WheelE2E=true --server stageJpackageInput
    if ($LASTEXITCODE -ne 0) { throw "sbt stageJpackageInput failed with exit code $LASTEXITCODE" }
}
finally {
    Pop-Location
}

$jpackageDir = Join-Path $RepoRoot "target\jpackage-e2e"
$mainJar = (Get-Content (Join-Path $jpackageDir "main-jar.txt") -Raw).Trim()
$OutDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutDir)
$dest = Join-Path $OutDir "image"
if (Test-Path $OutDir) { Remove-Item -Recurse -Force $OutDir }
New-Item -ItemType Directory -Force -Path $dest | Out-Null

& (Join-Path $JavaHome "bin\jpackage.exe") `
    --type app-image `
    --name W10Wheel `
    --input (Join-Path $jpackageDir "input") `
    --main-jar $mainJar `
    --main-class hooktest.W10Wheel `
    --add-modules "java.base,java.desktop,java.logging,java.net.http,jdk.unsupported" `
    --java-options '--enable-native-access=ALL-UNNAMED' `
    --dest $dest
if ($LASTEXITCODE -ne 0) { throw "jpackage failed with exit code $LASTEXITCODE" }

# The app image itself as OutDir (W10Wheel.exe in it)
Get-ChildItem (Join-Path $dest "W10Wheel") | Move-Item -Destination $OutDir
Remove-Item -Recurse -Force $dest
Write-Host "Built: $(Join-Path $OutDir 'W10Wheel.exe')"
