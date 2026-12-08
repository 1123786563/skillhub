-- Production enablement path for the registry upstream sync: V147 deliberately seeded no
-- registry_source row (sources always start PAUSED and no collection may start from a
-- migration), but the admin API can only flip the status of an existing row. Seed exactly
-- one skillhub.cn row, PAUSED, so an administrator can enable it; all other columns take
-- the V147 defaults (scan_interval_minutes 1440, batch_pages 50). Idempotent: the WHERE
-- NOT EXISTS guard plus uq_registry_source_base_url make re-runs and upgrades safe, and
-- an operator-created row with the same base_url is never duplicated or overwritten.
INSERT INTO registry_source (base_url, status)
SELECT 'https://api.skillhub.cn', 'PAUSED'
WHERE NOT EXISTS (
    SELECT 1 FROM registry_source WHERE base_url = 'https://api.skillhub.cn'
);
