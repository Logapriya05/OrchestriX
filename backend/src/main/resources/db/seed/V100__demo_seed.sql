-- Synthetic demo accounts. Password for all three: orchestrix-demo (demo only, never reuse).
-- Skip this seed by setting ORCHESTRIX_FLYWAY_LOCATIONS=classpath:db/migration.
INSERT INTO users (id, email, password_hash, display_name) VALUES
    (1, 'admin@demo.local',    '$2a$10$buTxyVLjQeVAbeMHoO6XSuE97gSxQFm2DUjTvHBcOf.TRqgVUgiXm', 'Demo Admin'),
    (2, 'member@demo.local',   '$2a$10$buTxyVLjQeVAbeMHoO6XSuE97gSxQFm2DUjTvHBcOf.TRqgVUgiXm', 'Demo Member'),
    (3, 'outsider@demo.local', '$2a$10$buTxyVLjQeVAbeMHoO6XSuE97gSxQFm2DUjTvHBcOf.TRqgVUgiXm', 'Other Workspace Admin');
SELECT setval('users_id_seq', 100);

INSERT INTO workspaces (id, name) VALUES (1, 'Demo Workspace'), (2, 'Other Workspace');
SELECT setval('workspaces_id_seq', 100);

INSERT INTO workspace_members (workspace_id, user_id, role) VALUES
    (1, 1, 'ADMIN'),
    (1, 2, 'MEMBER'),
    (2, 3, 'ADMIN');
