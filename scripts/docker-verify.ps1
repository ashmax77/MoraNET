# Smoke-tests the MoraNET runtime Docker image (build + /api/health).
# Requires a running Docker daemon.
$ErrorActionPreference = "Stop"

$Image = if ($env:MORANET_IMAGE) { $env:MORANET_IMAGE } else { "moranet:local" }
$Name = "moranet-docker-verify"

Write-Host "Building $Image ..."
docker build -t $Image .

docker rm -f $Name 2>$null | Out-Null
Write-Host "Starting container $Name ..."
docker run -d --name $Name -p 18080:8080 $Image | Out-Null

try {
    $healthy = $false
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Seconds 1
        try {
            $response = Invoke-WebRequest -Uri "http://127.0.0.1:18080/api/health" -UseBasicParsing -TimeoutSec 2
            if ($response.StatusCode -eq 200) {
                Write-Host "Health check OK: $($response.Content)"
                $healthy = $true
                break
            }
        } catch {
            # keep polling while the JVM starts
        }
    }
    if (-not $healthy) {
        docker logs $Name
        throw "Timed out waiting for /api/health on port 18080"
    }
    Write-Host "Docker verify: PASS"
} finally {
    docker rm -f $Name | Out-Null
}
