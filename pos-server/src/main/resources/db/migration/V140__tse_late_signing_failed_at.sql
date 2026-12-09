-- Follow-up 6(b): a Nachsignierung that ends FAILED (retries exhausted) closes its tse_late_signing record, so the
-- record no longer reads as pending. A manual retry clears it again.
ALTER TABLE tse_late_signing ADD COLUMN failed_at TIMESTAMP NULL;

-- Backfill: the records whose queue entry is FAILED today, stamped with that entry's last attempt.
UPDATE tse_late_signing
SET failed_at = (
    SELECT MAX(q.last_attempt_at) FROM tse_signing_queue q
    WHERE q.entity_type = tse_late_signing.entity_type
      AND q.reference_id = tse_late_signing.reference_id
      AND q.signing_status = 'FAILED'
)
WHERE signed_at IS NULL
  AND abandoned_at IS NULL
  AND EXISTS (
    SELECT 1 FROM tse_signing_queue q
    WHERE q.entity_type = tse_late_signing.entity_type
      AND q.reference_id = tse_late_signing.reference_id
      AND q.signing_status = 'FAILED'
  );
