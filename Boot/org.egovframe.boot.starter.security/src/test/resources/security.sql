CREATE TABLE users (
    user_id VARCHAR(50) PRIMARY KEY, password VARCHAR(100), enabled BOOLEAN,
    user_name VARCHAR(50), birth_day DATE, ssn VARCHAR(20)
);
CREATE TABLE authorities (user_id VARCHAR(50), authority VARCHAR(50));
CREATE TABLE roles_hierarchy (child_role VARCHAR(50), parent_role VARCHAR(50));
CREATE TABLE secured_resources (
    resource_id INTEGER PRIMARY KEY, resource_pattern VARCHAR(100), resource_type VARCHAR(20), sort_order INTEGER
);
CREATE TABLE secured_resources_role (resource_id INTEGER, authority VARCHAR(50));

INSERT INTO authorities VALUES ('editor', 'ROLE_EDITOR');
INSERT INTO roles_hierarchy VALUES ('ROLE_EDITOR', 'ROLE_READER');
INSERT INTO roles_hierarchy VALUES ('ROLE_READER', 'ROLE_VIEWER');
INSERT INTO secured_resources VALUES (2, '^/review/[0-9]+$', 'url', 2);
INSERT INTO secured_resources_role VALUES (2, 'ROLE_APPROVER');
INSERT INTO secured_resources VALUES (3, '/public/drafts/**', 'url', 3);
INSERT INTO secured_resources_role VALUES (3, 'ROLE_VIEWER');
INSERT INTO secured_resources VALUES (1, '/public/reports/**', 'url', 1);
INSERT INTO secured_resources_role VALUES (1, 'ROLE_READER');
