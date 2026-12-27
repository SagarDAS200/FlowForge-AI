# Run from the project directory in PowerShell.
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) { throw "Install and start Docker Desktop first." }
if (-not (Get-Command java -ErrorAction SilentlyContinue)) { throw "Install Java 21 first." }
if (-not $env:FLOWFORGE_API_KEY) {
    $KeyPath = Join-Path $PSScriptRoot ".flowforge-local-key"
    if (-not (Test-Path $KeyPath)) {
        $bytes = New-Object byte[] 32
        $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        ([BitConverter]::ToString($bytes) -replace "-", "").ToLowerInvariant() | Set-Content -NoNewline $KeyPath
    }
    $env:FLOWFORGE_API_KEY = (Get-Content -Raw $KeyPath).Trim()
}
docker compose up -d --wait postgres rabbitmq
if ($LASTEXITCODE -ne 0) { throw "Database or broker startup failed. Run docker compose logs." }
$jar = Join-Path $PSScriptRoot "dist/flowforge-api.jar"
if (-not (Test-Path $jar)) {
    if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) { throw "Install Maven 3.9+ to build the project." }
    mvn -B -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw "Maven build failed." }
    $jar = Join-Path $PSScriptRoot "target/flowforge-api-1.0.0-SNAPSHOT.jar"
}
Write-Host "Dashboard: http://localhost:8080"
Write-Host "Local API key (keep private): $env:FLOWFORGE_API_KEY"
& java "-Xms128m" "-Xmx384m" "-XX:+UseG1GC" "-jar" $jar
