ALTER TABLE selection_sim_trade
    ADD COLUMN setup_rehab_fetched_at timestamptz,
    ADD COLUMN setup_fingerprint varchar(64);

CREATE TABLE rehab_evidence_boundary (
    singleton boolean PRIMARY KEY CHECK (singleton),
    effective_at timestamptz NOT NULL
);
INSERT INTO rehab_evidence_boundary VALUES (true, clock_timestamp());
