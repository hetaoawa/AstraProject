CREATE INDEX IF NOT EXISTS astra_quotas_expires ON astra_quotas(expires_at);
CREATE INDEX IF NOT EXISTS astra_rate_state_expires ON astra_rate_state(expires_at);
