CREATE TABLE access_rules (userid VARCHAR(32), authority VARCHAR(32), url VARCHAR(64));
INSERT INTO access_rules VALUES ('reader', 'ROLE_READ', '/records/**');
