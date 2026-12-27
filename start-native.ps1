# FlowForge AI — native Windows startup (no Docker).
# Requires: Java 21, local PostgreSQL 15 on :5432, local RabbitMQ on :5672.
# Preserves docker-compose.yml; use start-local.ps1 when Docker is available.
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not (Get-Command java -ErrorAction SilentlyContinue)) {
    throw "Install Java 21 first (java not found on PATH)."
}

# --- Lightweight memory profile for ~4 GB hosts ---
$env:FLOWFORGE_DB_URL = if ($env:FLOWFORGE_DB_URL) { $env:FLOWFORGE_DB_URL } else { "jdbc:postgresql://localhost:5432/flowforge" }
$env:FLOWFORGE_DB_USER = if ($env:FLOWFORGE_DB_USER) { $env:FLOWFORGE_DB_USER } else { "flowforge" }
$env:FLOWFORGE_DB_PASSWORD = if ($env:FLOWFORGE_DB_PASSWORD) { $env:FLOWFORGE_DB_PASSWORD } else { "flowforge" }
$env:FLOWFORGE_RABBIT_HOST = if ($env:FLOWFORGE_RABBIT_HOST) { $env:FLOWFORGE_RABBIT_HOST } else { "localhost" }
$env:FLOWFORGE_RABBIT_PORT = if ($env:FLOWFORGE_RABBIT_PORT) { $env:FLOWFORGE_RABBIT_PORT } else { "5672" }
$env:FLOWFORGE_RABBIT_USER = if ($env:FLOWFORGE_RABBIT_USER) { $env:FLOWFORGE_RABBIT_USER } else { "flowforge" }
$env:FLOWFORGE_RABBIT_PASSWORD = if ($env:FLOWFORGE_RABBIT_PASSWORD) { $env:FLOWFORGE_RABBIT_PASSWORD } else { "flowforge" }
$env:FLOWFORGE_BIND = if ($env:FLOWFORGE_BIND) { $env:FLOWFORGE_BIND } else { "127.0.0.1" }
# Keep AI/ML and observability off until core works
if (-not $env:FLOWFORGE_AI_URL) { $env:FLOWFORGE_AI_URL = "" }
$env:FLOWFORGE_TRANSPORT_ENABLED = if ($env:FLOWFORGE_TRANSPORT_ENABLED) { $env:FLOWFORGE_TRANSPORT_ENABLED } else { "true" }

# Secure local API key (gitignored)
if (-not $env:FLOWFORGE_API_KEY) {
    $KeyPath = Join-Path $PSScriptRoot ".flowforge-local-key"
    if (-not (Test-Path $KeyPath)) {
        $bytes = New-Object byte[] 32
        $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        ([BitConverter]::ToString($bytes) -replace "-", "").ToLowerInvariant() | Set-Content -NoNewline $KeyPath
        Write-Host "Created local API key file: .flowforge-local-key (do not commit)"
    }
    $env:FLOWFORGE_API_KEY = (Get-Content -Raw $KeyPath).Trim()
}

function Test-TcpPort([string]$HostName, [int]$Port, [int]$TimeoutMs = 1500) {
    try {
        $client = New-Object System.Net.Sockets.TcpClient
        $iar = $client.BeginConnect($HostName, $Port, $null, $null)
        $ok = $iar.AsyncWaitHandle.WaitOne($TimeoutMs, $false)
        if (-not $ok) { $client.Close(); return $false }
        $client.EndConnect($iar)
        $client.Close()
        return $true
    } catch { return $false }
}

Write-Host "Checking PostgreSQL on 127.0.0.1:5432 ..."
if (-not (Test-TcpPort "127.0.0.1" 5432)) {
    throw "PostgreSQL is not accepting connections on 127.0.0.1:5432. Start the postgresql Windows service first."
}
Write-Host "Checking RabbitMQ on 127.0.0.1:5672 ..."
if (-not (Test-TcpPort "127.0.0.1" 5672)) {
    throw "RabbitMQ is not accepting connections on 127.0.0.1:5672. Start the RabbitMQ Windows service first."
}

$jar = Join-Path $PSScriptRoot "dist/flowforge-api.jar"
if (-not (Test-Path $jar)) {
    if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) {
        throw "dist/flowforge-api.jar missing and Maven not found. Place the JAR under dist/ or install Maven."
    }
    Write-Host "Building JAR with Maven..."
    mvn -B -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw "Maven build failed." }
    $jar = Join-Path $PSScriptRoot "target/flowforge-api-1.0.0-SNAPSHOT.jar"
}

Write-Host ""
Write-Host "Dashboard: http://localhost:8080"
Write-Host "Local API key (keep private): $env:FLOWFORGE_API_KEY"
Write-Host "Java heap: -Xms128m -Xmx384m (lightweight profile)"
Write-Host "Press Ctrl+C to stop the API (PostgreSQL/RabbitMQ services keep running)."
Write-Host ""

# Lightweight JVM: 128–384 MiB heap, G1GC (matches README memory profile)
& java "-Xms128m" "-Xmx384m" "-XX:+UseG1GC" "-XX:MaxMetaspaceSize=128m" "-jar" $jar
