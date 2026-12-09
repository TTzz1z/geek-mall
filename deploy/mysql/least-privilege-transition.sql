-- ============================================================================
-- Geek Mall 11-DB Least-Privilege Account Transition Script (MySQL 8.4+)
-- ============================================================================
-- Purpose:
--   Transition an existing or freshly initialized Geek Mall MySQL instance from
--   the shared local-dev super-grant user `'geek'@'%'` to strictly isolated
--   per-schema runtime (DML-only) and migration (Flyway DDL+DML) accounts.
--
-- Usage (operator / secret-manager substitution):
--   1. Replace every `CHANGE_ME_*_PASSWORD` placeholder with unique strong
--      credentials from your secret store BEFORE executing against a shared or
--      production database. Never commit real passwords to Git.
--   2. Execute STAGE 1 while services still run on the legacy `'geek'@'%'`
--      account (zero-downtime coexistence window).
--   3. Configure Flyway jobs / `spring.flyway.user` with `geek_mig_<domain>`
--      and application datasources (`spring.datasource.username`) with
--      `geek_app_<domain>` (`spring.flyway.enabled=false` on runtime pods or
--      dedicated Flyway user credentials).
--   4. Verify normal CRUD + Flyway migrations + cross-DB/DDL denials.
--   5. Execute STAGE 2 to revoke all cross-schema privileges from `'geek'@'%'`.
-- ============================================================================

-- === STAGE 1: CREATE PER-DB RUNTIME (DML) AND MIGRATION (DDL+DML) USERS ===

-- 1. geek_system (geek-auth-system)
CREATE USER IF NOT EXISTS 'geek_app_system'@'%' IDENTIFIED BY 'CHANGE_ME_APP_SYSTEM_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_system'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_SYSTEM_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_system`.* TO 'geek_app_system'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_system`.* TO 'geek_mig_system'@'%';

-- 2. geek_merchant_product (geek-merchant-product)
CREATE USER IF NOT EXISTS 'geek_app_product'@'%' IDENTIFIED BY 'CHANGE_ME_APP_PRODUCT_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_product'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_PRODUCT_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_merchant_product`.* TO 'geek_app_product'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_merchant_product`.* TO 'geek_mig_product'@'%';

-- 3. geek_inventory (geek-inventory-fulfillment)
CREATE USER IF NOT EXISTS 'geek_app_inventory'@'%' IDENTIFIED BY 'CHANGE_ME_APP_INVENTORY_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_inventory'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_INVENTORY_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_inventory`.* TO 'geek_app_inventory'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_inventory`.* TO 'geek_mig_inventory'@'%';

-- 4. geek_search (geek-search-recommend)
CREATE USER IF NOT EXISTS 'geek_app_search'@'%' IDENTIFIED BY 'CHANGE_ME_APP_SEARCH_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_search'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_SEARCH_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_search`.* TO 'geek_app_search'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_search`.* TO 'geek_mig_search'@'%';

-- 5. geek_trade (geek-trade)
CREATE USER IF NOT EXISTS 'geek_app_trade'@'%' IDENTIFIED BY 'CHANGE_ME_APP_TRADE_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_trade'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_TRADE_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_trade`.* TO 'geek_app_trade'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_trade`.* TO 'geek_mig_trade'@'%';

-- 6. geek_member (geek-member)
CREATE USER IF NOT EXISTS 'geek_app_member'@'%' IDENTIFIED BY 'CHANGE_ME_APP_MEMBER_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_member'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_MEMBER_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_member`.* TO 'geek_app_member'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_member`.* TO 'geek_mig_member'@'%';

-- 7. geek_marketing (geek-marketing)
CREATE USER IF NOT EXISTS 'geek_app_marketing'@'%' IDENTIFIED BY 'CHANGE_ME_APP_MARKETING_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_marketing'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_MARKETING_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_marketing`.* TO 'geek_app_marketing'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_marketing`.* TO 'geek_mig_marketing'@'%';

-- 8. geek_aftersale (geek-aftersale-service)
CREATE USER IF NOT EXISTS 'geek_app_aftersale'@'%' IDENTIFIED BY 'CHANGE_ME_APP_AFTERSALE_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_aftersale'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_AFTERSALE_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_aftersale`.* TO 'geek_app_aftersale'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_aftersale`.* TO 'geek_mig_aftersale'@'%';

-- 9. geek_service (geek-service-center)
CREATE USER IF NOT EXISTS 'geek_app_service'@'%' IDENTIFIED BY 'CHANGE_ME_APP_SERVICE_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_service'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_SERVICE_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_service`.* TO 'geek_app_service'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_service`.* TO 'geek_mig_service'@'%';

-- 10. geek_settlement (geek-settlement)
CREATE USER IF NOT EXISTS 'geek_app_settlement'@'%' IDENTIFIED BY 'CHANGE_ME_APP_SETTLEMENT_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_settlement'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_SETTLEMENT_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_settlement`.* TO 'geek_app_settlement'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_settlement`.* TO 'geek_mig_settlement'@'%';

-- 11. geek_ai (geek-ai)
CREATE USER IF NOT EXISTS 'geek_app_ai'@'%' IDENTIFIED BY 'CHANGE_ME_APP_AI_PASSWORD';
CREATE USER IF NOT EXISTS 'geek_mig_ai'@'%' IDENTIFIED BY 'CHANGE_ME_MIG_AI_PASSWORD';
GRANT SELECT, INSERT, UPDATE, DELETE ON `geek_ai`.* TO 'geek_app_ai'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES
      ON `geek_ai`.* TO 'geek_mig_ai'@'%';

FLUSH PRIVILEGES;

-- === STAGE 2: REVOKE LEGACY BROAD GRANTS ===
-- Execute ONLY after all 11 services have migrated to `geek_app_*` / `geek_mig_*`
-- and passed functional + Flyway verification.
-- NOTE: Using `REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'geek'@'%'` ensures BOTH
-- unescaped `geek_*` grants (from init-databases.sql) AND MySQL Docker entrypoint's
-- escaped `geek\_system` grant are completely revoked, leaving only USAGE.

REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'geek'@'%';

FLUSH PRIVILEGES;
