param(
    [string]$DesktopPluginDir = "C:\Users\danth\runelite-plugins\ge-copilot",
    [string]$DesktopRootDir = "C:\Users\danth\runelite-plugins",
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"

$MobilePluginDir = Split-Path -Parent $PSScriptRoot
$MobileMain = Join-Path $MobilePluginDir "src\main\java\com\jblors\rlm\plugins\gecopilot"
$MobileTest = Join-Path $MobilePluginDir "src\test\java\com\jblors\rlm\plugins\gecopilot"

$DesktopMain = Join-Path $DesktopPluginDir "src\main\java\com\gecopilot"
$DesktopTest = Join-Path $DesktopPluginDir "src\test\java\com\gecopilot"

if (-not (Test-Path $DesktopMain)) {
    throw "Desktop plugin directory not found: $DesktopMain"
}

$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

# Preserve Desktop-specific @ConfigGroup, @PluginDescriptor name, and LocalStore account hash prefix
$DesktopConfigPath = Join-Path $DesktopMain "GeCopilotConfig.java"
$DesktopPluginPath = Join-Path $DesktopMain "GeCopilotPlugin.java"
$DesktopStorePath  = Join-Path $DesktopMain "LocalStore.java"

$DesktopConfigGroup = "gecopilot"
if (Test-Path $DesktopConfigPath) {
    $cfgRaw = [System.IO.File]::ReadAllText($DesktopConfigPath, $Utf8NoBom)
    if ($cfgRaw -match '@ConfigGroup\("([^"]+)"\)') {
        $DesktopConfigGroup = $Matches[1]
    }
}

$DesktopPluginNameExpr = '"GE Copilot"'
if (Test-Path $DesktopPluginPath) {
    $plugRaw = [System.IO.File]::ReadAllText($DesktopPluginPath, $Utf8NoBom)
    if ($plugRaw -match '(?m)^\s*name\s*=\s*([^,\r\n]+)') {
        $DesktopPluginNameExpr = $Matches[1].Trim()
    }
}

$DesktopHashPrefix1 = "ge-copilot-rlm:"
$DesktopHashPrefix2 = "ge-copilot-rlm-name:"
if (Test-Path $DesktopStorePath) {
    $storeRaw = [System.IO.File]::ReadAllText($DesktopStorePath, $Utf8NoBom)
    if ($storeRaw -match '\?\s*\("([^"]+)"\s*\+\s*accountHash\)') {
        $DesktopHashPrefix1 = $Matches[1]
    }
    if ($storeRaw -match ':\s*\("([^"]+)"\s*\+\s*\(fallbackName') {
        $DesktopHashPrefix2 = $Matches[1]
    }
}

Write-Host "Syncing GE Copilot Mobile -> Desktop ($DesktopMain)" -ForegroundColor Cyan
Write-Host "  Preserving ConfigGroup : $DesktopConfigGroup"
Write-Host "  Preserving Plugin Name : $DesktopPluginNameExpr"
Write-Host "  Preserving Hash Prefix : $DesktopHashPrefix1"

$MainFiles = @(
    "AlphaV5Engine.java",
    "ArbitrageEngine.java",
    "CrowdFeedbackTracker.java",
    "FcComparisonLogger.java",
    "GeCopilotConfig.java",
    "GeCopilotPanel.java",
    "GeCopilotPlugin.java",
    "GePriceGraphFrame.java",
    "LocalStore.java",
    "SwingEngine.java",
    "TradingMode.java",
    "WikiMarketClient.java"
)

foreach ($file in $MainFiles) {
    $src = Join-Path $MobileMain $file
    $dst = Join-Path $DesktopMain $file
    $text = [System.IO.File]::ReadAllText($src, $Utf8NoBom)
    $text = $text.Replace("com.jblors.rlm.plugins.gecopilot", "com.gecopilot")

    if ($file -eq "GeCopilotConfig.java") {
        $text = $text.Replace('@ConfigGroup("rlmgecopilot")', "@ConfigGroup(`"$DesktopConfigGroup`")")
    }
    elseif ($file -eq "GeCopilotPlugin.java") {
        $text = $text.Replace('name = RlmName.PREFIX + "GE Copilot"', "name = $DesktopPluginNameExpr")
        $text = $text.Replace('private static final String CONFIG_GROUP = "rlmgecopilot";', "private static final String CONFIG_GROUP = `"$DesktopConfigGroup`";")
    }
    elseif ($file -eq "LocalStore.java") {
        $text = $text.Replace('"ge-copilot-rlm:"', "`"$DesktopHashPrefix1`"")
        $text = $text.Replace('"ge-copilot-rlm-name:"', "`"$DesktopHashPrefix2`"")
    }

    [System.IO.File]::WriteAllText($dst, $text, $Utf8NoBom)
    Write-Host "  [OK] $file" -ForegroundColor Green
}

if (Test-Path $DesktopTest) {
    $testSrc = Join-Path $MobileTest "AntiCrowdArbSwingTest.java"
    $testDst = Join-Path $DesktopTest "AntiCrowdArbSwingTest.java"
    $testText = [System.IO.File]::ReadAllText($testSrc, $Utf8NoBom)
    $testText = $testText.Replace("com.jblors.rlm.plugins.gecopilot", "com.gecopilot")
    [System.IO.File]::WriteAllText($testDst, $testText, $Utf8NoBom)
    Write-Host "  [OK] test/AntiCrowdArbSwingTest.java" -ForegroundColor Green
}

if (-not $SkipBuild) {
    Write-Host "`nBuilding & installing Desktop RuneLite plugin..." -ForegroundColor Cyan
    Push-Location $DesktopRootDir
    try {
        & .\gradlew.bat :ge-copilot:test :launcher:installDist --no-daemon
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle build failed with exit code $LASTEXITCODE"
        }
    }
    finally {
        Pop-Location
    }
    Write-Host "`nDone! Desktop GE Copilot updated, tested, and installed." -ForegroundColor Green
}
