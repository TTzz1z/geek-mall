-- Local-dev bootstrap script mounted by docker-compose.yml.
-- Creates all 11 business schemas and preserves the single `'geek'@'%'` dev account
-- for local single-host demo compatibility.
--
-- For shared / staging / production deployments, apply
-- `deploy/mysql/least-privilege-transition.sql` (see `docs/security-access-matrix.md` §4)
-- to provision per-DB runtime (`geek_app_*`) and Flyway migration (`geek_mig_*`) users
-- and revoke the broad cross-schema grants from `'geek'@'%'`.

CREATE DATABASE IF NOT EXISTS geek_system CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_merchant_product CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_inventory CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_search CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_trade CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_member CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_marketing CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_aftersale CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_service CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_settlement CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS geek_ai CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

-- Local-only single-account grants (revoked by least-privilege-transition.sql Stage 2 in shared envs).
GRANT ALL PRIVILEGES ON geek_system.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_merchant_product.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_inventory.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_search.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_trade.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_member.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_marketing.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_aftersale.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_service.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_settlement.* TO 'geek'@'%';
GRANT ALL PRIVILEGES ON geek_ai.* TO 'geek'@'%';
FLUSH PRIVILEGES;
