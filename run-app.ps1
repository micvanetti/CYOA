# .\run-app.ps1               starts the database, the backend and the frontend, each in its own window, and opens the browser
# .\run-app.ps1 -BackendOnly  starts the database and runs just the backend in this window (Ctrl+C stops it)
param([switch]$BackendOnly)

$ErrorActionPreference = 'Stop'
$backendPath = Join-Path $PSScriptRoot 'backend'
$frontendPath = Join-Path $PSScriptRoot 'frontend'
if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) { throw 'Maven (mvn) is not on PATH.' }
if (-not $BackendOnly -and -not (Get-Command npm -ErrorAction SilentlyContinue)) { throw 'Node.js and npm are not on PATH.' }

# Loads every KEY=value line of the project-root .env file (such as OPENAI_API_KEY) into environment
# variables, unless a variable is already set in this window.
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
}
if ([string]::IsNullOrWhiteSpace($env:OPENAI_API_KEY)) {
    throw 'OPENAI_API_KEY was not found. Add OPENAI_API_KEY=your-key to the project-root .env file.'
}

if (-not $BackendOnly -and -not (Test-Path (Join-Path $frontendPath 'node_modules'))) {
    Push-Location $frontendPath
    try { npm install; if ($LASTEXITCODE -ne 0) { throw 'Frontend dependency installation failed.' } }
    finally { Pop-Location }
}
if (Get-Command docker -ErrorAction SilentlyContinue) {
    docker compose -f (Join-Path $PSScriptRoot 'docker-compose.yml') up -d --wait db
    if ($LASTEXITCODE -ne 0) { throw 'Could not start the Postgres container.' }
} else {
    Write-Warning 'Docker was not found. Start Postgres yourself (database "adventure", user "adventure", password "adventure" on localhost:5432).'
}

if ($BackendOnly) {
    Set-Location $backendPath
    mvn spring-boot:run
} else {
    Start-Process powershell.exe -WorkingDirectory $backendPath -ArgumentList '-NoExit', '-Command', 'mvn spring-boot:run'
    Start-Process powershell.exe -WorkingDirectory $frontendPath -ArgumentList '-NoExit', '-Command', 'npm start'
    Start-Process 'http://localhost:4201'
}
