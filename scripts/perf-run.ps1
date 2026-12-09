<#
.SYNOPSIS
Runs frozen D2 checkout pairs or an open-loop k6 scenario.
.DESCRIPTION
Set PERF_USERNAME and PERF_PASSWORD for a shopper fixture. SearchReindex uses
PERF_ADMIN_USERNAME and PERF_ADMIN_PASSWORD. See perf/README.md for fixture setup.
#>
[CmdletBinding()]
param(
  [ValidateSet('Checkout', 'OrderPayment', 'SearchReindex', 'AiSse')]
  [string]$Scenario = 'Checkout',
  [string]$Base = 'http://127.0.0.1:8088',
  [string]$OutDir = 'D:\Temp\Codex\geekmall-upgrade-v2\perf',
  [string]$K6 = 'k6',
  [string]$Prometheus,
  [string]$FixtureId,
  [string]$BaselineBase,
  [string]$BaselineHelper,
  [string]$BaselinePrometheus,
  [string]$BaselineRevision,
  [string]$CandidateBase,
  [string]$CandidateHelper,
  [string]$CandidatePrometheus,
  [string]$CandidateRevision,
  [switch]$DryRun,
  [Alias('h')][switch]$Help
)

$ErrorActionPreference = 'Stop'
if ($Help) {
  Get-Help $PSCommandPath -Full
  return
}
$root = Split-Path -Parent $PSScriptRoot
$names = @{ Checkout = 'checkout'; OrderPayment = 'order-payment'; SearchReindex = 'search-reindex'; AiSse = 'ai-sse' }
$arguments = @('-B', (Join-Path $root 'perf/run.py'), '--scenario', $names[$Scenario], '--base', $Base, '--out-dir', $OutDir, '--k6', $K6)
$optional = [ordered]@{
  'fixture-id' = $FixtureId
  'prometheus' = $Prometheus
  'baseline-base' = $BaselineBase
  'baseline-helper' = $BaselineHelper
  'baseline-prometheus' = $BaselinePrometheus
  'baseline-revision' = $BaselineRevision
  'candidate-base' = $CandidateBase
  'candidate-helper' = $CandidateHelper
  'candidate-prometheus' = $CandidatePrometheus
  'candidate-revision' = $CandidateRevision
}
foreach ($entry in $optional.GetEnumerator()) {
  if ($entry.Value) { $arguments += @("--$($entry.Key)", $entry.Value) }
}
if ($DryRun) { $arguments += '--dry-run' }
& python @arguments
exit $LASTEXITCODE
