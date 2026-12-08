-- Upstream catalog size (skill count) as reported by the REGISTRY_SYNC worker on complete
-- (optional upstreamTotal field). 0 or absent means unknown: the scheduler then starts the
-- next round with a 1-page probe instead of a full split. Java never calls the upstream API,
-- so this column is the only path by which the discovered total reaches the scheduler.
ALTER TABLE registry_source ADD COLUMN last_total INT NOT NULL DEFAULT 0;
