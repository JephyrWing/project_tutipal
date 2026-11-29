# Load TUTIPAL demo data into the local Compose DB (tutipal-db). PT-56 / WBS-TUT-0048.
# Run from the repository root: powershell -ExecutionPolicy Bypass -File infra/seed/seed-demo.ps1
# Targets the local Compose stack (infra/docker-compose.local.yml) only. Never run it against production.
# Start the backend at least once first so Flyway has created the schema.

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$envFile = Join-Path $root 'infra/.env.local'
$composeFile = Join-Path $root 'infra/docker-compose.local.yml'
$sqlFile = Join-Path $PSScriptRoot 'demo-seed.sql'

if (-not (Test-Path $envFile)) { throw "infra/.env.local is missing. Run infra/init-local.ps1 first." }

$compose = @('compose', '--env-file', $envFile, '-f', $composeFile)

# Copy the file into the container and run psql -f, so PowerShell pipes cannot re-encode the Korean text.
& docker @compose cp $sqlFile 'tutipal-db:/tmp/demo-seed.sql'
if ($LASTEXITCODE -ne 0) { throw "Could not copy into tutipal-db. Is the local Compose stack running?" }

# Use the container's own POSTGRES_USER / POSTGRES_DB, i.e. exactly what Compose resolved.
& docker @compose exec -T tutipal-db sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -f /tmp/demo-seed.sql'
$seedExit = $LASTEXITCODE
& docker @compose exec -T tutipal-db rm -f /tmp/demo-seed.sql | Out-Null
if ($seedExit -ne 0) { throw "Seeding failed (exit $seedExit)." }

Write-Host "Done. Log in to the demo accounts with dev login (POST /dev/login?n=1..9)."
