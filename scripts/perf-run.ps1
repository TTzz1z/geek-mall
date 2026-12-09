# 性能冒烟：测量商城代理健康、网关鉴权、搜索与 AI 消息延迟；若本机有 jmeter 则额外跑 JMX
param(
  [string]$Base,
  [string]$OutDir,
  [string]$Username = $(if ($env:E2E_USERNAME) { $env:E2E_USERNAME } else { 'shopper' }),
  [string]$Password = $(if ($env:E2E_PASSWORD) { $env:E2E_PASSWORD } else { 'Geek@123' })
)

$ErrorActionPreference = 'Stop'
$RepoRoot = Split-Path -Parent $PSScriptRoot
if (-not $Base) {
  $Base = if ($env:E2E_BASE_URL) { $env:E2E_BASE_URL.TrimEnd('/') } else { 'http://127.0.0.1:8088' }
} else {
  $Base = $Base.TrimEnd('/')
}
if (-not $OutDir) {
  $OutDir = Join-Path $RepoRoot 'perf\reports'
}
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$report = Join-Path $OutDir "perf-$stamp.json"

function Get-Percentile([double[]]$sorted, [double]$p) {
  if (-not $sorted -or $sorted.Count -eq 0) { return -1 }
  $idx = [Math]::Min($sorted.Count - 1, [Math]::Max(0, [int][Math]::Ceiling($sorted.Count * $p) - 1))
  return [int]$sorted[$idx]
}

function Measure-Endpoint(
  [string]$name,
  [string]$url,
  [hashtable]$headers,
  [int]$n,
  [string]$expectedContentType = '',
  [string]$expectedBodyExact = ''
) {
  $samples = @()
  for ($i = 0; $i -lt $n; $i++) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    try {
      $r = Invoke-WebRequest -Uri $url -Headers $headers -TimeoutSec 30 -UseBasicParsing
      $sw.Stop()
      $ok = ($r.StatusCode -ge 200 -and $r.StatusCode -lt 400)
      if ($ok -and $expectedContentType) {
        $ct = [string]$r.Headers['Content-Type']
        if ($ct -notmatch [regex]::Escape($expectedContentType)) { $ok = $false }
      }
      if ($ok -and $expectedBodyExact) {
        $bodyText = if ($r.Content -is [byte[]]) { [Text.Encoding]::UTF8.GetString($r.Content) } else { [string]$r.Content }
        if ($bodyText.Trim() -ne $expectedBodyExact) { $ok = $false }
      }
      $samples += [pscustomobject]@{ ms = $sw.ElapsedMilliseconds; code = [int]$r.StatusCode; ok = $ok }
    } catch {
      $sw.Stop()
      $samples += [pscustomobject]@{ ms = $sw.ElapsedMilliseconds; code = 0; ok = $false }
    }
  }
  $okSamples = @($samples | Where-Object ok)
  $sorted = @($okSamples | Sort-Object ms | ForEach-Object { [double]$_.ms })
  $err = $samples.Count - $okSamples.Count
  return [pscustomobject]@{
    name = $name
    url = $url
    n = $n
    success = $okSamples.Count
    errors = $err
    minMs = if ($sorted.Count) { [int]$sorted[0] } else { -1 }
    avgMs = if ($okSamples.Count) { [int](($okSamples | Measure-Object ms -Average).Average) } else { -1 }
    p50Ms = Get-Percentile $sorted 0.50
    p95Ms = Get-Percentile $sorted 0.95
    maxMs = if ($sorted.Count) { [int]$sorted[-1] } else { -1 }
  }
}

$loginBody = @{ username = $Username; password = $Password } | ConvertTo-Json -Compress
$login = Invoke-RestMethod -Method POST -Uri "$Base/api/v1/auth/login/password" -ContentType 'application/json' -Body $loginBody
$token = [string]$login.data.accessToken
if (-not $token) { throw "Login failed at $Base/api/v1/auth/login/password" }
$headers = @{ Authorization = "Bearer $token"; 'X-Client-Type' = 'WEB' }

$rows = @(
  (Measure-Endpoint 'health_nginx' "$Base/healthz" @{} 20 '' 'ok'),
  (Measure-Endpoint 'health_gateway_session' "$Base/api/v1/auth/session" $headers 20 'application/json'),
  (Measure-Endpoint 'search' "$Base/api/v1/search/products?keyword=Air&page=1&pageSize=10" $headers 20 'application/json')
)

# AI 首包（同步消息近似；记录是否为远端 LLM 或降级响应）
$conv = Invoke-RestMethod -Method POST -Uri "$Base/api/v1/ai/conversations" -Headers $headers -ContentType 'application/json' -Body '{"scene":"GUIDE"}'
$aiUrl = "$Base/api/v1/ai/conversations/$($conv.data.conversationNo)/messages"
$aiSamples = @()
$lastPlannerMode = ''
$lastDegraded = $null
for ($i = 0; $i -lt 5; $i++) {
  $sw = [System.Diagnostics.Stopwatch]::StartNew()
  try {
    $resp = Invoke-RestMethod -Method POST -Uri $aiUrl -Headers $headers -ContentType 'application/json' -Body '{"message":"hello","scene":"GUIDE"}' -TimeoutSec 30
    $sw.Stop()
    $aiSamples += [double]$sw.ElapsedMilliseconds
    if ($resp.data) {
      $lastPlannerMode = [string]$resp.data.plannerMode
      $lastDegraded = $resp.data.degraded
    }
  } catch {
    $sw.Stop()
    $aiSamples += -1
  }
}
$aiOk = @($aiSamples | Where-Object { $_ -ge 0 } | Sort-Object)
$rows += [pscustomobject]@{
  name = 'ai_message'
  url = $aiUrl
  n = 5
  success = $aiOk.Count
  errors = (5 - $aiOk.Count)
  minMs = if ($aiOk.Count) { [int]$aiOk[0] } else { -1 }
  avgMs = if ($aiOk.Count) { [int](($aiOk | Measure-Object -Average).Average) } else { -1 }
  p50Ms = Get-Percentile $aiOk 0.50
  p95Ms = Get-Percentile $aiOk 0.95
  maxMs = if ($aiOk.Count) { [int]$aiOk[-1] } else { -1 }
  plannerMode = $lastPlannerMode
  degraded = $lastDegraded
}

$targets = @{
  health_nginx = 500
  health_gateway_session = 500
  search = 800
  ai_message = 3000
}
$fail = 0
foreach ($r in $rows) {
  $limit = $targets[$r.name]
  $ok = ($r.errors -eq 0 -and $r.p95Ms -ge 0 -and $r.p95Ms -le $limit)
  if (-not $ok) { $fail++ }
  Write-Host ("[{0}] {1} p50={2}ms p95={3}ms avg={4}ms limit={5}ms errors={6}" -f ($(if ($ok) { 'PASS' } else { 'FAIL' })), $r.name, $r.p50Ms, $r.p95Ms, $r.avgMs, $limit, $r.errors)
}

$jmeter = Get-Command jmeter -ErrorAction SilentlyContinue
$jmeterNote = 'jmeter not installed; used PowerShell sampler'
if ($jmeter) {
  $jmx = Join-Path $RepoRoot 'perf\jmeter\geek-mall-smoke.jmx'
  $jtl = Join-Path $OutDir "jmeter-$stamp.jtl"
  & jmeter -n -t $jmx -l $jtl -JBASE_URL=$Base | Out-Host
  $jmeterNote = "jmeter ran -> $jtl"
}

$payload = [ordered]@{
  generatedAt = (Get-Date).ToString('o')
  baseUrl = $Base
  hardware = "$env:COMPUTERNAME / $([Environment]::ProcessorCount) CPU"
  rows = $rows
  targets = $targets
  jmeter = $jmeterNote
  fail = $fail
}
$payload | ConvertTo-Json -Depth 6 | Set-Content -Path $report -Encoding UTF8
Write-Host "REPORT $report"
Write-Host "SUMMARY fail=$fail"
if ($fail -gt 0) { exit 1 }
