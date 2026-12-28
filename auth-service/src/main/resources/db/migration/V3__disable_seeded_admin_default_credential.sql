-- Neutralizes the publicly documented default administrator credential.
--
-- V2 seeded admin@marketplace.local with a password that was published in the
-- repository. This forward-only migration replaces the stored password hash
-- with a non-BCrypt marker (login can never succeed) ONLY when the account
-- still holds the exact original seeded hash. If the password was changed
-- after V2, the row is left untouched. Roles, the account row, and all other
-- users are preserved, so an administrator can later be provisioned by setting
-- a new BCrypt hash for this account out-of-band.
UPDATE users
SET password = '!DISABLED-default-admin-credential'
WHERE email = 'admin@marketplace.local'
  AND BINARY password = BINARY '$2a$10$50fA1LGcBry9LRO8lUuSYOiCYuF7HsppyScpFm0fJZCohVITt2Pc.';
