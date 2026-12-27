# With the backend running in another terminal and FLOWFORGE_API_KEY set:
$ErrorActionPreference = "Stop"
if (-not $env:FLOWFORGE_API_KEY) { throw "Set FLOWFORGE_API_KEY first." }
$headers = @{"X-API-Key"=$env:FLOWFORGE_API_KEY; "Idempotency-Key"=[Guid]::NewGuid().ToString()}
$body = @{type="demo-failure"; payload=@{failUntilAttempt=1}; maxAttempts=3; timeoutSeconds=30} | ConvertTo-Json
$job = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/jobs -Headers $headers -ContentType "application/json" -Body $body
for ($i=0; $i -lt 40; $i++) {
    $result=Invoke-RestMethod -Uri "http://localhost:8080/api/jobs/$($job.id)" -Headers $headers
    Write-Host "$($result.status) (attempt $($result.attempt_count))"
    if ($result.status -eq "completed") { if ($result.attempt_count -ne 2) {throw "Unexpected count"}; exit 0 }
    if ($result.status -in @("failed","dead_lettered","cancelled")) { throw "Unexpected terminal state" }
    Start-Sleep -Seconds 1
}
throw "Job did not complete before timeout."
