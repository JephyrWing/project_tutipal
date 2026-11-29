# Load TUTIPAL demo data into the local Compose DB (tutipal-db). PT-56 / WBS-TUT-0048.
# Run from the repository root: powershell -ExecutionPolicy Bypass -File infra/seed/seed-demo.ps1 [-Reset]
#   -Reset  first removes only the seeded demo rooms (infra/seed/demo-seed-reset.sql), then loads them again.
# Targets the local Compose stack (infra/docker-compose.local.yml) only. Never run it against production.
# Start the backend at least once first so Flyway has created the schema.
# Behaviour is checked by DemoSeedPostgresTest (Gradle task seedDbTest, CI job review-db).

param([switch]$Reset)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$envFile = Join-Path $root 'infra/.env.local'
$composeFile = Join-Path $root 'infra/docker-compose.local.yml'
$seedFile = Join-Path $PSScriptRoot 'demo-seed.sql'
$resetFile = Join-Path $PSScriptRoot 'demo-seed-reset.sql'

if (-not (Test-Path $envFile)) { throw "infra/.env.local is missing. Run infra/init-local.ps1 first." }

# Guard: the Compose project must be the local one. The production stack uses COMPOSE_PROJECT_NAME=tutipal
# (infra/.env.prod.example), so a changed or missing local name could point docker compose at production containers.
# The checked name is passed with -p on every call: -p wins over a COMPOSE_PROJECT_NAME environment variable,
# so the shell environment cannot redirect the commands to another project after the check.
$projectName = ''
foreach ($line in [IO.File]::ReadAllLines($envFile)) {
    if ($line -match '^\s*COMPOSE_PROJECT_NAME\s*=\s*(.*?)\s*$') { $projectName = $Matches[1].Trim('"', "'") }
}
if ($projectName -notmatch '^[a-z0-9][a-z0-9_-]*-local$') {
    throw "COMPOSE_PROJECT_NAME in infra/.env.local must be a local project name ending in '-local' (got '$projectName'). Refusing to seed."
}

$compose = @('compose', '-p', $projectName, '--env-file', $envFile, '-f', $composeFile)

# Copy the files into the container and run psql -f, so PowerShell pipes cannot re-encode the Korean text.
$files = @()
if ($Reset) { $files += @{ Local = $resetFile; Remote = '/tmp/demo-seed-reset.sql' } }
$files += @{ Local = $seedFile; Remote = '/tmp/demo-seed.sql' }
foreach ($f in $files) {
    & docker @compose cp $f.Local "tutipal-db:$($f.Remote)"
    if ($LASTEXITCODE -ne 0) { throw "Could not copy into tutipal-db. Is the local Compose stack running?" }
}

# Use the container's own POSTGRES_USER / POSTGRES_DB, i.e. exactly what Compose resolved.
# tutipal.seed_target=local is the connection setting both SQL files require; without it they stop before any change.
# -1 (single transaction) with demo_seed_one_tx=1 runs every file in ONE transaction, so with -Reset a failing
# reload also undoes the reset and the old demo rooms stay as they were.
# PGOPTIONS is passed with exec -e and no spaces or quotes, because Windows PowerShell drops embedded quotes
# when it calls native programs.
$fileArgs = ($files | ForEach-Object { "-f $($_.Remote)" }) -join ' '
$psql = 'psql -X -1 -v ON_ERROR_STOP=1 -v demo_seed_one_tx=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" ' + $fileArgs
& docker @compose exec -T -e 'PGOPTIONS=-ctutipal.seed_target=local' tutipal-db sh -c $psql
$seedExit = $LASTEXITCODE
& docker @compose exec -T tutipal-db rm -f /tmp/demo-seed.sql /tmp/demo-seed-reset.sql | Out-Null
if ($seedExit -ne 0) { throw "Seeding failed (exit $seedExit). Nothing was changed: the whole run was rolled back. Read the psql message above." }

Write-Host "Done. Log in to the demo accounts with dev login (POST /dev/login?n=1..9)."
