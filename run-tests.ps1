param([string]$JdkBin = "")
$ErrorActionPreference = "Stop"

if (!$JdkBin) {
    if ($env:JAVA_HOME) { $JdkBin = Join-Path $env:JAVA_HOME "bin" }
    elseif (Get-Command javac.exe -ErrorAction SilentlyContinue) { $JdkBin = Split-Path (Get-Command javac.exe).Source }
    else { throw "Indica -JdkBin con la carpeta bin de un JDK." }
}
$javac = Join-Path $JdkBin "javac.exe"
$java = Join-Path $JdkBin "java.exe"
Set-Location $PSScriptRoot

& (Join-Path $PSScriptRoot "build-server.ps1") -JdkBin $JdkBin
$verify = Join-Path $PSScriptRoot ".verification"
$classes = Join-Path $verify "classes"
$appData = Join-Path $verify "appdata"
foreach ($dir in @($classes, $appData)) {
    if (Test-Path -LiteralPath $dir) { Remove-Item -LiteralPath $dir -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
}
& $javac -cp build -d $classes (Get-ChildItem tests\*.java | ForEach-Object FullName)
if ($LASTEXITCODE -ne 0) { throw "Error compilando pruebas." }

# Las pruebas usan un APPDATA aislado; nunca tocan la configuracion real ni envian a impresoras.
$previousAppData = $env:APPDATA
$env:APPDATA = $appData
try {
    $failed = @()
    foreach ($test in Get-ChildItem tests\*.java) {
        & $java "-Djava.awt.headless=true" -cp "build;$classes" $test.BaseName
        if ($LASTEXITCODE -ne 0) { $failed += $test.BaseName }
    }
} finally { $env:APPDATA = $previousAppData }
if ($failed.Count) { throw "Pruebas fallidas: $($failed -join ', ')" }
Write-Host "Todas las pruebas pasaron."
