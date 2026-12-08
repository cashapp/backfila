ALTER TABLE run_partitions
    ADD COLUMN precompute_idle_since timestamp(3) NULL,
    ADD COLUMN execution_idle_since timestamp(3) NULL,
    ADD INDEX idx_run_state_id (run_state, id);
