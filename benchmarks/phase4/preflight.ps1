# Read-only Windows 11 inventory. Does not start Docker, WSL, containers, or k6.
param([string]$Images)
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Windows.Forms
[System.Windows.Forms.SystemInformation]::PowerStatus |
    Select-Object PowerLineStatus, BatteryChargeStatus, BatteryLifePercent, BatteryLifeRemaining
Get-CimInstance Win32_Battery | Select-Object BatteryStatus, EstimatedChargeRemaining
Get-CimInstance Win32_Processor | Select-Object Name, NumberOfLogicalProcessors
Get-CimInstance Win32_OperatingSystem |
    Select-Object Caption, Version, TotalVisibleMemorySize, FreePhysicalMemory
powercfg.exe /getactivescheme
powercfg.exe /query SCHEME_CURRENT SUB_SLEEP STANDBYIDLE
powercfg.exe /query SCHEME_CURRENT SUB_SLEEP HIBERNATEIDLE
powercfg.exe /query SCHEME_CURRENT SUB_VIDEO VIDEOIDLE
powercfg.exe /a
Get-PSDrive -PSProvider FileSystem | Select-Object Name, Used, Free
Get-NetTCPConnection -State Listen | Where-Object LocalPort -In 8080,5173,5432,6379 |
    Select-Object LocalAddress, LocalPort, OwningProcess
Get-Command python,java,docker,k6 -ErrorAction SilentlyContinue | Select-Object Name, Source
if (Get-Command python -ErrorAction SilentlyContinue) { python --version }
if (Get-Command java -ErrorAction SilentlyContinue) { java -version }
docker context show
docker info --format 'OS={{.OSType}} server={{.ServerVersion}} CPUs={{.NCPU}} RAMbytes={{.MemTotal}}'
if ($LASTEXITCODE -ne 0) { throw "Docker is unavailable" }
docker compose version
docker system df
docker ps -a --format '{{.Names}} {{.Image}} {{.Ports}} {{.Status}}'
docker volume ls --format '{{.Name}}'
docker network ls --format '{{.Name}}'
if ($Images) {
    $refs = Get-Content -LiteralPath $Images -Raw | ConvertFrom-Json
    foreach ($entry in $refs.PSObject.Properties) {
        if ($entry.Value -notmatch '^[a-z0-9][a-z0-9._/-]*(:[a-z0-9_.-]+|@sha256:[a-f0-9]{64})$') {
            throw "Invalid image reference"
        }
        Write-Output $entry.Name
        docker image inspect --format '{{.Id}} {{.Os}}/{{.Architecture}}' $entry.Value
        if ($LASTEXITCODE -ne 0) { throw "Required local image unavailable" }
    }
}
Write-Output "Check Docker Desktop disk image usage and limit separately. Docker system df lists consumption."
