$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path -Parent $PSScriptRoot

function Invoke-LocalDocker([string[]] $arguments) {
    $result = & docker @arguments
    if ($LASTEXITCODE -ne 0) { throw 'Docker no pudo comprobar o configurar el piloto local de APARTA.' }
    $result
}

function New-LocalSecret {
    $buffer = New-Object byte[] 32
    $generator = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $generator.GetBytes($buffer)
        [Convert]::ToBase64String($buffer)
    } finally {
        $generator.Dispose()
    }
}

function Write-LocalFile([string] $path, [string] $value) {
    $file = [IO.File]::Open((Join-Path $projectDirectory $path), [IO.FileMode]::CreateNew)
    try {
        $bytes = [Text.Encoding]::UTF8.GetBytes($value + [Environment]::NewLine)
        $file.Write($bytes, 0, $bytes.Length)
    } finally {
        $file.Dispose()
    }
}

function Resolve-AccountSecret {
    if ($env:APARTA_ACCOUNT_SECRET) { return $env:APARTA_ACCOUNT_SECRET }
    $projectName = if ($env:COMPOSE_PROJECT_NAME) { $env:COMPOSE_PROJECT_NAME } else { 'aparta-local' }
    if (Test-Path -LiteralPath '.env') {
        $compose = (Invoke-LocalDocker @('compose', '-f', 'compose.yaml', 'config', '--no-interpolate', '--format', 'json')) -join [Environment]::NewLine
        $projectName = (ConvertFrom-Json -InputObject $compose).name
    }
    $projectFilter = "label=com.docker.compose.project=$projectName"
    $appId = Invoke-LocalDocker @('ps', '-aq', '--filter', $projectFilter, '--filter', 'label=com.docker.compose.service=app') |
        Select-Object -First 1
    if ($appId) {
        $template = '{{range .Config.Env}}{{if eq (index (split . "=") 0) "APARTA_ACCOUNT_SECRET"}}{{.}}{{end}}{{end}}'
        $saved = Invoke-LocalDocker @('inspect', '--format', $template, $appId)
        if ($saved -match '^APARTA_ACCOUNT_SECRET=(.+)$') { return $Matches[1] }
    }
    $volume = Invoke-LocalDocker @('volume', 'ls', '-q', '--filter', $projectFilter, '--filter', 'label=com.docker.compose.volume=aparta_db')
    if ($volume) {
        $db = @('compose', '-f', 'compose.yaml', 'exec', '-T', 'db', 'psql', '-U', 'aparta',
            '-d', 'aparta_local', '-XAtq', '-v', 'ON_ERROR_STOP=1', '-c')
        Invoke-LocalDocker @('compose', '-f', 'compose.yaml', 'up', '-d', '--no-recreate', '--wait', 'db') | Out-Null
        $hasProfiles = Invoke-LocalDocker ($db + "SELECT to_regclass('public.account_profiles') IS NOT NULL")
        if ($hasProfiles -eq 't' -and (Invoke-LocalDocker ($db + 'SELECT EXISTS (SELECT 1 FROM account_profiles)')) -eq 't') {
            throw 'Esta base ya tiene cuentas registradas. Carga la llave existente en APARTA_ACCOUNT_SECRET y vuelve a ejecutar el script.'
        }
    }
    New-LocalSecret
}

$overlay = @'
# APARTA - configuracion local de registro
services:
  app:
    extends:
      file: infra/compose.registro-local.yaml
      service: app
    env_file:
      - path: .env.registro.cuentas
        format: raw
    environment:
      APARTA_REGISTRATION_ENABLED: ${APARTA_REGISTRATION_ENABLED:-true}
  correo:
    extends:
      file: infra/compose.registro-local.yaml
      service: correo
    env_file:
      - path: .env.registro.buzon
        format: raw
'@

Push-Location -LiteralPath $projectDirectory
try {
    $hasOverride = Test-Path -LiteralPath 'compose.override.yaml'
    $existing = if ($hasOverride) { ([string](Get-Content -LiteralPath 'compose.override.yaml' -Raw)).Trim() -replace '\r' }
    if ((Test-Path -LiteralPath 'compose.override.yml') -or
        ($hasOverride -and $existing -ne ($overlay.Trim() -replace '\r'))) {
        throw 'Hay un archivo de configuración de Compose personalizado. Conserva ese archivo y usa el procedimiento alternativo del manual.'
    }
    if (-not (Test-Path -LiteralPath '.env.registro.cuentas')) {
        $secret = (Resolve-AccountSecret).Trim()
        if ($secret -notmatch '^[A-Za-z0-9+/]+={0,2}$' -or [Convert]::FromBase64String($secret).Length -lt 32) {
            throw 'La llave de cuenta debe contener al menos 32 bytes en Base64 en una sola línea.'
        }
        Write-LocalFile '.env.registro.cuentas' "APARTA_ACCOUNT_SECRET=$secret"
    }
    if (-not (Test-Path -LiteralPath '.env.registro.buzon')) {
        $password = if ($env:APARTA_MAIL_OPERATOR_PASSWORD) { $env:APARTA_MAIL_OPERATOR_PASSWORD } else { New-LocalSecret }
        if ($password -match '[\r\n]') { throw 'La contraseña de Mailpit debe escribirse en una sola línea.' }
        Write-LocalFile '.env.registro.buzon' "MP_UI_AUTH=operador:$password"
    }
    if (-not $hasOverride) { Write-LocalFile 'compose.override.yaml' $overlay }

    if (Test-Path -LiteralPath '.env') {
        Invoke-LocalDocker @('compose', '-f', 'compose.yaml', '-f', 'compose.override.yaml', 'config', '--quiet') | Out-Null
    }
    Write-Output 'Registro local preparado. El arranque habitual carga esta configuración.'
} finally {
    Pop-Location
}
