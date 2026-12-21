-- Runs once when the database volume is first created: a separate database for the
-- opt-in integration tests, so they never wipe your development data.
CREATE DATABASE orchestrix_test OWNER orchestrix;
