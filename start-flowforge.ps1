
param([switch]$ResetCredentials)

$ErrorActionPreference = "Stop"
Set-Location -LiteralPath $PSScriptRoot

$root = $PSScriptRoot
$java = (Get-Command java.exe).Source
$python = Join-Path $root "ai\.venv\Scripts\python.exe"
$jar = Join-Path $root "dist\flowforge-api.jar"
$keyPath = Join-Path $root ".flowforge-local-key"

foreach ($file in @($python, $jar, $keyPath)) {
    if (-not (Test-Path -LiteralPath $file)) {
        throw "Required file missing: $file"
    }
}

function Test-Port([int]$port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        return $client.ConnectAsync("127.0.0.1", $port).Wait(1000)
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
}

Write-Host "Checking infrastructure..." -ForegroundColor Cyan

if (-not (Test-Port 5432)) {
    throw "PostgreSQL is not running. Start its Windows service."
}

if (-not (Test-Port 5672)) {
    throw "RabbitMQ is not running. Start its Windows service."
}

if ((Test-Port 8080) -or (Test-Port 8001)) {
    throw "Java or Python is already running. Stop it with Ctrl+C first."
}

$secretDir = Join-Path $env:LOCALAPPDATA "FlowForgeAI"
$dbFile = Join-Path $secretDir "postgres.dpapi"
$mqFile = Join-Path $secretDir "rabbitmq.dpapi"

$saveCredentials = $ResetCredentials -or 
    (-not (Test-Path $dbFile)) -or 
    (-not (Test-Path $mqFile))

if ($saveCredentials) {
    Write-Host "First-time credential setup" -ForegroundColor Cyan

    $dbPassword = Read-Host "PostgreSQL flowforge password" -AsSecureString
    $mqPassword = Read-Host "RabbitMQ flowforge password" -AsSecureString
} else {
    $dbPassword = (Get-Content -Raw $dbFile).Trim() | ConvertTo-SecureString
    $mqPassword = (Get-Content -Raw $mqFile).Trim() | ConvertTo-SecureString
}

$key = (Get-Content -Raw $keyPath).Trim()

if ([string]::IsNullOrWhiteSpace($key)) {
    throw "The local API key file is empty."
}

$pythonProcess = $null
$javaProcess = $null

try {
    Write-Host "Starting Python AI advisor..." -ForegroundColor Cyan

    $pythonProcess = Start-Process `
        -FilePath $python `
        -ArgumentList @("-m", "uvicorn", "main:app", "--host", "127.0.0.1", "--port", "8001") `
        -WorkingDirectory (Join-Path $root "ai") `
        -NoNewWindow -PassThru

    for ($i = 0; $i -lt 30; $i++) {
        if ($pythonProcess.HasExited) {
            throw "Python advisor stopped unexpectedly."
        }
        if (Test-Port 8001) { break }
        Start-Sleep -Seconds 1
    }

    if (-not (Test-Port 8001)) {
        throw "Python advisor failed to start."
    }

    $env:SPRING_DATASOURCE_URL = "jdbc:postgresql://localhost:5432/flowforge"
    $env:SPRING_DATASOURCE_USERNAME = "flowforge"
    $env:SPRING_DATASOURCE_PASSWORD = [System.Net.NetworkCredential]::new("", $dbPassword).Password

    $env:SPRING_FLYWAY_URL = $env:SPRING_DATASOURCE_URL
    $env:SPRING_FLYWAY_USER = $env:SPRING_DATASOURCE_USERNAME
    $env:SPRING_FLYWAY_PASSWORD = $env:SPRING_DATASOURCE_PASSWORD

    $env:SPRING_RABBITMQ_HOST = "localhost"
    $env:SPRING_RABBITMQ_PORT = "5672"
    $env:SPRING_RABBITMQ_USERNAME = "flowforge"
    $env:SPRING_RABBITMQ_PASSWORD = [System.Net.NetworkCredential]::new("", $mqPassword).Password

    $env:FLOWFORGE_API_KEY = $key
    $env:FLOWFORGE_AI_URL = "http://127.0.0.1:8001"
    $env:FLOWFORGE_TRANSPORT_ENABLED = "true"

    Write-Host "Starting FlowForge Java backend..." -ForegroundColor Cyan

    $javaProcess = Start-Process `
        -FilePath $java `
        -ArgumentList @("-Xms128m", "-Xmx384m", "-XX:+UseG1GC", "-jar", "dist\flowforge-api.jar", "--server.address=127.0.0.1") `
        -WorkingDirectory $root `
        -NoNewWindow -PassThru

    $ready = $false

    for ($i = 0; $i -lt 60; $i++) {
        if ($javaProcess.HasExited) {
            throw "Java backend stopped. Check the startup logs."
        }

        try {
            $health = Invoke-RestMethod `
                -Uri "http://127.0.0.1:8080/actuator/health" `
                -TimeoutSec 2

            if ($health.status -eq "UP") {
                Invoke-RestMethod `
                    -Uri "http://127.0.0.1:8080/api/stats" `
                    -Headers @{"X-API-Key" = $key} `
                    -TimeoutSec 2 | Out-Null

                $ready = $true
                break
            }
        } catch {
            Start-Sleep -Milliseconds 500
        }

        Start-Sleep -Seconds 1
    }

    if (-not $ready) {
        throw "Backend health or authentication check failed."
    }

    if ($saveCredentials) {
        New-Item -ItemType Directory -Path $secretDir -Force | Out-Null

        $dbPassword | ConvertFrom-SecureString | Set-Content -LiteralPath $dbFile
        $mqPassword | ConvertFrom-SecureString | Set-Content -LiteralPath $mqFile

        Write-Host "Encrypted credentials saved." -ForegroundColor Green
    }

    $key | Set-Clipboard

    Write-Host ""
    Write-Host "====================================" -ForegroundColor Green
    Write-Host "   FLOWFORGE AI IS READY" -ForegroundColor Green
    Write-Host "====================================" -ForegroundColor Green
    Write-Host "PostgreSQL : Connected"
    Write-Host "RabbitMQ   : Connected"
    Write-Host "Backend    : http://localhost:8080"
    Write-Host "AI advisor : http://127.0.0.1:8001"
    Write-Host "API key copied to clipboard."
    Write-Host "Paste it into the dashboard using Ctrl+V."
    Write-Host "Press Ctrl+C to stop the application."

    Start-Process "http://localhost:8080"

    while (-not $javaProcess.HasExited -and -not $pythonProcess.HasExited) {
        Start-Sleep -Seconds 1
    }
}
finally {
    foreach ($process in @($javaProcess, $pythonProcess)) {
        if ($process -and -not $process.HasExited) {
            Stop-Process -Id $process.Id -ErrorAction SilentlyContinue
        }
    }

    Remove-Item Env:SPRING_DATASOURCE_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:SPRING_FLYWAY_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:SPRING_RABBITMQ_PASSWORD -ErrorAction SilentlyContinue

    Write-Host "FlowForge AI stopped."
}
