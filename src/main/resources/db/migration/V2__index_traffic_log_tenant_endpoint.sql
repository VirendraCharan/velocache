CREATE INDEX idx_traffic_log_tenant_endpoint
ON traffic_log (tenant_id, endpoint);
