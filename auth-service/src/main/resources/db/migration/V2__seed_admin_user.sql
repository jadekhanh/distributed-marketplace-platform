-- Default platform admin (password: Admin123!)
INSERT INTO users (email, password, first_name, last_name, created_at)
SELECT 'admin@marketplace.local',
       '$2a$10$50fA1LGcBry9LRO8lUuSYOiCYuF7HsppyScpFm0fJZCohVITt2Pc.',
       'Platform',
       'Admin',
       CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM users WHERE email = 'admin@marketplace.local');

INSERT INTO user_roles (user_id, role)
SELECT u.id, 'ADMIN'
FROM users u
WHERE u.email = 'admin@marketplace.local'
  AND NOT EXISTS (
      SELECT 1 FROM user_roles ur
      WHERE ur.user_id = u.id AND ur.role = 'ADMIN'
  );

INSERT INTO user_roles (user_id, role)
SELECT u.id, 'BUYER'
FROM users u
WHERE u.email = 'admin@marketplace.local'
  AND NOT EXISTS (
      SELECT 1 FROM user_roles ur
      WHERE ur.user_id = u.id AND ur.role = 'BUYER'
  );
