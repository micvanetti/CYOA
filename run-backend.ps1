$ErrorActionPreference = 'Stop'
$backendPath = Join-Path $PSScriptRoot 'backend'
if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) { throw 'Maven (mvn) is not on PATH.' }

# Loads every KEY=value line of the project-root .env file (OPENAI_API_KEY, ADMIN_TOKEN, ...)
# into environment variables, unless a variable is already set in this window.
$envFile = Join-Path $PSScriptRoot '.env'
if (Test-Path -LiteralPath $envFile) {
    foreach ($line in Get-Content -LiteralPath $envFile) {
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$') {
            $name = $Matches[1]
            $value = $Matches[2]
            if ($value.Length -ge 2 -and (($value.StartsWith('"') -and $value.EndsWith('"')) -or ($value.StartsWith("'") -and $value.EndsWith("'")))) {
                $value = $value.Substring(1, $value.Length - 2)
            }
            if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name)) -and $value -ne '') {
                [Environment]::SetEnvironmentVariable($name, $value)
            }
        }
    }
} else {
    Write-Warning ".env not found at $envFile"
}

if ([string]::IsNullOrWhiteSpace($env:OPENAI_API_KEY)) { Write-Warning 'OPENAI_API_KEY is not set: generating AI stories will fail.' }
if ([string]::IsNullOrWhiteSpace($env:ADMIN_TOKEN)) { Write-Warning 'ADMIN_TOKEN is not set: /admin.html will answer that the report is switched off.' }

if (Get-Command docker -ErrorAction SilentlyContinue) {
    docker compose -f (Join-Path $PSScriptRoot 'docker-compose.yml') up -d --wait db
    if ($LASTEXITCODE -ne 0) { throw 'Could not start the Postgres container.' }
} else {
    Write-Warning 'Docker was not found. Start Postgres yourself (database "adventure", user "adventure", password "adventure" on localhost:5432).'
}

Set-Location $backendPath
mvn spring-boot:run