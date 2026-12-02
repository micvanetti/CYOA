$ErrorActionPreference = 'Stop'
$backendPath = Join-Path $PSScriptRoot 'backend'
$frontendPath = Join-Path $PSScriptRoot 'frontend'
if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) { throw 'Maven (mvn) is not on PATH.' }
if (-not (Get-Command npm -ErrorAction SilentlyContinue)) { throw 'Node.js and npm are not on PATH.' }
if ([string]::IsNullOrWhiteSpace($env:OPENAI_API_KEY)) {
    $envFile = Join-Path $PSScriptRoot '.env'
    if (Test-Path -LiteralPath $envFile) {
        foreach ($line in Get-Content -LiteralPath $envFile) {
            if ($line -match '^\s*OPENAI_API_KEY\s*=\s*(.*?)\s*$') {
                $key = $Matches[1].Trim()
                if ($key.Length -ge 2 -and (($key.StartsWith('"') -and $key.EndsWith('"')) -or ($key.StartsWith("'") -and $key.EndsWith("'")))) {
                    $key = $key.Substring(1, $key.Length - 2)
                }
                if (-not [string]::IsNullOrWhiteSpace($key)) { $env:OPENAI_API_KEY = $key }
                break
            }
        }
    }
}
if ([string]::IsNullOrWhiteSpace($env:OPENAI_API_KEY)) {
    throw 'OPENAI_API_KEY was not found. Add OPENAI_API_KEY=your-key to the project-root .env file.'
}

if (-not (Test-Path (Join-Path $frontendPath 'node_modules'))) {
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
Start-Process powershell.exe -WorkingDirectory $backendPath -ArgumentList '-NoExit', '-Command', 'mvn spring-boot:run'
Start-Process powershell.exe -WorkingDirectory $frontendPath -ArgumentList '-NoExit', '-Command', 'npm start'
Start-Process 'http://localhost:4201'