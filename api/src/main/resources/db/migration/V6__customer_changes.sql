-- Changes to active customers (approved by compliance). Owners replaced by a change are kept, marked removed.
ALTER TABLE beneficial_owners ADD COLUMN removed_at timestamptz;
GRANT UPDATE (removed_at) ON beneficial_owners TO "${app_role}";
