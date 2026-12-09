<#
.SYNOPSIS
Starts the Geek Mall Compose stack with Collector, Tempo, Prometheus and Grafana.
.DESCRIPTION
Pass -Validate to check Compose, Collector, rules and rule tests. Pass -Down
to stop telemetry services or -CheckCollectorLoss to restart all instrumented
applications while the Collector is stopped, then restore the Collector.
#>
[CmdletBinding(DefaultParameterSetName = 'Up')]
param(
  [Parameter(ParameterSetName = 'Down')][switch]$Down,
  [Parameter(ParameterSetName = 'Validate')][switch]$Validate,
  [Parameter(ParameterSetName = 'CollectorLoss')][switch]$CheckCollectorLoss,
  [Parameter(ParameterSetName = 'Up')][switch]$NoBuild,
  [string]$ProjectName,
  [string[]]$ExtraCompose = @(),
  [switch]$DryRun,
  [Alias('h')][switch]$Help
)

$ErrorActionPreference = 'Stop'
if ($Help) {
  Get-Help $PSCommandPath -Full
  return
}

$root = Split-Path -Parent $PSScriptRoot
$compose = @('compose', '--project-directory', $root, '-f', (Join-Path $root 'docker-compose.yml'),
  '-f', (Join-Path $root 'docker-compose.observability.yml'))
if ($ProjectName) { $compose += @('--project-name', $ProjectName) }
foreach ($file in $ExtraCompose) {
  $compose += @('-f', [IO.Path]::GetFullPath($file))
}

$telemetry = @('otel-collector', 'tempo', 'prometheus', 'grafana', 'blackbox', 'mysql-exporter')
$apps = @('gateway', 'auth-system', 'merchant-product', 'inventory-fulfillment', 'search-recommend',
  'trade', 'member', 'marketing', 'aftersale', 'service-center', 'settlement', 'ai')

function Invoke-Compose([string[]]$Arguments) {
  if ($DryRun) {
    Write-Host ('docker ' + ((($compose + $Arguments) | ForEach-Object {
      if ($_ -match '\s') { "'$_'" } else { $_ }
    }) -join ' '))
    return
  }
  & docker @compose @Arguments
  if ($LASTEXITCODE -ne 0) { throw "Docker Compose $($Arguments[0]) failed (exit $LASTEXITCODE)" }
}

if ($Down) {
  Invoke-Compose (@('stop') + $telemetry)
} elseif ($Validate) {
  Invoke-Compose @('config', '--quiet')
  Invoke-Compose @('build', 'otel-collector')
  Invoke-Compose @('run', '--rm', '--no-deps', 'otel-collector', 'validate', '--config=/etc/otelcol/config.yml')
  $promtool = @('run', '--rm', '--no-deps', '--entrypoint', '/bin/promtool', 'prometheus')
  Invoke-Compose ($promtool + @('check', 'config', '/etc/prometheus/prometheus.yml'))
  Invoke-Compose ($promtool + @('test', 'rules', '/etc/prometheus/recovery-alerts.test.yml',
    '/etc/prometheus/observability-alerts.test.yml'))
} elseif ($CheckCollectorLoss) {
  Invoke-Compose @('stop', 'otel-collector')
  try {
    Invoke-Compose (@('up', '-d', '--wait', '--wait-timeout', '240', '--no-deps', '--no-build', '--force-recreate') + $apps)
  } finally {
    Invoke-Compose @('up', '-d', '--wait', '--wait-timeout', '120', '--no-build', 'otel-collector')
  }
} else {
  Invoke-Compose @('config', '--quiet')
  $up = @('up', '-d', '--wait', '--wait-timeout', '360')
  $up += if ($NoBuild) { '--no-build' } else { '--build' }
  Invoke-Compose $up
  if (-not $DryRun) { Invoke-Compose @('ps') }
}
