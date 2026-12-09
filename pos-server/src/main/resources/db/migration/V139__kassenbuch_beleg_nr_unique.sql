-- Follow-up 11: one Beleg-Nr per cash book. KassenbuchEntryWriter numbers every entry under the CASH_LEDGER lock,
-- per cash book (`<cash_book_id>`, `YYYY-MM-NNNN`), so a duplicate can only come from a race on an install released
-- before fiscal slice 4 (the Task 2b race). Done the V82 way: the duplicates are counted first, never guessed at.
--
-- Unlike V82 this migration REFUSES instead of degrading to a plain index: a duplicate Beleg-Nr is a Kassenbuch defect an
-- auditor will ask about, and renumbering a booked receipt is not something a migration may do. The DO block raises
-- before anything is created, so the transaction rolls back, nothing is recorded in flyway_schema_history, and the
-- server does not start until support has resolved the duplicates; the next start then runs this migration again.
--
-- To check an install BEFORE updating:
--   SELECT cash_book_id, beleg_nr, COUNT(*) FROM kassenbuch_header
--    GROUP BY cash_book_id, beleg_nr HAVING COUNT(*) > 1;
--
-- `KassenbuchBelegNrUniqueGuardTest` (@Tag("postgres")) seeds a duplicate and asserts the refusal and its text.
DO $$
DECLARE
    duplicate_pairs  INTEGER;
    duplicate_sample TEXT;
BEGIN
    SELECT COUNT(*)
      INTO duplicate_pairs
      FROM (
             SELECT cash_book_id, beleg_nr
               FROM kassenbuch_header
              GROUP BY cash_book_id, beleg_nr
             HAVING COUNT(*) > 1
           ) all_duplicates;

    IF duplicate_pairs > 0 THEN
        SELECT string_agg(d.cash_book_id || '/' || d.beleg_nr || ' x' || d.entries, ', ' ORDER BY d.cash_book_id, d.beleg_nr)
          INTO duplicate_sample
          FROM (
                 SELECT cash_book_id, beleg_nr, COUNT(*) AS entries
                   FROM kassenbuch_header
                  GROUP BY cash_book_id, beleg_nr
                 HAVING COUNT(*) > 1
                  ORDER BY cash_book_id, beleg_nr
                  LIMIT 50
               ) d;
        RAISE EXCEPTION 'V139 kassenbuch_header: % Belegnummer(n) kommen in derselben Kasse mehrfach vor (Kasse/Belegnummer xAnzahl, höchstens 50): %. Das Update wurde angehalten, es wurde nichts geändert. Bitte den Support kontaktieren und die Belegnummern nicht von Hand umnummerieren.',
                        duplicate_pairs, duplicate_sample;
    END IF;
END $$;

CREATE UNIQUE INDEX uq_kassenbuch_header_cash_book_beleg_nr ON kassenbuch_header (cash_book_id, beleg_nr);
