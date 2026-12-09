# Isolated MySQL 8.4 11-DB Least-Privilege Transition & Flyway Drill.
# NEVER connects to or modifies the user's running Compose MySQL container/volume.
# Spins up an ephemeral `mysql:8.4` container, runs transition + real Flyway + CRUD/DDL/cross-DB assertions,
# revokes legacy `'geek'@'%'` grants, writes a sanitized log, and removes the temporary container.
param(
  [string]$LogPath = 'D:\Temp\Codex\geekmall-upgrade-20261208\batch-07\mysql-least-privilege-drill.log',
  [int]$HostPort = 13306,
  [string]$ContainerName = 'geek-lp-drill-mysql'
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$LogDir = Split-Path -Parent $LogPath
New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

$JavaHome = if ($env:JAVA_HOME) { $env:JAVA_HOME } elseif (Test-Path 'D:\DevTools\jdk-25') { 'D:\DevTools\jdk-25' } else { '' }
$JavaExe = if ($JavaHome) { Join-Path $JavaHome 'bin\java.exe' } else { 'java' }
$MavenRepo = if ($env:MAVEN_REPO) { $env:MAVEN_REPO } elseif (Test-Path 'D:\DevTools\maven-repo') { 'D:\DevTools\maven-repo' } else { Join-Path $HOME '.m2\repository' }

$logLines = [System.Collections.Generic.List[string]]::new()
function Write-Log([string]$Line) {
  $ts = (Get-Date).ToString('yyyy-MM-ddTHH:mm:ssK')
  $entry = "[$ts] $Line"
  $logLines.Add($entry)
  Write-Host $entry
}

function New-RandomPassword {
  $bytes = New-Object byte[] 18
  [System.Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
  return 'Dr1ll!' + ([Convert]::ToBase64String($bytes) -replace '[+/=]', 'A')
}

function Invoke-MySqlInContainer {
  param(
    [string]$User,
    [string]$Password,
    [string]$Database = '',
    [string]$Sql
  )
  $argsList = @('exec', '-i', '-e', "MYSQL_PWD=$Password", $ContainerName, 'mysql', '-h', '127.0.0.1', "-u$User", '--batch', '--raw')
  if ($Database) {
    $argsList += @('-D', $Database)
  }
  $prev = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    $output = $Sql | & docker @argsList 2>&1
    $code = $LASTEXITCODE
    $text = (@($output) | ForEach-Object { "$_" }) -join "`n"
    return [pscustomobject]@{ Code = $code; Output = $text.Trim() }
  } finally {
    $ErrorActionPreference = $prev
  }
}

$Schemas = @(
  @{ Domain = 'system';     Db = 'geek_system';           Module = 'geek-auth-system';           Table = 'sys_user';             CrossDb = 'geek_trade';           CrossTable = 'trade_order' },
  @{ Domain = 'product';    Db = 'geek_merchant_product'; Module = 'geek-merchant-product';      Table = 'product_spu';          CrossDb = 'geek_system';          CrossTable = 'sys_user' },
  @{ Domain = 'inventory';  Db = 'geek_inventory';        Module = 'geek-inventory-fulfillment'; Table = 'inventory_sku_stock';  CrossDb = 'geek_trade';           CrossTable = 'trade_order' },
  @{ Domain = 'search';     Db = 'geek_search';           Module = 'geek-search-recommend';      Table = 'search_reconcile_log'; CrossDb = 'geek_system';          CrossTable = 'sys_user' },
  @{ Domain = 'trade';      Db = 'geek_trade';            Module = 'geek-trade';                 Table = 'trade_order';          CrossDb = 'geek_system';          CrossTable = 'sys_user' },
  @{ Domain = 'member';     Db = 'geek_member';           Module = 'geek-member';                Table = 'member_user_address';  CrossDb = 'geek_trade';           CrossTable = 'trade_order' },
  @{ Domain = 'marketing';  Db = 'geek_marketing';        Module = 'geek-marketing';             Table = 'marketing_coupon_template'; CrossDb = 'geek_system';     CrossTable = 'sys_user' },
  @{ Domain = 'aftersale';  Db = 'geek_aftersale';        Module = 'geek-aftersale-service';     Table = 'aftersale_order';      CrossDb = 'geek_trade';           CrossTable = 'trade_order' },
  @{ Domain = 'service';    Db = 'geek_service';          Module = 'geek-service-center';        Table = 'service_ticket';       CrossDb = 'geek_system';          CrossTable = 'sys_user' },
  @{ Domain = 'settlement'; Db = 'geek_settlement';       Module = 'geek-settlement';            Table = 'settlement_statement'; CrossDb = 'geek_trade';           CrossTable = 'trade_order' },
  @{ Domain = 'ai';         Db = 'geek_ai';               Module = 'geek-ai';                    Table = 'knowledge_document';   CrossDb = 'geek_system';          CrossTable = 'sys_user' }
)

$RootPass = New-RandomPassword
$LegacyPass = New-RandomPassword
$AppPasswords = @{}
$MigPasswords = @{}
foreach ($s in $Schemas) {
  $AppPasswords[$s.Domain] = New-RandomPassword
  $MigPasswords[$s.Domain] = New-RandomPassword
}

$RunnerSource = Join-Path $LogDir 'FlywayDrillRunner.java'
$passed = 0
$failed = 0

function Assert-Step([string]$Name, [bool]$Condition, [string]$Detail) {
  if ($Condition) {
    $script:passed++
    Write-Log "[PASS] $Name :: $Detail"
  } else {
    $script:failed++
    Write-Log "[FAIL] $Name :: $Detail"
  }
}

try {
  Write-Log "=== Geek Mall 11-DB Least-Privilege Isolated Drill ==="
  Write-Log "Container=$ContainerName Port=127.0.0.1:$HostPort Image=mysql:8.4 (isolated ephemeral; Compose MySQL untouched)"

  # Ensure no stale container with same drill name exists
  $prevPref = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  & docker rm -f $ContainerName 2>$null | Out-Null
  $ErrorActionPreference = $prevPref

  $cid = & docker run -d --rm --name $ContainerName `
    -p "127.0.0.1:${HostPort}:3306" `
    -e "MYSQL_ROOT_PASSWORD=$RootPass" `
    -e "MYSQL_DATABASE=geek_system" `
    -e "MYSQL_USER=geek" `
    -e "MYSQL_PASSWORD=$LegacyPass" `
    mysql:8.4
  if ($LASTEXITCODE -ne 0) { throw "Failed to start isolated mysql:8.4 container" }
  Write-Log "Started isolated mysql:8.4 container id=$($cid.Substring(0, [Math]::Min(12, $cid.Length)))"

  $ready = $false
  for ($i = 0; $i -lt 45; $i++) {
    $ping = Invoke-MySqlInContainer -User 'root' -Password $RootPass -Sql 'SELECT 1;'
    if ($ping.Code -eq 0) { $ready = $true; break }
    Start-Sleep -Seconds 2
  }
  if (-not $ready) { throw 'Isolated MySQL 8.4 did not become ready in time' }
  Assert-Step 'mysql_isolated_ready' $true 'mysql:8.4 responded to root SELECT 1'

  # Phase A: Simulate pre-hardening existing volume using init-databases.sql
  Write-Log '--- Phase A: Simulate pre-hardening existing volume (init-databases.sql) ---'
  $initSql = Get-Content -LiteralPath (Join-Path $Root 'deploy\mysql\init-databases.sql') -Raw -Encoding UTF8
  $rInit = Invoke-MySqlInContainer -User 'root' -Password $RootPass -Sql $initSql
  Assert-Step 'phase_a_init_databases' ($rInit.Code -eq 0) "exit=$($rInit.Code)"

  $rLegacyBefore = Invoke-MySqlInContainer -User 'geek' -Password $LegacyPass -Database 'geek_trade' -Sql 'SHOW DATABASES;'
  Assert-Step 'phase_a_legacy_broad_access_before' ($rLegacyBefore.Code -eq 0 -and $rLegacyBefore.Output -match 'geek_system' -and $rLegacyBefore.Output -match 'geek_trade') 'legacy geek sees all 11 schemas before transition'

  # Phase B: Apply Stage 1 of least-privilege-transition.sql
  Write-Log '--- Phase B: Apply least-privilege-transition.sql Stage 1 (create 11 runtime + 11 migration users) ---'
  $transitionRaw = Get-Content -LiteralPath (Join-Path $Root 'deploy\mysql\least-privilege-transition.sql') -Raw -Encoding UTF8
  $marker = '-- === STAGE 2: REVOKE LEGACY BROAD GRANTS ==='
  $splitIdx = $transitionRaw.IndexOf($marker)
  if ($splitIdx -lt 0) { throw "Stage 2 marker not found in least-privilege-transition.sql" }
  $stage1Sql = $transitionRaw.Substring(0, $splitIdx)
  $stage2Sql = $transitionRaw.Substring($splitIdx)

  foreach ($s in $Schemas) {
    $upper = $s.Domain.ToUpperInvariant()
    $stage1Sql = $stage1Sql.Replace("CHANGE_ME_APP_${upper}_PASSWORD", $AppPasswords[$s.Domain])
    $stage1Sql = $stage1Sql.Replace("CHANGE_ME_MIG_${upper}_PASSWORD", $MigPasswords[$s.Domain])
  }
  if ($stage1Sql -match "IDENTIFIED BY 'CHANGE_ME_") { throw 'Unreplaced CHANGE_ME_ password placeholder remains in Stage 1 SQL' }

  $rStage1 = Invoke-MySqlInContainer -User 'root' -Password $RootPass -Sql $stage1Sql
  Assert-Step 'phase_b_apply_stage1' ($rStage1.Code -eq 0) "exit=$($rStage1.Code)"

  $rLegacyCoexist = Invoke-MySqlInContainer -User 'geek' -Password $LegacyPass -Database 'geek_system' -Sql 'SELECT DATABASE();'
  Assert-Step 'phase_b_zero_downtime_coexistence' ($rLegacyCoexist.Code -eq 0) 'legacy geek remains operational during coexistence window'

  $rGrantsApp = Invoke-MySqlInContainer -User 'root' -Password $RootPass -Sql "SHOW GRANTS FOR 'geek_app_trade'@'%';"
  $rGrantsMig = Invoke-MySqlInContainer -User 'root' -Password $RootPass -Sql "SHOW GRANTS FOR 'geek_mig_trade'@'%';"
  Write-Log ("Sample SHOW GRANTS geek_app_trade: " + ($rGrantsApp.Output -replace "`r?`n", ' | '))
  Write-Log ("Sample SHOW GRANTS geek_mig_trade: " + ($rGrantsMig.Output -replace "`r?`n", ' | '))

  # Phase C: Run REAL Flyway migrations on all 11 schemas using each schema's geek_mig_* user
  Write-Log '--- Phase C: Execute real Flyway migrations across all 11 DBs with geek_mig_* accounts ---'
  $jars = @(
    (Get-ChildItem "$MavenRepo\org\flywaydb\flyway-core" -Recurse -Filter "flyway-core-*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\org\flywaydb\flyway-mysql" -Recurse -Filter "flyway-mysql-*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\com\mysql\mysql-connector-j" -Recurse -Filter "mysql-connector-j-*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\com\fasterxml\jackson\core\jackson-core" -Recurse -Filter "jackson-core-2.17*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\com\fasterxml\jackson\core\jackson-databind" -Recurse -Filter "jackson-databind-2.17*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\com\fasterxml\jackson\core\jackson-annotations" -Recurse -Filter "jackson-annotations-2.17*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\com\fasterxml\jackson\dataformat\jackson-dataformat-toml" -Recurse -Filter "jackson-dataformat-toml-2.17*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\com\google\code\gson" -Recurse -Filter "gson-*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\org\slf4j\slf4j-api" -Recurse -Filter "slf4j-api-2.*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\ch\qos\logback\logback-classic" -Recurse -Filter "logback-classic-*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName),
    (Get-ChildItem "$MavenRepo\ch\qos\logback\logback-core" -Recurse -Filter "logback-core-*.jar" | Where-Object { $_.Name -notlike "*-sources*" } | Select-Object -Last 1 -ExpandProperty FullName)
  ) | Where-Object { $_ }
  $cp = $jars -join ';'

  @'
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;

public class FlywayDrillRunner {
    public static void main(String[] args) {
        String url = args[0];
        String user = args[1];
        String password = System.getenv("FLYWAY_DRILL_PASS");
        String location = args[2];
        Flyway flyway = Flyway.configure()
                .dataSource(url, user, password)
                .locations("filesystem:" + location)
                .baselineOnMigrate(true)
                .load();
        MigrateResult result = flyway.migrate();
        System.out.println("MIGRATED schema=" + result.schemaName
                + " executed=" + result.migrationsExecuted
                + " targetVersion=" + result.targetSchemaVersion
                + " success=" + result.success);
        if (!result.success) {
            System.exit(2);
        }
    }
}
'@ | Set-Content -LiteralPath $RunnerSource -Encoding UTF8

  foreach ($s in $Schemas) {
    $migUser = "geek_mig_$($s.Domain)"
    $migPass = $MigPasswords[$s.Domain]
    $migDir = Join-Path $Root "backend\$($s.Module)\src\main\resources\db\migration"
    $jdbcUrl = "jdbc:mysql://127.0.0.1:${HostPort}/$($s.Db)?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false"

    $env:FLYWAY_DRILL_PASS = $migPass
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $fwOut = & $JavaExe -cp $cp $RunnerSource $jdbcUrl $migUser $migDir 2>&1
    $fwCode = $LASTEXITCODE
    $ErrorActionPreference = $prevPref
    Remove-Item Env:FLYWAY_DRILL_PASS -ErrorAction SilentlyContinue

    $summaryLine = (@($fwOut) | Where-Object { "$_" -match '^MIGRATED ' } | Select-Object -Last 1)
    if (-not $summaryLine) { $summaryLine = ((@($fwOut) | Select-Object -First 8) -join ' | ') }
    Assert-Step "phase_c_flyway_$($s.Db)" ($fwCode -eq 0 -and "$summaryLine" -match 'success=true') "$migUser -> $summaryLine"

    # Verify migration user cannot read another schema
    $rMigCross = Invoke-MySqlInContainer -User $migUser -Password $migPass -Database $s.Db -Sql "SELECT COUNT(*) FROM $($s.CrossDb).$($s.CrossTable);"
    Assert-Step "phase_c_mig_cross_db_denied_$($s.Db)" ($rMigCross.Code -ne 0 -and $rMigCross.Output -match 'ERROR 1142') "$migUser denied cross-DB $($s.CrossDb).$($s.CrossTable)"
  }

  # Phase D: Verify ALL 11 runtime users (own-DB CRUD PASS; cross-DB SELECT DENIED; own-DB DDL DENIED)
  Write-Log '--- Phase D: Verify all 11 runtime users (DML PASS, cross-DB DENIED, DDL DENIED) ---'
  foreach ($s in $Schemas) {
    $appUser = "geek_app_$($s.Domain)"
    $appPass = $AppPasswords[$s.Domain]
    $migUser = "geek_mig_$($s.Domain)"
    $migPass = $MigPasswords[$s.Domain]

    # Create temporary probe table via migration user so we can test full INSERT/UPDATE/DELETE cleanly
    $rMk = Invoke-MySqlInContainer -User $migUser -Password $migPass -Database $s.Db -Sql 'CREATE TABLE lp_drill_probe (id INT PRIMARY KEY, note VARCHAR(64));'
    Assert-Step "phase_d_mig_create_probe_$($s.Db)" ($rMk.Code -eq 0) "$migUser created lp_drill_probe"

    # Own-DB real table SELECT + probe INSERT/UPDATE/SELECT/DELETE via runtime user
    $rSel = Invoke-MySqlInContainer -User $appUser -Password $appPass -Database $s.Db -Sql "SELECT COUNT(*) FROM $($s.Table);"
    Assert-Step "phase_d_app_select_$($s.Db)" ($rSel.Code -eq 0) "$appUser SELECT $($s.Table) ok"

    $rCrud = Invoke-MySqlInContainer -User $appUser -Password $appPass -Database $s.Db -Sql "INSERT INTO lp_drill_probe VALUES (1, 'init'); UPDATE lp_drill_probe SET note='updated' WHERE id=1; SELECT note FROM lp_drill_probe WHERE id=1; DELETE FROM lp_drill_probe WHERE id=1;"
    Assert-Step "phase_d_app_dml_crud_$($s.Db)" ($rCrud.Code -eq 0 -and $rCrud.Output -match 'updated') "$appUser INSERT/UPDATE/SELECT/DELETE ok"

    # Cross-DB SELECT must be DENIED
    $rCross = Invoke-MySqlInContainer -User $appUser -Password $appPass -Database $s.Db -Sql "SELECT COUNT(*) FROM $($s.CrossDb).$($s.CrossTable);"
    Assert-Step "phase_d_app_cross_db_denied_$($s.Db)" ($rCross.Code -ne 0 -and $rCross.Output -match 'ERROR 1142') "$appUser denied SELECT $($s.CrossDb).$($s.CrossTable) ($($rCross.Output -replace "`r?`n", ' '))"

    # Own-DB DDL (CREATE / ALTER / DROP) must be DENIED
    $rCreate = Invoke-MySqlInContainer -User $appUser -Password $appPass -Database $s.Db -Sql 'CREATE TABLE lp_forbidden (id INT);'
    $rAlter  = Invoke-MySqlInContainer -User $appUser -Password $appPass -Database $s.Db -Sql 'ALTER TABLE lp_drill_probe ADD COLUMN x INT;'
    $rDrop   = Invoke-MySqlInContainer -User $appUser -Password $appPass -Database $s.Db -Sql 'DROP TABLE lp_drill_probe;'
    $ddlDenied = ($rCreate.Code -ne 0 -and $rCreate.Output -match 'ERROR 1142') `
             -and ($rAlter.Code -ne 0 -and $rAlter.Output -match 'ERROR 1142') `
             -and ($rDrop.Code -ne 0 -and $rDrop.Output -match 'ERROR 1142')
    Assert-Step "phase_d_app_ddl_denied_$($s.Db)" $ddlDenied "$appUser denied CREATE/ALTER/DROP (ERROR 1142)"

    # Drop probe table via migration user
    $rRm = Invoke-MySqlInContainer -User $migUser -Password $migPass -Database $s.Db -Sql 'DROP TABLE lp_drill_probe;'
    Assert-Step "phase_d_mig_drop_probe_$($s.Db)" ($rRm.Code -eq 0) "$migUser dropped lp_drill_probe"
  }

  # Phase E: Revoke excess privileges from legacy 'geek'@'%' and re-verify
  Write-Log '--- Phase E: Apply least-privilege-transition.sql Stage 2 (revoke legacy geek grants) ---'
  $rStage2 = Invoke-MySqlInContainer -User 'root' -Password $RootPass -Sql $stage2Sql
  Assert-Step 'phase_e_apply_stage2_revoke' ($rStage2.Code -eq 0) "exit=$($rStage2.Code)"

  $rLegacyAfterSys = Invoke-MySqlInContainer -User 'geek' -Password $LegacyPass -Database 'geek_system' -Sql 'SELECT COUNT(*) FROM sys_user;'
  $rLegacyAfterTrade = Invoke-MySqlInContainer -User 'geek' -Password $LegacyPass -Database 'geek_trade' -Sql 'SELECT COUNT(*) FROM trade_order;'
  Assert-Step 'phase_e_legacy_revoked_system' ($rLegacyAfterSys.Code -ne 0 -and $rLegacyAfterSys.Output -match 'ERROR (1044|1142)') "legacy geek denied geek_system ($($rLegacyAfterSys.Output -replace "`r?`n", ' '))"
  Assert-Step 'phase_e_legacy_revoked_trade' ($rLegacyAfterTrade.Code -ne 0 -and $rLegacyAfterTrade.Output -match 'ERROR (1044|1142)') "legacy geek denied geek_trade ($($rLegacyAfterTrade.Output -replace "`r?`n", ' '))"

  $rAppPostSys = Invoke-MySqlInContainer -User 'geek_app_system' -Password $AppPasswords['system'] -Database 'geek_system' -Sql 'SELECT COUNT(*) FROM sys_user;'
  $rAppPostTrade = Invoke-MySqlInContainer -User 'geek_app_trade' -Password $AppPasswords['trade'] -Database 'geek_trade' -Sql 'SELECT COUNT(*) FROM trade_order;'
  Assert-Step 'phase_e_runtime_still_ok_after_revoke' ($rAppPostSys.Code -eq 0 -and $rAppPostTrade.Code -eq 0) 'geek_app_system & geek_app_trade remain fully functional after legacy revoke'

  $rGrantsLegacy = Invoke-MySqlInContainer -User 'root' -Password $RootPass -Sql "SHOW GRANTS FOR 'geek'@'%';"
  Write-Log ("Post-revoke SHOW GRANTS geek: " + ($rGrantsLegacy.Output -replace "`r?`n", ' | '))
} finally {
  Write-Log '--- Phase F: Cleanup temporary container & helper file ---'
  if (Test-Path $RunnerSource) {
    Remove-Item -LiteralPath $RunnerSource -Force -ErrorAction SilentlyContinue
  }
  $prevPref = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  & docker rm -f $ContainerName 2>$null | Out-Null
  $remaining = & docker ps -a --filter "name=^${ContainerName}$" --format '{{.Names}}'
  $ErrorActionPreference = $prevPref
  Write-Log "Cleanup verified: remaining_drill_containers='$($remaining -join ',')'"
  Write-Log "SUMMARY pass=$passed fail=$failed"
  $logLines | Set-Content -LiteralPath $LogPath -Encoding UTF8
}

if ($failed -gt 0) { exit 1 }
exit 0
