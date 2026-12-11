-- 002: columns the step projection needs so that fold(events) == step_results holds field by field.
ALTER TABLE step_results ADD COLUMN input_digest TEXT;
ALTER TABLE step_results ADD COLUMN child_run_id TEXT;
ALTER TABLE step_results ADD COLUMN patch_id TEXT;

-- The checksum of each applied script. 001 ran before the column existed, so its checksum is
-- recorded here; from now on the migrator writes the checksum when it applies a script.
ALTER TABLE schema_migrations ADD COLUMN checksum TEXT;
UPDATE schema_migrations SET checksum = 'bd6ca5d9a83bbc4734f471a94a2fa0f3a6b474fe433dde6deb0b2f22132625e2'
WHERE version = 1;
