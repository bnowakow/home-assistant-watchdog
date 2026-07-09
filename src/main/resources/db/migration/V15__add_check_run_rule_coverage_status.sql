ALTER TABLE check_run
    ADD COLUMN rule_coverage_status VARCHAR(20);

ALTER TABLE check_run
    ADD CONSTRAINT check_run_rule_coverage_status_check
        CHECK (rule_coverage_status IN ('PASSED', 'FAILED'));
