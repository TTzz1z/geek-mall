<#
.SYNOPSIS
  Read-only MySQL consistency checks for Geek Mall (no cross-DB FKs).
.DESCRIPTION
  Resolves repo root from $PSScriptRoot, loads DB credentials from env or repo .env
  without echoing secrets, supports targeting either Docker Compose mysql or an
  isolated MySQL container (-MysqlContainer), fails explicitly on any SQL/connection
  error, and checks cross-table invariants across trade, inventory, member, and settlement.
#>
param(
  [string]$ComposeFile,
  [string]$MysqlContainer,
  [string]$MysqlService = 'mysql',
  [string]$MysqlUser,
  [string]$MysqlPassword,
  [string]$DbPrefix = 'geek_'
)

$ErrorActionPreference = 'Stop'

if ($DbPrefix -notmatch '^[A-Za-z0-9_]*$') {
  throw "Invalid DbPrefix '$DbPrefix': only alphanumeric and underscore characters are allowed."
}

$RepoRoot = Split-Path -Parent $PSScriptRoot
if (-not $ComposeFile) {
  $ComposeFile = Join-Path $RepoRoot 'docker-compose.yml'
}

function Read-DotEnvValue([string]$envPath, [string]$key) {
  if (-not (Test-Path $envPath)) { return $null }
  foreach ($line in Get-Content -Path $envPath) {
    if ($line -match '^\s*#' -or $line -match '^\s*$') { continue }
    if ($line -match "^\s*$([regex]::Escape($key))\s*=\s*(.*)$") {
      $val = $Matches[1].Trim()
      if (($val.StartsWith('"') -and $val.EndsWith('"')) -or ($val.StartsWith("'") -and $val.EndsWith("'"))) {
        if ($val.Length -ge 2) { $val = $val.Substring(1, $val.Length - 2) }
      }
      return $val
    }
  }
  return $null
}

$dotEnvPath = Join-Path $RepoRoot '.env'
$resolvedUser = if ($MysqlUser) {
  $MysqlUser
} elseif ($env:MYSQL_AUDIT_USER) {
  $env:MYSQL_AUDIT_USER
} else {
  $auditU = Read-DotEnvValue $dotEnvPath 'MYSQL_AUDIT_USER'
  if ($auditU) {
    $auditU
  } elseif ($env:MYSQL_USER) {
    $env:MYSQL_USER
  } else {
    $v = Read-DotEnvValue $dotEnvPath 'MYSQL_USER'
    if ($v) { $v } else { 'geek' }
  }
}

$resolvedPassword = if ($MysqlPassword) {
  $MysqlPassword
} elseif ($env:MYSQL_AUDIT_PASSWORD) {
  $env:MYSQL_AUDIT_PASSWORD
} else {
  $auditP = Read-DotEnvValue $dotEnvPath 'MYSQL_AUDIT_PASSWORD'
  if ($auditP) {
    $auditP
  } elseif ($env:MYSQL_PASSWORD) {
    $env:MYSQL_PASSWORD
  } else {
    $v = Read-DotEnvValue $dotEnvPath 'MYSQL_PASSWORD'
    if ($v) { $v } else { 'geek_local_password' }
  }
}

$results = @()
function Record-Check([string]$name, [bool]$ok, [string]$detail) {
  $script:results += [pscustomobject]@{ item = $name; pass = $ok; detail = $detail }
  Write-Host ("[{0}] {1} :: {2}" -f ($(if ($ok) { 'PASS' } else { 'FAIL' })), $name, $detail)
}

function Invoke-MysqlScalar([string]$db, [string]$query) {
  $prev = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    if ($MysqlContainer) {
      $raw = & docker exec -i -e "MYSQL_PWD=$resolvedPassword" $MysqlContainer mysql "-u$resolvedUser" -N -B -e $query $db 2>&1
    } else {
      if (-not (Test-Path $ComposeFile)) {
        throw "Compose file not found: $ComposeFile"
      }
      $raw = & docker compose -f $ComposeFile exec -T -e "MYSQL_PWD=$resolvedPassword" $MysqlService mysql "-u$resolvedUser" -N -B -e $query $db 2>&1
    }
    $exitCode = $LASTEXITCODE
  } finally {
    $ErrorActionPreference = $prev
  }

  $lines = @(
    $raw |
      ForEach-Object { [string]$_ } |
      Where-Object { $_ -notmatch 'Using a password on the command line' -and $_.Trim() -ne '' }
  )

  if ($exitCode -ne 0) {
    $detail = ($lines -join ' | ')
    if ($resolvedPassword) { $detail = $detail.Replace($resolvedPassword, '***') }
    if ($detail.Length -gt 240) { $detail = $detail.Substring(0, 240) + '...' }
    throw "mysql failed (exitCode=$exitCode db=$db): $detail"
  }

  if ($lines.Count -eq 0) {
    throw "mysql returned empty output (db=$db)"
  }

  $val = $lines[-1].Trim()
  $parsed = 0L
  if (-not [int64]::TryParse($val, [ref]$parsed)) {
    throw "mysql returned non-integer scalar '$val' (db=$db)"
  }
  return $parsed
}

function Run-Check([string]$name, [string]$db, [string]$query, [scriptblock]$predicate, [string]$expectedDesc) {
  try {
    $val = Invoke-MysqlScalar $db $query
    $ok = [bool](& $predicate $val)
    Record-Check $name $ok ("value=$val $expectedDesc")
  } catch {
    Record-Check $name $false ("error=$($_.Exception.Message)")
  }
}

$dbSystem = "${DbPrefix}system"
$dbMerchantProduct = "${DbPrefix}merchant_product"
$dbTrade = "${DbPrefix}trade"
$dbMember = "${DbPrefix}member"
$dbInventory = "${DbPrefix}inventory"
$dbSearch = "${DbPrefix}search"
$dbMarketing = "${DbPrefix}marketing"
$dbSettlement = "${DbPrefix}settlement"

Run-Check 'authoritative_trade_order_tables_exist' $dbTrade `
  "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$dbTrade' AND table_name IN ('trade_order','trade_sub_order','trade_order_item');" `
  { param($v) $v -eq 3 } 'expected=3'

Run-Check 'legacy_merchant_order_table_removed' $dbSystem `
  "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$dbSystem' AND table_name='demo_merchant_order';" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'e2e_tester_seeded' $dbSystem `
  "SELECT COUNT(*) FROM sys_user WHERE id=7 AND username='e2e_tester';" `
  { param($v) $v -eq 1 } 'expected=1'

Run-Check 'unexpected_orphan_member_profiles' $dbMember `
  "SELECT COUNT(*) FROM member_profile mp LEFT JOIN $dbSystem.sys_user su ON su.id = mp.user_id WHERE su.id IS NULL AND mp.user_id NOT IN (1001,1002);" `
  { param($v) $v -eq 0 } 'expected=0 (legacy seed ids 1001,1002 excluded)'

Run-Check 'fulfillment_merchant_ownership_mismatch' $dbInventory `
  "SELECT COUNT(*) FROM inventory_fulfillment f JOIN inventory_fulfillment_item fi ON fi.fulfillment_id = f.id JOIN $dbTrade.trade_order_item oi ON oi.id = fi.order_item_id JOIN $dbTrade.trade_sub_order so ON so.id = oi.sub_order_id WHERE f.merchant_id <> so.merchant_id;" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'stock_non_negative_and_not_overlocked' $dbInventory `
  "SELECT COUNT(*) FROM inventory_sku_stock WHERE physical_qty < 0 OR locked_qty < 0 OR in_transit_qty < 0 OR defective_qty < 0 OR locked_qty > physical_qty;" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'refund_not_exceed_item_payable' $dbTrade `
  "SELECT COUNT(*) FROM (SELECT oi.id, oi.payable_amount, COALESCE(SUM(r.amount), 0) AS refunded FROM trade_order_item oi LEFT JOIN trade_refund r ON r.order_item_id = oi.id AND r.status IN ('PROCESSING','SUCCESS') GROUP BY oi.id, oi.payable_amount HAVING refunded > oi.payable_amount) t;" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'refund_qty_not_exceed_item_qty' $dbTrade `
  "SELECT COUNT(*) FROM (SELECT oi.id, oi.quantity, COALESCE(SUM(r.quantity), 0) AS refunded_qty FROM trade_order_item oi LEFT JOIN trade_refund r ON r.order_item_id = oi.id AND r.status IN ('PROCESSING','SUCCESS') GROUP BY oi.id, oi.quantity HAVING refunded_qty > oi.quantity) t;" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'analytics_metric_daily_non_empty' $dbSettlement `
  "SELECT COUNT(*) FROM analytics_metric_daily;" `
  { param($v) $v -gt 0 } 'expected>0'

Run-Check 'analytics_metric_daily_valid_rows' $dbSettlement `
  "SELECT COUNT(*) FROM analytics_metric_daily WHERE metric_date IS NULL OR metric_code IS NULL OR TRIM(metric_code)='' OR dimension IS NULL OR TRIM(dimension)='' OR metric_value < 0;" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'duplicate_outbox_events' $dbTrade `
  "SELECT (SELECT COUNT(*) FROM (SELECT event_id FROM $dbMerchantProduct.event_outbox GROUP BY event_id HAVING COUNT(*) > 1) mp) + (SELECT COUNT(*) FROM (SELECT event_id FROM $dbInventory.event_outbox GROUP BY event_id HAVING COUNT(*) > 1) inv) + (SELECT COUNT(*) FROM (SELECT event_id FROM $dbTrade.event_outbox GROUP BY event_id HAVING COUNT(*) > 1) tr) + (SELECT COUNT(*) FROM (SELECT event_id FROM $dbMarketing.marketing_event_outbox GROUP BY event_id HAVING COUNT(*) > 1) mk);" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'duplicate_consumed_events' $dbTrade `
  "SELECT (SELECT COUNT(*) FROM (SELECT consumer_group, event_id FROM $dbInventory.event_consume_log GROUP BY consumer_group, event_id HAVING COUNT(*) > 1) inv) + (SELECT COUNT(*) FROM (SELECT consumer_group, event_id FROM $dbSearch.event_consume_log GROUP BY consumer_group, event_id HAVING COUNT(*) > 1) srch) + (SELECT COUNT(*) FROM (SELECT consumer_group, event_id FROM $dbTrade.trade_event_consume_log GROUP BY consumer_group, event_id HAVING COUNT(*) > 1) tr) + (SELECT COUNT(*) FROM (SELECT consumer_group, event_id FROM $dbMarketing.marketing_event_consume_log GROUP BY consumer_group, event_id HAVING COUNT(*) > 1) mk);" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'orphan_trade_sub_orders' $dbTrade `
  "SELECT COUNT(*) FROM trade_sub_order so LEFT JOIN trade_order o ON o.id = so.order_id WHERE o.id IS NULL;" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'orphan_trade_order_items' $dbTrade `
  "SELECT COUNT(*) FROM trade_order_item oi LEFT JOIN trade_order o ON o.id = oi.order_id LEFT JOIN trade_sub_order so ON so.id = oi.sub_order_id WHERE o.id IS NULL OR so.id IS NULL OR so.order_id <> oi.order_id;" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'stock_conservation_physical_ge_locked_plus_defective' $dbInventory `
  "SELECT COUNT(*) FROM inventory_sku_stock WHERE physical_qty < locked_qty + defective_qty;" `
  { param($v) $v -eq 0 } 'expected=0'

Run-Check 'stock_reservation_consistency' $dbInventory `
  "SELECT (SELECT COUNT(*) FROM inventory_stock_reservation WHERE status = 'RESERVED' AND quantity <= 0) + (SELECT COUNT(*) FROM (SELECT r.merchant_id, r.warehouse_id, r.sku_id, SUM(r.quantity) AS reserved_qty, s.id AS stock_id, COALESCE(s.locked_qty, -1) AS locked_qty FROM inventory_stock_reservation r LEFT JOIN inventory_sku_stock s ON s.merchant_id = r.merchant_id AND s.warehouse_id = r.warehouse_id AND s.sku_id = r.sku_id WHERE r.status = 'RESERVED' GROUP BY r.merchant_id, r.warehouse_id, r.sku_id, s.id, s.locked_qty HAVING stock_id IS NULL OR reserved_qty > locked_qty) mismatch);" `
  { param($v) $v -eq 0 } 'expected=0'

$passCount = @($results | Where-Object { $_.pass }).Count
$failCount = @($results | Where-Object { -not $_.pass }).Count
Write-Host ("SUMMARY pass={0} fail={1} total={2}" -f $passCount, $failCount, $results.Count)
if ($results.Count -eq 0 -or $failCount -gt 0) { exit 1 }
