$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$JdkBin = "C:\Users\Naive\.gemini\antigravity\scratch\android-toolchain\jdk\jdk-21.0.13.1+2\bin"
$Javac = if (Get-Command javac -ErrorAction SilentlyContinue) { "javac" } else { Join-Path $JdkBin "javac.exe" }
$Java = if (Get-Command java -ErrorAction SilentlyContinue) { "java" } else { Join-Path $JdkBin "java.exe" }

if (-not (Test-Path $Javac) -or -not (Test-Path $Java)) {
    throw "Java 21 JDK not found. Install JDK 21 or update JdkBin in start.ps1."
}

New-Item -ItemType Directory -Force -Path (Join-Path $Root "out") | Out-Null
& $Javac -encoding UTF-8 -d (Join-Path $Root "out") (Join-Path $Root "src\*.java")
if ($LASTEXITCODE -ne 0) { throw "Compilation failed." }

$Port = if ($env:PORT) { $env:PORT } else { "4862" }
Write-Host "Starting Psi (ψ) // ani-cli Web at http://127.0.0.1:$Port"
Push-Location $Root
try {
    & $Java -cp (Join-Path $Root "out") AniCliWebServer $Port
} finally {
    Pop-Location
}
