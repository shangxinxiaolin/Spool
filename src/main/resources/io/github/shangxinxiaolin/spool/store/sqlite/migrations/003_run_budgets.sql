-- 003: hard budgets of a run. max_steps is enforced from this version on; max_tokens is recorded
-- so that a later build can enforce it without another migration.
ALTER TABLE runs ADD COLUMN max_steps INTEGER;
ALTER TABLE runs ADD COLUMN max_tokens INTEGER;
