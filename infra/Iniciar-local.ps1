$ErrorActionPreference = 'Stop'
$apartaProject = Split-Path -Parent $PSScriptRoot

function New-ApartaSecret([int] $bytes) {
    $buffer = New-Object byte[] $bytes
    $generator = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $generator.GetBytes($buffer)
        [Convert]::ToBase64String($buffer)
    } finally {
        $generator.Dispose()
    }
}

Push-Location -LiteralPath $apartaProject
try {
    docker info --format '{{.ServerVersion}}'
    if ($LASTEXITCODE -ne 0) {
        throw 'Inicia Docker Desktop y espera a que el motor Linux esté listo.'
    }
    if (-not (Test-Path -LiteralPath '.env')) {
        @(
            'APARTA_LOCAL_PORT=8080'
            "DATABASE_PASSWORD=$(New-ApartaSecret 24)"
            "SESSION_SECRET=$(New-ApartaSecret 32)"
            "APARTA_TEST_PASSWORD=$(New-ApartaSecret 24)"
            "APARTA_TEST_PASSWORD_2=$(New-ApartaSecret 24)"
        ) | Set-Content -LiteralPath '.env' -Encoding ASCII
    }
    docker compose up --build -d
    if ($LASTEXITCODE -ne 0) {
        throw 'Docker Compose no completó el inicio de Aparta.'
    }
    $portLine = Select-String -LiteralPath '.env' -Pattern '^APARTA_LOCAL_PORT=([0-9]+)$' | Select-Object -First 1
    $localPort = if ($portLine) { $portLine.Matches[0].Groups[1].Value } else { '8080' }
    $localOrigin = "http://127.0.0.1:$localPort"
    foreach ($attempt in 1..45) {
        try {
            $health = Invoke-RestMethod -Uri "$localOrigin/actuator/health" -TimeoutSec 2
            if ($health.status -eq 'UP') {
                Write-Output "APARTA disponible en $localOrigin"
                Write-Output 'Usuarios sintéticos mariana y alex. Sus contraseñas se encuentran en .env.'
                return
            }
        } catch {
            Start-Sleep -Seconds 2
        }
    }
    throw 'APARTA no respondió a la verificación de salud. Consulta docker compose logs app.'
} finally {
    Pop-Location
}
