-- 002: columns the step projection needs so that fold(events) == step_results holds field by field.
ALTER TABLE step_results ADD COLUMN input_digest TEXT;
ALTER TABLE step_results ADD COLUMN child_run_id TEXT;
ALTER TABLE step_results ADD COLUMN patch_id TEXT;

-- The checksum of each applied script. 001 ran before the column existed, so its checksum is
-- recorded here; from now on the migrator writes the checksum when it applies a script.
ALTER TABLE schema_migrations ADD COLUMN checksum TEXT;
UPDATE schema_migrations SET checksum = 'a7955dd6b4c0b003f5e1573b35f628390e1b625f0c9d1c6e4b81b7a4259cecbe'
WHERE version = 1;
