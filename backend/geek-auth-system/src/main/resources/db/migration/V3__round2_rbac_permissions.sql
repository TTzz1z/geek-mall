-- On a clean database, the repeatable demo seed runs after versioned migrations.
INSERT INTO sys_role(id, role_code, role_name, data_scope, status, created_at, updated_at)
SELECT 10, 'SYSTEM_ADMIN', '系统管理员', 'PLATFORM', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_role WHERE role_code = 'SYSTEM_ADMIN');

INSERT INTO sys_role(id, role_code, role_name, data_scope, status, created_at, updated_at)
SELECT 15, 'OPS', '平台运营', 'PLATFORM', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_role WHERE role_code = 'OPS');

INSERT INTO sys_role(id, role_code, role_name, data_scope, status, created_at, updated_at)
SELECT 20, 'MERCHANT', '商家管理员', 'MERCHANT', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM sys_role WHERE role_code = 'MERCHANT');

INSERT INTO sys_menu(id, menu_name, permission_code, menu_type, status, created_at, updated_at)
VALUES
    (640, '导出商家对账单', 'settlement:export', 'BUTTON', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    (641, '导出平台对账单', 'settlement:export:any', 'BUTTON', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    (642, '查看平台发票队列', 'invoice:read:any', 'BUTTON', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    (643, '售后质检', 'aftersale:workflow:inspect', 'BUTTON', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    (644, '登记维修结果', 'aftersale:workflow:repair', 'BUTTON', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    (645, '售后出库发货', 'aftersale:workflow:ship', 'BUTTON', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    (646, '查看售后仲裁', 'aftersale:arbitration:read', 'BUTTON', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
    (647, '裁决售后仲裁', 'aftersale:arbitration:decide', 'BUTTON', 'ENABLED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);

INSERT INTO sys_role_menu(role_id, menu_id)
SELECT r.id, m.id
FROM sys_role r
JOIN sys_menu m ON
    (r.role_code = 'MERCHANT' AND m.permission_code IN (
        'settlement:export', 'aftersale:workflow:inspect', 'aftersale:workflow:repair', 'aftersale:workflow:ship'))
    OR (r.role_code IN ('SYSTEM_ADMIN', 'OPS') AND m.permission_code IN (
        'settlement:export:any', 'invoice:read:any', 'aftersale:arbitration:read'))
    OR (r.role_code = 'SYSTEM_ADMIN' AND m.permission_code = 'aftersale:arbitration:decide');
