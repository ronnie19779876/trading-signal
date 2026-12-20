ALTER TABLE signal_evaluation
    ADD COLUMN rehab_fetched_at timestamptz,
    DROP CONSTRAINT signal_evaluation_status_check,
    ADD CONSTRAINT signal_evaluation_status_check CHECK (status IN (
        'EVALUATED', 'SKIPPED_INSUFFICIENT_BARS', 'SKIPPED_STALE_DATA', 'SKIPPED_DATA_GAP',
        'SKIPPED_CORPORATE_ACTION', 'SKIPPED_REHAB_NOT_READY'));
