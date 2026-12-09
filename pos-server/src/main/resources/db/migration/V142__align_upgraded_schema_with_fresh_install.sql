-- V142__align_upgraded_schema_with_fresh_install.sql
--
-- Step 5 S5 (decisions D3 and D6): brings an upgraded install to exactly the schema of a fresh install, which is
-- `db/baseline/postgres-baseline.sql` (Exposed's SchemaUtils.create at version 142, then Flyway baselined). A fresh
-- install never runs this chain; it is built from the baseline. `FreshVsUpgradedSchemaParityTest` builds both shapes
-- (the baseline, and the frozen v1.0.10 schema `restore-base/base_schema_v76.sql` plus V77..Vmax) and compares every
-- column, constraint, foreign key and index; it is the permanent drift guard.
--
-- What differs on an install upgraded through the chain, and what this migration does about it:
--  1. tse_transaction_one_live_per_vorgang (one live TSE transaction per Vorgang) is created NON-unique by V82 when
--     duplicates existed then. It is made UNIQUE again.
--  2. 58 UNIQUE constraints of the fresh install exist on an upgraded install only as unique indexes of the same name
--     (23 of them), or, for idx_tse_tx_serial_hex_tanr, as a NON-unique index when V82 found the same TSE serial and
--     transaction number in two encodings. Each becomes the fresh install's constraint (`ADD CONSTRAINT ... USING
--     INDEX` where a matching unique index already stands, so nothing is rebuilt). A unique index or constraint an
--     older install carries under another name on the same columns or a subset of them (V33's
--     uq_kassenbuch_linked_document, V35's idx_documents_*, V50/V52's *_key constraints) is dropped, as a fresh
--     install has none; one a foreign key relies on stays (the S6 drift report names it).
--  3. Foreign keys: the fresh install names every one `fk_<table>_<column>__<column>` and declares ON DELETE
--     RESTRICT / CASCADE / SET NULL and ON UPDATE RESTRICT; the migrations created 27 of them under PostgreSQL's default
--     names with NO ACTION, and some with a different delete rule (CASCADE or SET NULL where a fresh install has
--     RESTRICT). Every foreign key the fresh install declares is looked up by its column and referenced table, not
--     by name (install histories differ), and re-created with the fresh name and rules where it differs. A missing
--     foreign key is NOT added (that is left to the S6 drift report).
--  4. CHECK constraints (D6): every CHECK on the install is dropped, then the six kept ones are created. Kept: the
--     two singleton rows (update_settings, issue_report_settings), the two encrypted-token pairs, the tip payout's
--     cash <=> Kassenbuch entry rule and item_transfer's one-of-two shape. The fresh install declares the same six
--     (Exposed `check`), and so do the SQLite and Postgres check schemas. Everything else (enum lists, value ranges,
--     signs) is input validation the services own; V70's chk_export_type showed what an enum list in the schema does
--     when the enum grows. The plan's D6 table lists each one with its reason.
--  5. Column defaults: 28 columns carry a default only an upgrade has (V77/V79/V87 defaults, and dated
--     `DEFAULT '2026-..'` literals the v1.0.10 Exposed objects left behind); they get the fresh default.
--     changelog_release.release_version becomes VARCHAR(60), as on a fresh install.
--  6. zbon_promotion_summary (V79): ON DELETE CASCADE and DEFAULT NOW() become RESTRICT and no default (items 3, 5).
--
-- Not aligned, by design: the order of columns inside a table. PostgreSQL appends a column an upgrade adds, Exposed
-- writes it in declaration order, and changing the order means rewriting the table. Nothing reads columns by
-- position (backups name their columns), so the parity test ignores the ordinal position.
--
-- Every check runs BEFORE anything is changed. A conflict (duplicate rows under a unique rule, rows a kept CHECK
-- refuses, a foreign key whose rows point nowhere, an over-long release version) stops the update with one message
-- that lists every conflict found; the transaction rolls back, nothing is recorded in flyway_schema_history, and the
-- next start runs this migration again once support has resolved the rows. No row is changed, renumbered or deleted.
-- To check an install BEFORE updating, run the read-only script
-- docs/superpowers/plans/2026-11-21-database-engine-framework-step5-s5-v142-data-check.sql on a copy.
--
-- Every object is looked up first and skipped when absent: the migration-chain tests start from a hand-built base
-- that has only a few of these tables.
--
-- `SchemaAlignmentGuardTest` (@Tag("postgres")) plants each kind of conflict and asserts the refusal and its text.
DO $$
DECLARE
    problems  TEXT[] := ARRAY[]::TEXT[];
    ddl       TEXT[] := ARRAY[]::TEXT[];
    stmt      TEXT;
    rel       OID;
    ref_rel   OID;
    col_num   SMALLINT;
    ref_num   SMALLINT;
    col_nums  SMALLINT[];
    hits      BIGINT;
    sample    TEXT;
    exact     BOOLEAN;
    differing BOOLEAN;
    has_index BOOLEAN;
    has_constraint BOOLEAN;
    dropped   TEXT[] := ARRAY[]::TEXT[];
    fresh_unique_names TEXT[] := ARRAY[
        'ar_number_sequence_prefix_year_unique',
        'bank_account_iban_unique',
        'bill_bill_number_unique',
        'bill_number_sequence_period_unique',
        'contract_instalment_contract_id_due_date_unique',
        'cost_center_code_unique',
        'customers_customer_number_unique',
        'customers_email_unique',
        'customers_phone_unique',
        'document_bank_statement_metadata_pdf_document_id_unique',
        'document_invoice_metadata_pdf_document_id_unique',
        'document_links_document_id_bank_statement_document_id_unique',
        'documents_file_path_unique',
        'employee_info_email_unique',
        'employee_info_employee_id_unique',
        'employees_employee_number_unique',
        'employees_username_unique',
        'employee_tip_payout_kassenbuch_header_id_unique',
        'employee_tip_payout_reverses_payout_id_unique',
        'idx_cash_book_one_fiscal_per_shop',
        'idx_debtor_partner_unique',
        'idx_invoice_booking_invoice_id',
        'idx_invoice_line_invoice_id_line_id',
        'idx_supplier_bank_account_partner_iban',
        'idx_supplier_partner_unique',
        'idx_tse_tx_serial_hex_tanr',
        'kassenbuch_header_linked_document_id_unique',
        'kassenbuch_line_item_header_id_line_number_unique',
        'opening_hours_override_override_date_shop_id_unique',
        'order_number_sequence_prefix_unique',
        'payment_type_name_unique',
        'permission_group_code_key',
        'printer_location_printer_location_unique',
        'printer_location_printer_setup_id_unique',
        'product_category_name_unique',
        'product_product_code_unique',
        'product_product_number_unique',
        'reservation_rules_rule_date_unique',
        'r_table_table_number_unique',
        'sales_invoice_allowance_charge_position_unique',
        'sales_invoice_booking_invoice_unique',
        'sales_invoice_invoice_number_unique',
        'sales_invoice_line_no_unique',
        'sales_invoice_one_live_per_bill',
        'shop_configuration_shop_id_key_unique',
        'terminals_device_id_unique',
        't_order_order_number_unique',
        'transaction_audit_log_transaction_id_unique',
        'tse_explanation_one_correction_per_entry',
        'tse_export_archive_sha256_unique',
        'tse_transaction_one_live_per_vorgang',
        'tse_transaction_serial_number_unique',
        'uq_approval_employee_period',
        'uq_kassenbuch_header_cash_book_beleg_nr',
        'uq_reservation_table',
        'uq_terminals_terminal_id',
        'uq_tse_late_signing_ref',
        'uq_zbon_shop_nummer',
        'ux_refresh_tokens_jti',
        'vat_vat_class_unique',
        'voucher_voucher_number_unique',
        'wage_type_code_unique'

    ];
    fk        RECORD;
    uq        RECORD;
    idx       RECORD;
    chk       RECORD;
    dflt      RECORD;
BEGIN
    -- 1. The V82 partial unique index: one live TSE transaction per Vorgang.
    rel := to_regclass('public.tse_transaction');
    IF rel IS NOT NULL THEN
        SELECT ix.indisunique INTO exact
          FROM pg_index ix JOIN pg_class i ON i.oid = ix.indexrelid
         WHERE ix.indrelid = rel AND i.relname = 'tse_transaction_one_live_per_vorgang';
        IF exact IS NOT TRUE THEN
            SELECT COUNT(*) INTO hits FROM (
                SELECT 1 FROM tse_transaction
                 WHERE state <> 'SUPERSEDED' AND reference_id IS NOT NULL AND entity_type IS NOT NULL
                 GROUP BY reference_id, entity_type HAVING COUNT(*) > 1
            ) d;
            IF hits > 0 THEN
                SELECT string_agg(d.entity_type || '/' || d.reference_id || ' x' || d.live_rows, ', ' ORDER BY d.entity_type, d.reference_id)
                  INTO sample
                  FROM (
                         SELECT entity_type, reference_id, COUNT(*) AS live_rows FROM tse_transaction
                          WHERE state <> 'SUPERSEDED' AND reference_id IS NOT NULL AND entity_type IS NOT NULL
                          GROUP BY reference_id, entity_type HAVING COUNT(*) > 1
                          ORDER BY entity_type, reference_id LIMIT 20
                       ) d;
                problems := problems || format(
                    'tse_transaction: %s Vorgang/Vorgänge haben mehr als eine gültige TSE-Transaktion (Art/Referenz xAnzahl, höchstens 20: %s). Jeder davon wurde mehrfach signiert und muss erklärt werden',
                    hits, sample);
            ELSE
                IF exact IS NOT NULL THEN
                    ddl := ddl || 'DROP INDEX tse_transaction_one_live_per_vorgang'::TEXT;
                END IF;
                ddl := ddl || 'CREATE UNIQUE INDEX tse_transaction_one_live_per_vorgang ON tse_transaction (reference_id, entity_type) WHERE state <> ''SUPERSEDED'' AND reference_id IS NOT NULL AND entity_type IS NOT NULL'::TEXT;
            END IF;
        END IF;
    END IF;

    -- 2. The fresh install's UNIQUE constraints.
    FOR uq IN
        SELECT * FROM (VALUES
            ('ar_number_sequence', 'ar_number_sequence_prefix_year_unique', 'prefix,year'),
            ('bank_account', 'bank_account_iban_unique', 'iban'),
            ('bill', 'bill_bill_number_unique', 'bill_number'),
            ('bill_number_sequence', 'bill_number_sequence_period_unique', 'period'),
            ('contract_instalment', 'contract_instalment_contract_id_due_date_unique', 'contract_id,due_date'),
            ('cost_center', 'cost_center_code_unique', 'code'),
            ('customers', 'customers_customer_number_unique', 'customer_number'),
            ('customers', 'customers_email_unique', 'email'),
            ('customers', 'customers_phone_unique', 'phone'),
            ('debtor', 'idx_debtor_partner_unique', 'partner_id'),
            ('document_bank_statement_metadata', 'document_bank_statement_metadata_pdf_document_id_unique', 'pdf_document_id'),
            ('document_invoice_metadata', 'document_invoice_metadata_pdf_document_id_unique', 'pdf_document_id'),
            ('document_links', 'document_links_document_id_bank_statement_document_id_unique', 'document_id,bank_statement_document_id'),
            ('documents', 'documents_file_path_unique', 'file_path'),
            ('employee_info', 'employee_info_email_unique', 'email'),
            ('employee_info', 'employee_info_employee_id_unique', 'employee_id'),
            ('employee_tip_payout', 'employee_tip_payout_kassenbuch_header_id_unique', 'kassenbuch_header_id'),
            ('employee_tip_payout', 'employee_tip_payout_reverses_payout_id_unique', 'reverses_payout_id'),
            ('employees', 'employees_employee_number_unique', 'employee_number'),
            ('employees', 'employees_username_unique', 'username'),
            ('invoice_booking', 'idx_invoice_booking_invoice_id', 'invoice_id'),
            ('invoice_line', 'idx_invoice_line_invoice_id_line_id', 'invoice_id,line_id'),
            ('kassenbuch_header', 'kassenbuch_header_linked_document_id_unique', 'linked_document_id'),
            ('kassenbuch_header', 'uq_kassenbuch_header_cash_book_beleg_nr', 'cash_book_id,beleg_nr'),
            ('kassenbuch_line_item', 'kassenbuch_line_item_header_id_line_number_unique', 'header_id,line_number'),
            ('opening_hours_override', 'opening_hours_override_override_date_shop_id_unique', 'override_date,shop_id'),
            ('order_number_sequence', 'order_number_sequence_prefix_unique', 'prefix'),
            ('payment_type', 'payment_type_name_unique', 'name'),
            ('permission_group', 'permission_group_code_key', 'code'),
            ('printer_location', 'printer_location_printer_location_unique', 'printer_location'),
            ('printer_location', 'printer_location_printer_setup_id_unique', 'printer_setup_id'),
            ('product', 'product_product_code_unique', 'product_code'),
            ('product', 'product_product_number_unique', 'product_number'),
            ('product_category', 'product_category_name_unique', 'name'),
            ('r_table', 'r_table_table_number_unique', 'table_number'),
            ('refresh_tokens', 'ux_refresh_tokens_jti', 'jti'),
            ('reservation_rules', 'reservation_rules_rule_date_unique', 'rule_date'),
            ('reservation_table_assignments', 'uq_reservation_table', 'reservation_id,table_id'),
            ('sales_invoice', 'sales_invoice_invoice_number_unique', 'invoice_number'),
            ('sales_invoice_allowance_charge', 'sales_invoice_allowance_charge_position_unique', 'sales_invoice_id,position'),
            ('sales_invoice_booking', 'sales_invoice_booking_invoice_unique', 'sales_invoice_id'),
            ('sales_invoice_line', 'sales_invoice_line_no_unique', 'sales_invoice_id,line_no'),
            ('shop_configuration', 'shop_configuration_shop_id_key_unique', 'shop_id,key'),
            ('supplier', 'idx_supplier_partner_unique', 'partner_id'),
            ('supplier_bank_account', 'idx_supplier_bank_account_partner_iban', 'partner_id,iban'),
            ('t_order', 't_order_order_number_unique', 'order_number'),
            ('terminals', 'terminals_device_id_unique', 'device_id'),
            ('terminals', 'uq_terminals_terminal_id', 'terminal_id'),
            ('time_approval', 'uq_approval_employee_period', 'employee_id,period_year,period_month'),
            ('transaction_audit_log', 'transaction_audit_log_transaction_id_unique', 'transaction_id'),
            ('tse_export_archive', 'tse_export_archive_sha256_unique', 'sha256'),
            ('tse_late_signing', 'uq_tse_late_signing_ref', 'entity_type,reference_id'),
            ('tse_transaction', 'idx_tse_tx_serial_hex_tanr', 'tse_serial_hex,transaction_number'),
            ('tse_transaction', 'tse_transaction_serial_number_unique', 'tse_serial_number,transaction_number'),
            ('vat', 'vat_vat_class_unique', 'vat_class'),
            ('voucher', 'voucher_voucher_number_unique', 'voucher_number'),
            ('wage_type', 'wage_type_code_unique', 'code'),
            ('zbon', 'uq_zbon_shop_nummer', 'shop_info_id,zbon_nummer')
        ) AS u(tbl, name, cols)
    LOOP
        rel := to_regclass(format('public.%I', uq.tbl));
        CONTINUE WHEN rel IS NULL;
        SELECT array_agg(a.attnum ORDER BY u.ord) INTO col_nums
          FROM unnest(string_to_array(uq.cols, ',')) WITH ORDINALITY AS u(col, ord)
          JOIN pg_attribute a ON a.attrelid = rel AND a.attname = u.col AND NOT a.attisdropped;
        CONTINUE WHEN col_nums IS NULL OR cardinality(col_nums) <> cardinality(string_to_array(uq.cols, ','));

        -- Older installs (V33, V35, V50, V52) carry the same uniqueness, or a stricter one on fewer columns, under
        -- another name. A fresh install has only its own, so any other unique index on these columns or a subset of
        -- them goes (with its constraint), unless a fresh install has that name too or a foreign key relies on it.
        FOR idx IN
            SELECT i.relname AS iname, con.conname AS owner
              FROM pg_index ix
              JOIN pg_class i ON i.oid = ix.indexrelid
              LEFT JOIN pg_constraint con ON con.conindid = ix.indexrelid AND con.conrelid = rel AND con.contype = 'u'
             WHERE ix.indrelid = rel AND ix.indisunique AND NOT ix.indisprimary AND ix.indexprs IS NULL
               AND string_to_array(ix.indkey::TEXT, ' ')::SMALLINT[] <@ col_nums
               AND i.relname <> ALL (fresh_unique_names)
               AND NOT EXISTS (SELECT 1 FROM pg_constraint f WHERE f.contype = 'f' AND f.conindid = ix.indexrelid)
             ORDER BY i.relname
        LOOP
            CONTINUE WHEN idx.iname = ANY (dropped);
            dropped := dropped || idx.iname;
            IF idx.owner IS NOT NULL THEN
                ddl := ddl || format('ALTER TABLE %I DROP CONSTRAINT %I', uq.tbl, idx.owner);
            ELSE
                ddl := ddl || format('DROP INDEX %I', idx.iname);
            END IF;
        END LOOP;

        CONTINUE WHEN EXISTS (
            SELECT 1 FROM pg_constraint c
             WHERE c.conrelid = rel AND c.conname = uq.name AND c.contype = 'u' AND c.conkey = col_nums);

        SELECT ix.indexrelid, ix.indrelid, ix.indisunique, ix.indpred IS NULL AND ix.indexprs IS NULL AS plain,
               string_to_array(ix.indkey::TEXT, ' ')::SMALLINT[] AS keys,
               (SELECT c.conname FROM pg_constraint c WHERE c.conindid = ix.indexrelid AND c.contype IN ('u', 'p', 'x') LIMIT 1) AS owner
          INTO idx
          FROM pg_class i JOIN pg_index ix ON ix.indexrelid = i.oid
         WHERE i.relname = uq.name AND i.relnamespace = 'public'::regnamespace;
        has_index := FOUND;
        has_constraint := EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conrelid = rel AND c.conname = uq.name);
        IF has_index AND (idx.indrelid <> rel OR idx.owner IN (SELECT c.conname FROM pg_constraint c
                                                                  WHERE c.conindid = idx.indexrelid AND c.contype IN ('p', 'x'))) THEN
            problems := problems || format(
                '%s: der Name %s gehört zu einem anderen Index oder einer anderen Regel; das Schema wurde von Hand verändert',
                uq.tbl, uq.name);
            CONTINUE;
        END IF;
        IF has_index AND NOT has_constraint AND idx.owner IS NULL AND idx.indisunique AND idx.plain AND idx.keys = col_nums THEN
            ddl := ddl || format('ALTER TABLE %I ADD CONSTRAINT %I UNIQUE USING INDEX %I', uq.tbl, uq.name, uq.name);
            CONTINUE;
        END IF;

        EXECUTE format(
            'SELECT COUNT(*) FROM (SELECT 1 FROM %I WHERE %s GROUP BY %s HAVING COUNT(*) > 1) d',
            uq.tbl,
            (SELECT string_agg(format('%I IS NOT NULL', c), ' AND ') FROM unnest(string_to_array(uq.cols, ',')) c),
            (SELECT string_agg(format('%I', c), ', ') FROM unnest(string_to_array(uq.cols, ',')) c))
          INTO hits;
        IF hits > 0 THEN
            -- No sample values: these columns include e-mail addresses, phone numbers and IBANs.
            problems := problems || format(
                '%s: %s Wert(e) von (%s) kommen mehrfach vor, die Regel %s verlangt sie eindeutig',
                uq.tbl, hits, replace(uq.cols, ',', ', '), uq.name);
            CONTINUE;
        END IF;
        -- A constraint owns its index, so dropping the constraint drops the index too.
        IF has_constraint THEN
            ddl := ddl || format('ALTER TABLE %I DROP CONSTRAINT %I', uq.tbl, uq.name);
        ELSIF has_index AND idx.owner IS NOT NULL THEN
            ddl := ddl || format('ALTER TABLE %I DROP CONSTRAINT %I', uq.tbl, idx.owner);
        ELSIF has_index THEN
            ddl := ddl || format('DROP INDEX %I', uq.name);
        END IF;
        ddl := ddl || format('ALTER TABLE %I ADD CONSTRAINT %I UNIQUE (%s)', uq.tbl, uq.name,
            (SELECT string_agg(format('%I', c), ', ') FROM unnest(string_to_array(uq.cols, ',')) c));
    END LOOP;

    -- 3. The fresh install's foreign keys: name, ON DELETE (r = RESTRICT, c = CASCADE, n = SET NULL), ON UPDATE RESTRICT.
    FOR fk IN
        SELECT * FROM (VALUES
            ('bank_account', 'fk_bank_account_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('bank_statement', 'fk_bank_statement_bank_account_id__id', 'bank_account_id', 'bank_account', 'id', 'n'),
            ('bank_statement', 'fk_bank_statement_overlapping_statement_id__id', 'overlapping_statement_id', 'bank_statement', 'id', 'n'),
            ('bank_statement', 'fk_bank_statement_source_document_id__id', 'source_document_id', 'documents', 'id', 'n'),
            ('bank_statement_transaction', 'fk_bank_statement_transaction_duplicate_of_transaction_id__id', 'duplicate_of_transaction_id', 'bank_statement_transaction', 'id', 'n'),
            ('bank_statement_transaction', 'fk_bank_statement_transaction_statement_id__id', 'statement_id', 'bank_statement', 'id', 'c'),
            ('bill', 'fk_bill_clears_sales_invoice_id__id', 'clears_sales_invoice_id', 'sales_invoice', 'id', 'r'),
            ('bill', 'fk_bill_deleted_bill_id__id', 'deleted_bill_id', 'bill', 'id', 'r'),
            ('bill', 'fk_bill_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('bill', 'fk_bill_rebooks_bill_id__id', 'rebooks_bill_id', 'bill', 'id', 'r'),
            ('bill', 'fk_bill_table_session__table_session_id', 'table_session', 'table_session', 'table_session_id', 'r'),
            ('bill', 'fk_bill_terminal_id__id', 'terminal_id', 'terminals', 'id', 'r'),
            ('bill', 'fk_bill_tse_transaction_id__id', 'tse_transaction_id', 'tse_transaction', 'id', 'r'),
            ('bill', 'fk_bill_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('bill_promotion', 'fk_bill_promotion_applied_by__employee_id', 'applied_by', 'employees', 'employee_id', 'r'),
            ('bill_promotion', 'fk_bill_promotion_bill_id__id', 'bill_id', 'bill', 'id', 'r'),
            ('bill_promotion', 'fk_bill_promotion_order_item_id__id', 'order_item_id', 't_order_item', 'id', 'r'),
            ('bill_promotion', 'fk_bill_promotion_promotion_id__id', 'promotion_id', 'promotion', 'id', 'r'),
            ('bill_vat_detail', 'fk_bill_vat_detail_bill_id__id', 'bill_id', 'bill', 'id', 'r'),
            ('bill_vat_detail', 'fk_bill_vat_detail_vat_id__id', 'vat_id', 'vat', 'id', 'r'),
            ('business_partner', 'fk_business_partner_merged_into_partner_id__id', 'merged_into_partner_id', 'business_partner', 'id', 'n'),
            ('business_partner', 'fk_business_partner_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('cancellation', 'fk_cancellation_order_item_id__id', 'order_item_id', 't_order_item', 'id', 'r'),
            ('cancellation', 'fk_cancellation_tse_transaction_id__id', 'tse_transaction_id', 'tse_transaction', 'id', 'r'),
            ('cancellation', 'fk_cancellation_user_mapping_id__employee_id', 'user_mapping_id', 'employees', 'employee_id', 'r'),
            ('cancellation', 'fk_cancellation_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('card_settlement', 'fk_card_settlement_card_terminal_id__id', 'card_terminal_id', 'card_terminal', 'id', 'r'),
            ('card_settlement', 'fk_card_settlement_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('card_settlement_detail', 'fk_card_settlement_detail_card_settlement_id__id', 'card_settlement_id', 'card_settlement', 'id', 'c'),
            ('card_terminal', 'fk_card_terminal_shop_info_id__shop_id', 'shop_info_id', 'shop_info', 'shop_id', 'r'),
            ('card_transaction', 'fk_card_transaction_card_terminal_id__id', 'card_terminal_id', 'card_terminal', 'id', 'r'),
            ('card_transaction', 'fk_card_transaction_payment_id__id', 'payment_id', 'payment', 'id', 'r'),
            ('cash_book', 'fk_cash_book_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('cash_book', 'fk_cash_book_signing_terminal', 'signing_terminal_id', 'terminals', 'id', 'n'),
            ('cash_book_close', 'fk_cash_book_close_cash_book_id__id', 'cash_book_id', 'cash_book', 'id', 'r'),
            ('cash_book_close', 'fk_cash_book_close_closed_by__employee_id', 'closed_by', 'employees', 'employee_id', 'r'),
            ('cash_book_close', 'fk_cash_book_close_difference_header_id__id', 'difference_header_id', 'kassenbuch_header', 'id', 'r'),
            ('choice_group_option', 'fk_choice_group_option_group_id__id', 'group_id', 'choice_group', 'id', 'r'),
            ('choice_group_option', 'fk_choice_group_option_option_id__id', 'option_id', 'product_extras', 'id', 'r'),
            ('combinable_tables', 'fk_combinable_tables_table_a_id__table_id', 'table_a_id', 'r_table', 'table_id', 'r'),
            ('combinable_tables', 'fk_combinable_tables_table_b_id__table_id', 'table_b_id', 'r_table', 'table_id', 'r'),
            ('contract', 'fk_contract_document_id__id', 'document_id', 'documents', 'id', 'n'),
            ('contract', 'fk_contract_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('contract', 'fk_contract_supplier_id__id', 'supplier_id', 'supplier', 'id', 'n'),
            ('contract_instalment', 'fk_contract_instalment_contract_id__id', 'contract_id', 'contract', 'id', 'c'),
            ('contract_instalment', 'fk_contract_instalment_invoice_id__id', 'invoice_id', 'invoice', 'id', 'n'),
            ('customer_addresses', 'fk_customer_addresses_customer_id__customer_id', 'customer_id', 'customers', 'customer_id', 'r'),
            ('debtor', 'fk_debtor_customer_id__customer_id', 'customer_id', 'customers', 'customer_id', 'n'),
            ('debtor', 'fk_debtor_partner_id__id', 'partner_id', 'business_partner', 'id', 'r'),
            ('debtor', 'fk_debtor_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('document_bank_statement_metadata', 'fk_document_bank_statement_metadata_pdf_document_id__id', 'pdf_document_id', 'documents', 'id', 'r'),
            ('document_invoice_metadata', 'fk_document_invoice_metadata_pdf_document_id__id', 'pdf_document_id', 'documents', 'id', 'r'),
            ('document_links', 'fk_document_links_bank_statement_document_id__id', 'bank_statement_document_id', 'documents', 'id', 'r'),
            ('document_links', 'fk_document_links_document_id__id', 'document_id', 'documents', 'id', 'r'),
            ('documents', 'fk_documents_uploaded_by__employee_id', 'uploaded_by', 'employees', 'employee_id', 'r'),
            ('employee_info', 'fk_employee_info_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('employee_permission_group', 'fk_employee_permission_group_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'c'),
            ('employee_permission_group', 'fk_employee_permission_group_group_id__id', 'group_id', 'permission_group', 'id', 'r'),
            ('employee_tip_payout', 'fk_employee_tip_payout_created_by_employee_id__employee_id', 'created_by_employee_id', 'employees', 'employee_id', 'r'),
            ('employee_tip_payout', 'fk_employee_tip_payout_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('employee_tip_payout', 'fk_employee_tip_payout_kassenbuch_header_id__id', 'kassenbuch_header_id', 'kassenbuch_header', 'id', 'r'),
            ('employee_tip_payout', 'fk_employee_tip_payout_reverses_payout_id__id', 'reverses_payout_id', 'employee_tip_payout', 'id', 'r'),
            ('employee_tip_payout', 'fk_employee_tip_payout_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('employee_zbon_payment_breakdown', 'fk_employee_zbon_payment_breakdown_employee_zbon_summary_id__id', 'employee_zbon_summary_id', 'employee_zbon_summary', 'id', 'r'),
            ('employee_zbon_payment_breakdown', 'fk_employee_zbon_payment_breakdown_payment_type_id__id', 'payment_type_id', 'payment_type', 'id', 'r'),
            ('employee_zbon_summary', 'fk_employee_zbon_summary_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('employee_zbon_summary', 'fk_employee_zbon_summary_z_bon_id__zbon_id', 'z_bon_id', 'zbon', 'zbon_id', 'r'),
            ('employees', 'fk_employees_default_cost_center_id__id', 'default_cost_center_id', 'cost_center', 'id', 'r'),
            ('employees', 'fk_employees_info_id__employee_info_id', 'info_id', 'employee_info', 'employee_info_id', 'n'),
            ('entry_log', 'fk_entry_log_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('export_definition', 'fk_export_definition_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('export_definition_field', 'fk_export_definition_field_definition_id__id', 'definition_id', 'export_definition', 'id', 'c'),
            ('favourite_product', 'fk_favourite_product_product_id__id', 'product_id', 'product', 'id', 'r'),
            ('invoice', 'fk_invoice_contract_id__id', 'contract_id', 'contract', 'id', 'n'),
            ('invoice', 'fk_invoice_source_document_id__id', 'source_document_id', 'documents', 'id', 'n'),
            ('invoice', 'fk_invoice_supplier_id__id', 'supplier_id', 'supplier', 'id', 'n'),
            ('invoice_allowance_charge', 'fk_invoice_allowance_charge_invoice_id__id', 'invoice_id', 'invoice', 'id', 'c'),
            ('invoice_booking', 'fk_invoice_booking_invoice_id__id', 'invoice_id', 'invoice', 'id', 'c'),
            ('invoice_line', 'fk_invoice_line_invoice_id__id', 'invoice_id', 'invoice', 'id', 'c'),
            ('invoice_vat_breakdown', 'fk_invoice_vat_breakdown_invoice_id__id', 'invoice_id', 'invoice', 'id', 'c'),
            ('item_extras', 'fk_item_extras_group_id__id', 'group_id', 'choice_group', 'id', 'r'),
            ('item_extras', 'fk_item_extras_order_item_id__id', 'order_item_id', 't_order_item', 'id', 'r'),
            ('item_extras', 'fk_item_extras_product_extras_id__id', 'product_extras_id', 'product_extras', 'id', 'r'),
            ('item_transfer', 'fk_item_transfer_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('item_transfer', 'fk_item_transfer_from_table_id__table_session_id', 'from_table_id', 'table_session', 'table_session_id', 'r'),
            ('item_transfer', 'fk_item_transfer_order_item_id__id', 'order_item_id', 't_order_item', 'id', 'r'),
            ('item_transfer', 'fk_item_transfer_to_table_id__table_session_id', 'to_table_id', 'table_session', 'table_session_id', 'r'),
            ('job_executions', 'fk_job_executions_job_id__id', 'job_id', 'scheduled_jobs', 'id', 'r'),
            ('kassenbuch_header', 'fk_kassenbuch_header_cash_book_id__id', 'cash_book_id', 'cash_book', 'id', 'r'),
            ('kassenbuch_header', 'fk_kassenbuch_header_corrects_header_id__id', 'corrects_header_id', 'kassenbuch_header', 'id', 'r'),
            ('kassenbuch_header', 'fk_kassenbuch_header_counterparty_book_id__id', 'counterparty_book_id', 'cash_book', 'id', 'r'),
            ('kassenbuch_header', 'fk_kassenbuch_header_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('kassenbuch_header', 'fk_kassenbuch_header_linked_document_id__id', 'linked_document_id', 'documents', 'id', 'r'),
            ('kassenbuch_header', 'fk_kassenbuch_header_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('kassenbuch_header', 'fk_kassenbuch_header_tse_transaction_id__id', 'tse_transaction_id', 'tse_transaction', 'id', 'r'),
            ('kassenbuch_header', 'fk_kassenbuch_header_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('kassenbuch_line_item', 'fk_kassenbuch_line_item_header_id__id', 'header_id', 'kassenbuch_header', 'id', 'c'),
            ('kassenbuch_line_item', 'fk_kassenbuch_line_item_payment_type_id__id', 'payment_type_id', 'payment_type', 'id', 'r'),
            ('opening_hours', 'fk_opening_hours_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('opening_hours_override', 'fk_opening_hours_override_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('payment', 'fk_payment_bill_id__id', 'bill_id', 'bill', 'id', 'r'),
            ('payment', 'fk_payment_payment_type_id__id', 'payment_type_id', 'payment_type', 'id', 'r'),
            ('payment', 'fk_payment_refunded_bill_id__id', 'refunded_bill_id', 'bill', 'id', 'r'),
            ('payment_allocation', 'fk_payment_allocation_bank_transaction_id__id', 'bank_transaction_id', 'bank_statement_transaction', 'id', 'c'),
            ('payment_allocation', 'fk_payment_allocation_bill_id__id', 'bill_id', 'bill', 'id', 'r'),
            ('payment_allocation', 'fk_payment_allocation_contract_instalment_id__id', 'contract_instalment_id', 'contract_instalment', 'id', 'n'),
            ('payment_allocation', 'fk_payment_allocation_counter_bank_account_id__id', 'counter_bank_account_id', 'bank_account', 'id', 'n'),
            ('payment_allocation', 'fk_payment_allocation_counter_kassenbuch_header_id__id', 'counter_kassenbuch_header_id', 'kassenbuch_header', 'id', 'n'),
            ('payment_allocation', 'fk_payment_allocation_invoice_id__id', 'invoice_id', 'invoice', 'id', 'c'),
            ('payment_allocation', 'fk_payment_allocation_kassenbuch_header_id__id', 'kassenbuch_header_id', 'kassenbuch_header', 'id', 'c'),
            ('payment_allocation', 'fk_payment_allocation_sales_invoice_id__id', 'sales_invoice_id', 'sales_invoice', 'id', 'r'),
            ('permission_group_capability', 'fk_permission_group_capability_group_id__id', 'group_id', 'permission_group', 'id', 'c'),
            ('print_job_history', 'fk_print_job_history_printer_location_id__id', 'printer_location_id', 'printer_location', 'id', 'r'),
            ('printer_location', 'fk_printer_location_printer_setup_id__id', 'printer_setup_id', 'printer_setup', 'id', 'r'),
            ('product', 'fk_product_category_id__id', 'category_id', 'product_category', 'id', 'r'),
            ('product', 'fk_product_pfand_type_id__id', 'pfand_type_id', 'pfand_type', 'id', 'r'),
            ('product_category_printer_location', 'fk_product_category_printer_location_printer_location_id__id', 'printer_location_id', 'printer_location', 'id', 'r'),
            ('product_category_printer_location', 'fk_product_category_printer_location_product_category_id__id', 'product_category_id', 'product_category', 'id', 'r'),
            ('product_choice_group', 'fk_product_choice_group_group_id__id', 'group_id', 'choice_group', 'id', 'r'),
            ('product_choice_group', 'fk_product_choice_group_product_id__id', 'product_id', 'product', 'id', 'r'),
            ('product_extras', 'fk_product_extras_linked_product_id__id', 'linked_product_id', 'product', 'id', 'r'),
            ('product_extras_assignment', 'fk_product_extras_assignment_extras_id__id', 'extras_id', 'product_extras', 'id', 'r'),
            ('product_extras_assignment', 'fk_product_extras_assignment_product_id__id', 'product_id', 'product', 'id', 'r'),
            ('promotion', 'fk_promotion_created_by__employee_id', 'created_by', 'employees', 'employee_id', 'r'),
            ('promotion', 'fk_promotion_target_product_id__id', 'target_product_id', 'product', 'id', 'r'),
            ('r_table', 'fk_r_table_current_table_session_id__table_session_id', 'current_table_session_id', 'table_session', 'table_session_id', 'r'),
            ('r_table', 'fk_r_table_location_type_id__id', 'location_type_id', 'location_types', 'id', 'r'),
            ('refresh_tokens', 'fk_refresh_tokens_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('reservation_table_assignments', 'fk_reservation_table_assignments_assigned_by__employee_id', 'assigned_by', 'employees', 'employee_id', 'r'),
            ('reservation_table_assignments', 'fk_reservation_table_assignments_reservation_id__id', 'reservation_id', 'reservations', 'id', 'r'),
            ('reservation_table_assignments', 'fk_reservation_table_assignments_table_id__table_id', 'table_id', 'r_table', 'table_id', 'r'),
            ('reservations', 'fk_reservations_created_by__employee_id', 'created_by', 'employees', 'employee_id', 'r'),
            ('reservations', 'fk_reservations_customer_id__customer_id', 'customer_id', 'customers', 'customer_id', 'r'),
            ('reservations', 'fk_reservations_updated_by__employee_id', 'updated_by', 'employees', 'employee_id', 'r'),
            ('room_element', 'fk_room_element_location_type_id__id', 'location_type_id', 'location_types', 'id', 'r'),
            ('sales_invoice', 'fk_sales_invoice_bill_id__id', 'bill_id', 'bill', 'id', 'r'),
            ('sales_invoice', 'fk_sales_invoice_cancelled_by__employee_id', 'cancelled_by', 'employees', 'employee_id', 'r'),
            ('sales_invoice', 'fk_sales_invoice_debtor_id__id', 'debtor_id', 'debtor', 'id', 'n'),
            ('sales_invoice', 'fk_sales_invoice_document_id__id', 'document_id', 'documents', 'id', 'n'),
            ('sales_invoice', 'fk_sales_invoice_issued_by__employee_id', 'issued_by', 'employees', 'employee_id', 'r'),
            ('sales_invoice', 'fk_sales_invoice_preceding_sales_invoice_id__id', 'preceding_sales_invoice_id', 'sales_invoice', 'id', 'r'),
            ('sales_invoice', 'fk_sales_invoice_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('sales_invoice_allowance_charge', 'fk_sales_invoice_allowance_charge_bill_promotion_id__id', 'bill_promotion_id', 'bill_promotion', 'id', 'n'),
            ('sales_invoice_allowance_charge', 'fk_sales_invoice_allowance_charge_sales_invoice_id__id', 'sales_invoice_id', 'sales_invoice', 'id', 'c'),
            ('sales_invoice_booking', 'fk_sales_invoice_booking_sales_invoice_id__id', 'sales_invoice_id', 'sales_invoice', 'id', 'c'),
            ('sales_invoice_line', 'fk_sales_invoice_line_sales_invoice_id__id', 'sales_invoice_id', 'sales_invoice', 'id', 'c'),
            ('sales_invoice_line', 'fk_sales_invoice_line_source_order_item_id__id', 'source_order_item_id', 't_order_item', 'id', 'n'),
            ('sales_invoice_vat_breakdown', 'fk_sales_invoice_vat_breakdown_sales_invoice_id__id', 'sales_invoice_id', 'sales_invoice', 'id', 'c'),
            ('shop_configuration', 'fk_shop_configuration_shop_id__shop_id', 'shop_id', 'shop_info', 'shop_id', 'r'),
            ('supplier', 'fk_supplier_partner_id__id', 'partner_id', 'business_partner', 'id', 'r'),
            ('supplier_bank_account', 'fk_supplier_bank_account_partner_id__id', 'partner_id', 'business_partner', 'id', 'c'),
            ('t_order', 'fk_t_order_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('t_order', 'fk_t_order_table_session_id__table_session_id', 'table_session_id', 'table_session', 'table_session_id', 'r'),
            ('t_order', 'fk_t_order_terminal_id__id', 'terminal_id', 'terminals', 'id', 'r'),
            ('t_order', 'fk_t_order_tse_transaction_id__id', 'tse_transaction_id', 'tse_transaction', 'id', 'r'),
            ('t_order', 'fk_t_order_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('t_order_item', 'fk_t_order_item_bill_id__id', 'bill_id', 'bill', 'id', 'r'),
            ('t_order_item', 'fk_t_order_item_duplicated_from_bill_id__id', 'duplicated_from_bill_id', 'bill', 'id', 'r'),
            ('t_order_item', 'fk_t_order_item_orders_id__id', 'orders_id', 't_order', 'id', 'r'),
            ('t_order_item', 'fk_t_order_item_product_id__id', 'product_id', 'product', 'id', 'r'),
            ('t_order_item', 'fk_t_order_item_table_session_id__table_session_id', 'table_session_id', 'table_session', 'table_session_id', 'r'),
            ('t_order_item', 'fk_t_order_item_vat_id__id', 'vat_id', 'vat', 'id', 'r'),
            ('table_session', 'fk_table_session_customer_id__customer_id', 'customer_id', 'customers', 'customer_id', 'r'),
            ('table_session', 'fk_table_session_delivery_address_id__address_id', 'delivery_address_id', 'customer_addresses', 'address_id', 'r'),
            ('table_session', 'fk_table_session_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('table_session', 'fk_table_session_table_id__table_id', 'table_id', 'r_table', 'table_id', 'r'),
            ('table_session', 'fk_table_session_tse_transaction_id__id', 'tse_transaction_id', 'tse_transaction', 'id', 'r'),
            ('table_session', 'fk_table_session_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('tax_group', 'fk_tax_group_vat_id__id', 'vat_id', 'vat', 'id', 'r'),
            ('tax_group', 'fk_tax_group_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('terminal_pairing_codes', 'fk_terminal_pairing_codes_terminal_id__id', 'terminal_id', 'terminals', 'id', 'r'),
            ('terminals', 'fk_terminals_shop_info_id__shop_id', 'shop_info_id', 'shop_info', 'shop_id', 'r'),
            ('time_approval', 'fk_time_approval_approved_by__employee_id', 'approved_by', 'employees', 'employee_id', 'r'),
            ('time_approval', 'fk_time_approval_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('time_break', 'fk_time_break_time_entry_id__id', 'time_entry_id', 'time_entry', 'id', 'r'),
            ('time_entry', 'fk_time_entry_cost_center_id__id', 'cost_center_id', 'cost_center', 'id', 'r'),
            ('time_entry', 'fk_time_entry_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('tse_late_signing', 'fk_tse_late_signing_tse_transaction_id__id', 'tse_transaction_id', 'tse_transaction', 'id', 'r'),
            ('tse_signing_queue', 'fk_tse_signing_queue_tse_transaction_id__id', 'tse_transaction_id', 'tse_transaction', 'id', 'r'),
            ('voucher', 'fk_voucher_order_item_id__id', 'order_item_id', 't_order_item', 'id', 'r'),
            ('voucher', 'fk_voucher_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('voucher_redeem', 'fk_voucher_redeem_payment_id__id', 'payment_id', 'payment', 'id', 'r'),
            ('voucher_redeem', 'fk_voucher_redeem_reversed_by_bill_id__id', 'reversed_by_bill_id', 'bill', 'id', 'r'),
            ('voucher_redeem', 'fk_voucher_redeem_voucher_id__id', 'voucher_id', 'voucher', 'id', 'c'),
            ('voucher_redeem', 'fk_voucher_redeem_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('work_schedules', 'fk_work_schedules_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('zbon', 'fk_zbon_employee_id__employee_id', 'employee_id', 'employees', 'employee_id', 'r'),
            ('zbon', 'fk_zbon_shop_info_id__shop_id', 'shop_info_id', 'shop_info', 'shop_id', 'r'),
            ('zbon_payment_summary', 'fk_zbon_payment_summary_payment_type_name__id', 'payment_type_name', 'payment_type', 'id', 'r'),
            ('zbon_payment_summary', 'fk_zbon_payment_summary_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('zbon_promotion_summary', 'fk_zbon_promotion_summary_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'r'),
            ('zbon_stamm_terminals', 'fk_zbon_stamm_terminals_zbon_id__zbon_id', 'zbon_id', 'zbon', 'zbon_id', 'c')
        ) AS f(tbl, name, col, ref_tbl, ref_col, on_delete)
    LOOP
        rel := to_regclass(format('public.%I', fk.tbl));
        ref_rel := to_regclass(format('public.%I', fk.ref_tbl));
        CONTINUE WHEN rel IS NULL OR ref_rel IS NULL;
        SELECT attnum INTO col_num FROM pg_attribute WHERE attrelid = rel AND attname = fk.col AND NOT attisdropped;
        SELECT attnum INTO ref_num FROM pg_attribute WHERE attrelid = ref_rel AND attname = fk.ref_col AND NOT attisdropped;
        CONTINUE WHEN col_num IS NULL OR ref_num IS NULL;

        exact := FALSE;
        differing := FALSE;
        FOR chk IN
            SELECT c.conname,
                   c.conname = fk.name AND c.confdeltype = fk.on_delete AND c.confupdtype = 'r' AND c.confmatchtype = 's'
                       AND c.confkey = ARRAY[ref_num] AND NOT c.condeferrable AND c.convalidated AS same
              FROM pg_constraint c
             WHERE c.contype = 'f' AND c.conrelid = rel AND c.confrelid = ref_rel AND c.conkey = ARRAY[col_num]
        LOOP
            IF chk.same THEN
                exact := TRUE;
            ELSE
                differing := TRUE;
                ddl := ddl || format('ALTER TABLE %I DROP CONSTRAINT %I', fk.tbl, chk.conname);
            END IF;
        END LOOP;
        CONTINUE WHEN exact OR NOT differing;

        IF EXISTS (SELECT 1 FROM pg_constraint c
                    WHERE c.conrelid = rel AND c.conname = fk.name
                      AND NOT (c.contype = 'f' AND c.confrelid = ref_rel AND c.conkey = ARRAY[col_num])) THEN
            problems := problems || format(
                '%s: der Name %s gehört zu einer anderen Regel; das Schema wurde von Hand verändert', fk.tbl, fk.name);
            CONTINUE;
        END IF;
        EXECUTE format(
            'SELECT COUNT(*), string_agg(DISTINCT c.%I::TEXT, '', '') FROM %I c '
            'WHERE c.%I IS NOT NULL AND NOT EXISTS (SELECT 1 FROM %I p WHERE p.%I = c.%I)',
            fk.col, fk.tbl, fk.col, fk.ref_tbl, fk.ref_col, fk.col)
          INTO hits, sample;
        IF hits > 0 THEN
            problems := problems || format(
                '%s.%s: %s Zeile(n) verweisen auf nicht vorhandene Einträge in %s.%s (Werte: %s)',
                fk.tbl, fk.col, hits, fk.ref_tbl, fk.ref_col, left(sample, 200));
            CONTINUE;
        END IF;
        ddl := ddl || format(
            'ALTER TABLE %I ADD CONSTRAINT %I FOREIGN KEY (%I) REFERENCES %I(%I) ON DELETE %s ON UPDATE RESTRICT',
            fk.tbl, fk.name, fk.col, fk.ref_tbl, fk.ref_col,
            CASE fk.on_delete WHEN 'c' THEN 'CASCADE' WHEN 'n' THEN 'SET NULL' ELSE 'RESTRICT' END);
    END LOOP;

    -- 4. CHECK constraints (D6): drop every one, create the six kept ones.
    FOR chk IN
        SELECT t.relname AS tbl, c.conname
          FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid
         WHERE c.contype = 'c' AND t.relnamespace = 'public'::regnamespace AND t.relkind IN ('r', 'p')
         ORDER BY t.relname, c.conname
    LOOP
        ddl := ddl || format('ALTER TABLE %I DROP CONSTRAINT %I', chk.tbl, chk.conname);
    END LOOP;
    FOR chk IN
        SELECT * FROM (VALUES
            ('update_settings', 'update_settings_singleton_chk', 'id',
             'id = 1',
             'genau eine Einstellungszeile mit id 1'),
            ('update_settings', 'update_settings_token_pair_chk', 'token_ciphertext,token_nonce',
             '(token_ciphertext IS NULL) = (token_nonce IS NULL)',
             'verschlüsseltes Token und Nonce nur gemeinsam'),
            ('issue_report_settings', 'issue_report_settings_singleton_chk', 'id',
             'id = 1',
             'genau eine Einstellungszeile mit id 1'),
            ('issue_report_settings', 'issue_report_settings_token_pair_chk', 'token_ciphertext,token_nonce,token_set_at',
             '(token_ciphertext IS NULL AND token_nonce IS NULL AND token_set_at IS NULL) OR (token_ciphertext IS NOT NULL AND token_nonce IS NOT NULL AND token_set_at IS NOT NULL)',
             'verschlüsseltes Token, Nonce und Zeitpunkt nur gemeinsam'),
            ('employee_tip_payout', 'employee_tip_payout_method_entry', 'method,kassenbuch_header_id',
             '(method = ''CASH'') = (kassenbuch_header_id IS NOT NULL)',
             'eine Bar-Auszahlung hat genau einen Kassenbuch-Eintrag, eine Bank/Lohn-Auszahlung keinen'),
            ('item_transfer', 'item_transfer_shape_chk', 'order_item_id,order_item_ids',
             '(order_item_id IS NULL) <> (order_item_ids IS NULL)',
             'entweder eine einzelne Position oder eine Positionsliste')
        ) AS k(tbl, conname, cols, expr, meaning)
    LOOP
        rel := to_regclass(format('public.%I', chk.tbl));
        CONTINUE WHEN rel IS NULL;
        CONTINUE WHEN (SELECT COUNT(*) FROM pg_attribute a
                        WHERE a.attrelid = rel AND NOT a.attisdropped AND a.attname = ANY (string_to_array(chk.cols, ',')))
                      <> cardinality(string_to_array(chk.cols, ','));
        EXECUTE format('SELECT COUNT(*) FROM %I WHERE NOT (%s)', chk.tbl, chk.expr) INTO hits;
        IF hits > 0 THEN
            problems := problems || format(
                '%s: %s Zeile(n) verletzen die Regel %s (%s)', chk.tbl, hits, chk.conname, chk.meaning);
            CONTINUE;
        END IF;
        ddl := ddl || format('ALTER TABLE %I ADD CONSTRAINT %I CHECK (%s)', chk.tbl, chk.conname, chk.expr);
    END LOOP;

    -- 5. Column defaults and the one column type.
    FOR dflt IN
        SELECT * FROM (VALUES
            ('changelog_release', 'applied_at', 'CURRENT_TIMESTAMP'),
            ('changelog_release', 'applied_by', '''current_user'''),
            ('changelog_release', 'created_at', 'CURRENT_TIMESTAMP'),
            ('changelog_release', 'release_date', 'CURRENT_TIMESTAMP'),
            ('changelog_release', 'highlights_de', NULL),
            ('changelog_release', 'highlights_en', NULL),
            ('changelog_release', 'highlights_zh', NULL),
            ('changelog_release', 'known_issues_de', NULL),
            ('changelog_release', 'known_issues_en', NULL),
            ('changelog_release', 'known_issues_zh', NULL),
            ('choice_group', 'updated_at', NULL),
            ('choice_group_option', 'price_delta', NULL),
            ('choice_group_option', 'updated_at', NULL),
            ('customers', 'created_at', NULL),
            ('employees', 'created_at', NULL),
            ('employees', 'updated_at', NULL),
            ('pfand_type', 'created_at', NULL),
            ('pfand_type', 'updated_at', NULL),
            ('product_choice_group', 'updated_at', NULL),
            ('product_extras_assignment', 'updated_at', NULL),
            ('scheduled_jobs', 'created_at', NULL),
            ('scheduled_jobs', 'updated_at', NULL),
            ('time_approval', 'submitted_at', NULL),
            ('time_entry', 'created_at', NULL),
            ('time_entry', 'updated_at', NULL),
            ('zbon', 'total_promotions', '0'),
            ('zbon_promotion_summary', 'created_at', NULL),
            ('zbon_promotion_summary', 'total_deducted', '0')
        ) AS d(tbl, col, expr)
    LOOP
        CONTINUE WHEN NOT EXISTS (
            SELECT 1 FROM information_schema.columns
             WHERE table_schema = 'public' AND table_name = dflt.tbl AND column_name = dflt.col);
        IF dflt.expr IS NULL THEN
            ddl := ddl || format('ALTER TABLE %I ALTER COLUMN %I DROP DEFAULT', dflt.tbl, dflt.col);
        ELSE
            ddl := ddl || format('ALTER TABLE %I ALTER COLUMN %I SET DEFAULT %s', dflt.tbl, dflt.col, dflt.expr);
        END IF;
    END LOOP;

    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'changelog_release' AND column_name = 'release_version'
                  AND NOT (data_type = 'character varying' AND character_maximum_length = 60)) THEN
        SELECT COUNT(*) INTO hits FROM changelog_release WHERE length(release_version) > 60;
        IF hits > 0 THEN
            problems := problems || format(
                'changelog_release: %s Versionsbezeichnung(en) sind länger als 60 Zeichen', hits);
        ELSE
            ddl := ddl || 'ALTER TABLE changelog_release ALTER COLUMN release_version TYPE VARCHAR(60)'::TEXT;
        END IF;
    END IF;

    -- Refuse before anything is changed, naming every conflict.
    IF cardinality(problems) > 0 THEN
        RAISE EXCEPTION 'V142 Schemaabgleich: Das Update wurde angehalten, es wurde nichts geändert. % Konflikt(e): %. Bitte den Support kontaktieren und die betroffenen Zeilen nicht von Hand ändern oder löschen; nach der Klärung läuft das Update beim nächsten Start erneut.',
                        cardinality(problems), array_to_string(problems, '; ');
    END IF;

    FOREACH stmt IN ARRAY ddl LOOP
        EXECUTE stmt;
    END LOOP;
    RAISE NOTICE 'V142 aligned the schema with a fresh install: % statement(s)', cardinality(ddl);
END $$;
