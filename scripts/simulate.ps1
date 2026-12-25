<#
.SYNOPSIS
    Tomato Live simulator launcher for Windows PowerShell.

.DESCRIPTION
    Drives 200 orders and 100 moving riders through the public Tomato Live HTTP API.
    Any extra arguments are forwarded to scripts/simulate.py.

.EXAMPLE
    .\scripts\simulate.ps1
    .\scripts\simulate.ps1 --base-url http://localhost:8080 --orders 200 --riders 100
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$SimulatorArgs
)

$ErrorActionPreference = 'Stop'
$script = Join-Path $PSScriptRoot 'simulate.py'

$python = Get-Command python -ErrorAction SilentlyContinue
if (-not $python) {
    $python = Get-Command py -ErrorAction SilentlyContinue
}
if (-not $python) {
    Write-Error '[sim] Python 3 is required but was not found on PATH'
    exit 127
}

if ($python.Name -eq 'py') {
    & $python.Source -3 $script @SimulatorArgs
} else {
    & $python.Source $script @SimulatorArgs
}
exit $LASTEXITCODE
