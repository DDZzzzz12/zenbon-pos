-- The fresh-install PostgreSQL schema: the complete schema as of the version in the header below, applied to an
-- empty database in one go (FlywayConfig.baselineAtLatest then creates flyway_schema_history at that version).
-- No rows (the seeds stay in SchemaManager). Not a Flyway migration. Originally generated, now maintained by
-- hand: edit it together with every new migration V{N} and bump the version header (see pos-server/CLAUDE.md,
-- "Schema baseline is maintained by hand"). Guards: PostgresBaselineVersionTest, PostgresBaselineTest,
-- FreshVsUpgradedSchemaParityTest. The SQLite counterpart is frozen at version 142 (test resource sqlite-baseline/schema-v142.sql)
-- plus the step files in db/sqlite-migration/; this file is not frozen.
-- schema-version: 142

CREATE TABLE IF NOT EXISTS location_types (id BIGSERIAL PRIMARY KEY, "name" VARCHAR(100) NOT NULL, english_name VARCHAR(100) NOT NULL, chinese_name VARCHAR(100) NOT NULL, is_virtual BOOLEAN DEFAULT FALSE NOT NULL, is_takeaway BOOLEAN DEFAULT FALSE NOT NULL, sort_order INT DEFAULT 0 NOT NULL, is_system BOOLEAN DEFAULT FALSE NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS room_element (element_id BIGSERIAL PRIMARY KEY, element_type VARCHAR(50) NOT NULL, position_x REAL NOT NULL, position_y REAL NOT NULL, width REAL NOT NULL, height REAL NOT NULL, rotation REAL DEFAULT 0.0 NOT NULL, location_type_id BIGINT NOT NULL, metadata TEXT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT fk_room_element_location_type_id__id FOREIGN KEY (location_type_id) REFERENCES location_types(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS employee_info (employee_info_id SERIAL PRIMARY KEY, employee_id uuid NOT NULL, first_name VARCHAR(100) NOT NULL, last_name VARCHAR(100) NOT NULL, email VARCHAR(100) NULL, phone_number VARCHAR(20) NULL, date_of_birth DATE NULL, street VARCHAR(200) NULL, city VARCHAR(100) NULL, "state" VARCHAR(50) NULL, zip_code VARCHAR(20) NULL, country VARCHAR(50) DEFAULT 'DE' NULL, hire_date DATE NULL, job_title VARCHAR(100) NULL, hourly_rate DECIMAL(10, 2) NULL, salary DECIMAL(12, 2) NULL, contracted_hours DECIMAL(5, 2) NULL, contracted_hours_period VARCHAR(10) DEFAULT 'WEEKLY' NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);

ALTER TABLE employee_info ADD CONSTRAINT employee_info_employee_id_unique UNIQUE (employee_id);

ALTER TABLE employee_info ADD CONSTRAINT employee_info_email_unique UNIQUE (email);

CREATE TABLE IF NOT EXISTS cost_center (id uuid PRIMARY KEY, code VARCHAR(20) NOT NULL, "name" VARCHAR(100) NOT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL);

ALTER TABLE cost_center ADD CONSTRAINT cost_center_code_unique UNIQUE (code);

CREATE TABLE IF NOT EXISTS employees (employee_id uuid PRIMARY KEY, username VARCHAR(50) NOT NULL, password_hash VARCHAR(255) NOT NULL, employee_number VARCHAR(20) NOT NULL, employment_status VARCHAR(50) DEFAULT 'ACTIVE' NOT NULL, info_id INT NULL, "role" VARCHAR(50) NOT NULL, pin VARCHAR(10) NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, last_login TIMESTAMP NULL, notes TEXT NULL, language_preference VARCHAR(10) DEFAULT 'DE' NOT NULL, training_mode BOOLEAN DEFAULT FALSE NOT NULL, default_cost_center_id uuid NULL, personnel_number VARCHAR(20) NULL, in_rotation_pool BOOLEAN DEFAULT FALSE NOT NULL);

ALTER TABLE employees ADD CONSTRAINT employees_username_unique UNIQUE (username);

ALTER TABLE employees ADD CONSTRAINT employees_employee_number_unique UNIQUE (employee_number);

CREATE TABLE IF NOT EXISTS documents (id BIGSERIAL PRIMARY KEY, filename VARCHAR(255) NOT NULL, file_type VARCHAR(50) NOT NULL, file_path VARCHAR(512) NOT NULL, file_size BIGINT NOT NULL, uploaded_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL, uploaded_by uuid NOT NULL, metadata_json TEXT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, content_hash VARCHAR(64) NOT NULL, ocr_text TEXT NULL, media_type VARCHAR(50) DEFAULT 'application/pdf' NOT NULL, processing_status VARCHAR(20) DEFAULT 'NONE' NOT NULL, processing_retry_count INT DEFAULT 0 NOT NULL, processing_error TEXT NULL, processing_started_at BIGINT NULL);

CREATE INDEX documents_file_type ON documents (file_type);

CREATE INDEX documents_uploaded_at ON documents (uploaded_at);

CREATE INDEX documents_is_active ON documents (is_active);

CREATE INDEX documents_uploaded_by ON documents (uploaded_by);

CREATE INDEX documents_content_hash ON documents (content_hash);

CREATE INDEX documents_media_type ON documents (media_type);

CREATE INDEX documents_file_type_uploaded_at ON documents (file_type, uploaded_at);

CREATE INDEX idx_documents_processing_status_uploaded_at ON documents (processing_status, uploaded_at);

ALTER TABLE documents ADD CONSTRAINT documents_file_path_unique UNIQUE (file_path);

CREATE TABLE IF NOT EXISTS document_invoice_metadata (id BIGSERIAL PRIMARY KEY, pdf_document_id BIGINT NOT NULL, vendor_name VARCHAR(255) NULL, invoice_number VARCHAR(100) NULL, invoice_date TIMESTAMP NULL, due_date TIMESTAMP NULL, net_amount DECIMAL(15, 2) NULL, gross_amount DECIMAL(15, 2) NULL, tax_amount DECIMAL(15, 2) NULL, tax_rate DECIMAL(5, 2) NULL, currency VARCHAR(3) DEFAULT 'EUR' NOT NULL, iban VARCHAR(34) NULL, payment_reference VARCHAR(255) NULL, supplier_city VARCHAR(100) NULL, vat_id VARCHAR(50) NULL, account_no VARCHAR(20) NULL, bp_account_no VARCHAR(20) NULL, delivery_date TIMESTAMP NULL, booking_text VARCHAR(60) NULL, tax_line_items_json TEXT NULL, line_items_json TEXT NULL, payment_details_json TEXT NULL, discount_terms_json TEXT NULL, invoice_type VARCHAR(30) NULL, drawee_no VARCHAR(100) NULL, order_id VARCHAR(100) NULL, supplier_street VARCHAR(255) NULL, supplier_zip VARCHAR(20) NULL, supplier_country VARCHAR(10) NULL, supplier_phone VARCHAR(50) NULL, supplier_email VARCHAR(255) NULL, ship_to_country VARCHAR(10) NULL, ship_from_country VARCHAR(10) NULL, payment_conditions_text VARCHAR(255) NULL, paid_at TIMESTAMP NULL, payment_dunning_block BOOLEAN DEFAULT FALSE NOT NULL, cost_category_id VARCHAR(20) NULL, cost_category_id2 VARCHAR(20) NULL, cost_amount DECIMAL(15, 2) NULL, exchange_rate DECIMAL(18, 6) NULL, eu_tax_rate DECIMAL(5, 2) NULL, bu_code VARCHAR(10) NULL, type_of_receivable VARCHAR(50) NULL, delivery_date_start TIMESTAMP NULL, delivery_date_end TIMESTAMP NULL, additional_info_json TEXT NULL);

ALTER TABLE document_invoice_metadata ADD CONSTRAINT document_invoice_metadata_pdf_document_id_unique UNIQUE (pdf_document_id);

CREATE TABLE IF NOT EXISTS document_bank_statement_metadata (id BIGSERIAL PRIMARY KEY, pdf_document_id BIGINT NOT NULL, bank_name VARCHAR(255) NULL, bic VARCHAR(11) NULL, iban VARCHAR(34) NULL, account_number VARCHAR(50) NULL, statement_number VARCHAR(50) NULL, statement_date TIMESTAMP NULL, period_start TIMESTAMP NULL, period_end TIMESTAMP NULL, opening_balance DECIMAL(15, 2) NULL, closing_balance DECIMAL(15, 2) NULL, currency VARCHAR(3) DEFAULT 'EUR' NOT NULL, transactions_json TEXT NULL);

ALTER TABLE document_bank_statement_metadata ADD CONSTRAINT document_bank_statement_metadata_pdf_document_id_unique UNIQUE (pdf_document_id);

CREATE TABLE IF NOT EXISTS shop_info (shop_id BIGSERIAL PRIMARY KEY, shop_name VARCHAR(255) NOT NULL, company_name VARCHAR(255) NULL, shop_address VARCHAR(500) NOT NULL, shop_city VARCHAR(100) NOT NULL, zip_code INT NOT NULL, ust_id_nr VARCHAR(15) NULL, shop_country VARCHAR(100) NOT NULL, shop_phone VARCHAR(50) NOT NULL, shop_tax_number VARCHAR(50) NULL, shop_bank_name VARCHAR(50) NULL, shop_bank_bic VARCHAR(50) NULL, shop_bank_iban VARCHAR(50) NULL, shop_email VARCHAR(255) NULL, shop_timezone VARCHAR(50) DEFAULT 'Europe/Berlin' NOT NULL, shop_website VARCHAR(500) NULL, restaurant_mode BOOLEAN DEFAULT TRUE NOT NULL, kiosk_mode BOOLEAN DEFAULT FALSE NOT NULL, logo_url VARCHAR(500) NULL, create_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS business_partner (id BIGSERIAL PRIMARY KEY, shop_id BIGINT NOT NULL, "name" VARCHAR(255) NOT NULL, legal_name VARCHAR(255) NULL, vat_id VARCHAR(50) NULL, tax_number VARCHAR(50) NULL, street VARCHAR(255) NULL, zip VARCHAR(20) NULL, city VARCHAR(100) NULL, country VARCHAR(10) NULL, email VARCHAR(255) NULL, phone VARCHAR(50) NULL, normalized_name VARCHAR(255) NOT NULL, merged_into_partner_id BIGINT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, notes TEXT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL);

CREATE INDEX idx_business_partner_normalized_name ON business_partner (normalized_name);

CREATE INDEX idx_business_partner_vat_id ON business_partner (vat_id);

CREATE INDEX idx_business_partner_shop ON business_partner (shop_id);

CREATE INDEX idx_business_partner_merged_into ON business_partner (merged_into_partner_id);

CREATE TABLE IF NOT EXISTS supplier (id BIGSERIAL PRIMARY KEY, partner_id BIGINT NOT NULL, creditor_no VARCHAR(20) NULL, sepa_creditor_id VARCHAR(35) NULL, default_account_no VARCHAR(20) NULL, default_bu_code VARCHAR(10) NULL, default_cost_center VARCHAR(20) NULL, payment_terms_days INT NULL, is_provisional BOOLEAN DEFAULT FALSE NOT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, notes TEXT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL);

ALTER TABLE supplier ADD CONSTRAINT idx_supplier_partner_unique UNIQUE (partner_id);

CREATE INDEX idx_supplier_is_provisional ON supplier (is_provisional);

CREATE TABLE IF NOT EXISTS supplier_bank_account (id BIGSERIAL PRIMARY KEY, partner_id BIGINT NOT NULL, iban VARCHAR(34) NOT NULL, bic VARCHAR(11) NULL, first_seen_on_invoice_id BIGINT NULL, verified BOOLEAN DEFAULT FALSE NOT NULL);

CREATE INDEX idx_supplier_bank_account_partner ON supplier_bank_account (partner_id);

ALTER TABLE supplier_bank_account ADD CONSTRAINT idx_supplier_bank_account_partner_iban UNIQUE (partner_id, iban);

CREATE INDEX idx_supplier_bank_account_iban ON supplier_bank_account (iban);

CREATE TABLE IF NOT EXISTS contract (id BIGSERIAL PRIMARY KEY, shop_id BIGINT NOT NULL, supplier_id BIGINT NULL, "name" VARCHAR(255) NOT NULL, description TEXT NULL, expected_amount DECIMAL(19, 4) NULL, tolerance_pct DECIMAL(9, 4) NULL, tolerance_abs DECIMAL(19, 4) NULL, "interval" VARCHAR(20) NOT NULL, due_day INT NOT NULL, due_weekday INT NULL, start_date TIMESTAMP NOT NULL, end_date TIMESTAMP NULL, notice_period_days INT NULL, expects_invoice BOOLEAN DEFAULT FALSE NOT NULL, sepa_mandate_id VARCHAR(35) NULL, default_account_no VARCHAR(20) NULL, default_bu_code VARCHAR(10) NULL, default_cost_center VARCHAR(20) NULL, document_id BIGINT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL);

CREATE INDEX idx_contract_shop_id ON contract (shop_id);

CREATE INDEX idx_contract_supplier_id ON contract (supplier_id);

CREATE INDEX idx_contract_is_active ON contract (is_active);

CREATE TABLE IF NOT EXISTS invoice (id BIGSERIAL PRIMARY KEY, source_document_id BIGINT NULL, e_invoice_format VARCHAR(20) NULL, extraction_source VARCHAR(20) DEFAULT 'MANUAL' NOT NULL, invoice_number VARCHAR(100) NULL, issue_date TIMESTAMP NULL, due_date TIMESTAMP NULL, delivery_date TIMESTAMP NULL, currency VARCHAR(3) DEFAULT 'EUR' NOT NULL, invoice_type_code VARCHAR(10) DEFAULT '380' NOT NULL, preceding_invoice_reference VARCHAR(100) NULL, buyer_reference VARCHAR(100) NULL, seller_name VARCHAR(255) NULL, seller_vat_id VARCHAR(50) NULL, seller_tax_number VARCHAR(50) NULL, seller_street VARCHAR(255) NULL, seller_zip VARCHAR(20) NULL, seller_city VARCHAR(100) NULL, seller_country VARCHAR(10) NULL, seller_phone VARCHAR(50) NULL, seller_email VARCHAR(255) NULL, supplier_id BIGINT NULL, contract_id BIGINT NULL, payment_iban VARCHAR(34) NULL, payment_reference VARCHAR(255) NULL, payment_terms_text VARCHAR(255) NULL, line_net_total DECIMAL(19, 4) NULL, tax_exclusive_total DECIMAL(19, 4) NULL, tax_total DECIMAL(19, 4) NULL, tax_inclusive_total DECIMAL(19, 4) NULL, amount_due DECIMAL(19, 4) NULL, open_amount DECIMAL(19, 4) NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL, reviewed_at TIMESTAMP NULL);

CREATE INDEX idx_invoice_invoice_number ON invoice (invoice_number);

CREATE INDEX idx_invoice_issue_date ON invoice (issue_date);

CREATE INDEX idx_invoice_seller_name ON invoice (seller_name);

CREATE INDEX idx_invoice_source_document_id ON invoice (source_document_id);

CREATE INDEX idx_invoice_supplier_id ON invoice (supplier_id);

CREATE INDEX idx_invoice_contract_id ON invoice (contract_id);

CREATE INDEX idx_invoice_reviewed_at ON invoice (reviewed_at);

CREATE INDEX idx_invoice_open_amount ON invoice (open_amount);

CREATE TABLE IF NOT EXISTS invoice_line (id BIGSERIAL PRIMARY KEY, invoice_id BIGINT NOT NULL, line_id VARCHAR(50) NOT NULL, item_name VARCHAR(500) NOT NULL, item_description TEXT NULL, quantity DECIMAL(19, 4) NOT NULL, unit_code VARCHAR(10) NOT NULL, net_unit_price DECIMAL(19, 4) NOT NULL, line_net_amount DECIMAL(19, 4) NOT NULL, vat_category_code VARCHAR(5) NOT NULL, vat_rate DECIMAL(5, 2) NOT NULL, seller_item_id VARCHAR(100) NULL, buyer_item_id VARCHAR(100) NULL, item_standard_id VARCHAR(100) NULL);

CREATE INDEX idx_invoice_line_invoice_id ON invoice_line (invoice_id);

ALTER TABLE invoice_line ADD CONSTRAINT idx_invoice_line_invoice_id_line_id UNIQUE (invoice_id, line_id);

CREATE TABLE IF NOT EXISTS invoice_vat_breakdown (id BIGSERIAL PRIMARY KEY, invoice_id BIGINT NOT NULL, vat_category_code VARCHAR(5) NOT NULL, vat_rate DECIMAL(5, 2) NOT NULL, taxable_amount DECIMAL(19, 4) NOT NULL, vat_amount DECIMAL(19, 4) NOT NULL, exemption_reason_code VARCHAR(50) NULL, exemption_reason_text VARCHAR(500) NULL, description VARCHAR(500) NULL);

CREATE INDEX idx_invoice_vat_breakdown_invoice_id ON invoice_vat_breakdown (invoice_id);

CREATE TABLE IF NOT EXISTS invoice_allowance_charge (id BIGSERIAL PRIMARY KEY, invoice_id BIGINT NOT NULL, is_charge BOOLEAN NOT NULL, amount DECIMAL(19, 4) NOT NULL, base_amount DECIMAL(19, 4) NULL, percentage DECIMAL(5, 2) NULL, reason_code VARCHAR(50) NULL, reason_text VARCHAR(500) NULL, vat_category_code VARCHAR(5) NOT NULL, vat_rate DECIMAL(5, 2) NOT NULL);

CREATE INDEX idx_invoice_allowance_charge_invoice_id ON invoice_allowance_charge (invoice_id);

CREATE TABLE IF NOT EXISTS invoice_booking (id BIGSERIAL PRIMARY KEY, invoice_id BIGINT NOT NULL, account_no VARCHAR(20) NULL, bp_account_no VARCHAR(20) NULL, bu_code VARCHAR(10) NULL, booking_text VARCHAR(60) NULL, cost_category_id VARCHAR(20) NULL, cost_category_id2 VARCHAR(20) NULL, cost_amount DECIMAL(19, 4) NULL, type_of_receivable VARCHAR(50) NULL, payment_dunning_block BOOLEAN DEFAULT FALSE NOT NULL, paid_at TIMESTAMP NULL);

ALTER TABLE invoice_booking ADD CONSTRAINT idx_invoice_booking_invoice_id UNIQUE (invoice_id);

CREATE TABLE IF NOT EXISTS contract_instalment (id BIGSERIAL PRIMARY KEY, contract_id BIGINT NOT NULL, due_date TIMESTAMP NOT NULL, expected_amount DECIMAL(19, 4) NULL, invoice_id BIGINT NULL, status VARCHAR(20) DEFAULT 'OPEN' NOT NULL, open_amount DECIMAL(19, 4) NULL, created_at TIMESTAMP NOT NULL);

ALTER TABLE contract_instalment ADD CONSTRAINT contract_instalment_contract_id_due_date_unique UNIQUE (contract_id, due_date);

CREATE INDEX idx_contract_instalment_due_date ON contract_instalment (due_date);

CREATE INDEX idx_contract_instalment_invoice_id ON contract_instalment (invoice_id);

CREATE TABLE IF NOT EXISTS bank_account (id BIGSERIAL PRIMARY KEY, shop_id BIGINT NOT NULL, iban VARCHAR(34) NOT NULL, bic VARCHAR(11) NULL, bank_name VARCHAR(255) NULL, account_holder VARCHAR(255) NULL, ledger_account VARCHAR(20) NULL, currency VARCHAR(3) DEFAULT 'EUR' NOT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL, CONSTRAINT fk_bank_account_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT);

ALTER TABLE bank_account ADD CONSTRAINT bank_account_iban_unique UNIQUE (iban);

CREATE INDEX idx_bank_account_shop_id ON bank_account (shop_id);

CREATE TABLE IF NOT EXISTS bank_statement (id BIGSERIAL PRIMARY KEY, source_document_id BIGINT NULL, bank_account_id BIGINT NULL, "format" VARCHAR(20) DEFAULT 'manual' NOT NULL, account_iban VARCHAR(34) NULL, account_bic VARCHAR(11) NULL, bank_name VARCHAR(255) NULL, account_number VARCHAR(50) NULL, statement_number VARCHAR(50) NULL, legal_sequence_number VARCHAR(50) NULL, statement_date TIMESTAMP NULL, period_start TIMESTAMP NULL, period_end TIMESTAMP NULL, opening_balance DECIMAL(19, 4) NULL, closing_balance DECIMAL(19, 4) NULL, currency VARCHAR(3) DEFAULT 'EUR' NOT NULL, overlapping_statement_id BIGINT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL);

CREATE INDEX idx_bank_statement_source_document_id ON bank_statement (source_document_id);

CREATE INDEX idx_bank_statement_bank_account_id ON bank_statement (bank_account_id);

CREATE INDEX idx_bank_statement_account_iban ON bank_statement (account_iban);

CREATE INDEX idx_bank_statement_statement_date ON bank_statement (statement_date);

CREATE INDEX idx_bank_statement_overlapping_statement_id ON bank_statement (overlapping_statement_id);

CREATE TABLE IF NOT EXISTS bank_statement_transaction (id BIGSERIAL PRIMARY KEY, statement_id BIGINT NOT NULL, booking_date TIMESTAMP NOT NULL, value_date TIMESTAMP NOT NULL, amount DECIMAL(19, 4) NOT NULL, currency VARCHAR(3) DEFAULT 'EUR' NOT NULL, credit_debit VARCHAR(6) NOT NULL, status VARCHAR(20) NULL, bank_tx_domain VARCHAR(20) NULL, bank_tx_family VARCHAR(20) NULL, bank_tx_subfamily VARCHAR(20) NULL, account_servicer_reference VARCHAR(100) NULL, end_to_end_id VARCHAR(100) NULL, mandate_id VARCHAR(100) NULL, creditor_id VARCHAR(100) NULL, counterparty_name VARCHAR(255) NULL, counterparty_iban VARCHAR(34) NULL, counterparty_bic VARCHAR(11) NULL, remittance_unstructured TEXT NULL, remittance_structured_ref VARCHAR(100) NULL, reversal_indicator BOOLEAN DEFAULT FALSE NOT NULL, reversal_processed_at TIMESTAMP NULL, raw_entry TEXT NULL, open_amount DECIMAL(19, 4) NULL, duplicate_of_transaction_id BIGINT NULL);

CREATE INDEX idx_bank_statement_transaction_statement_id ON bank_statement_transaction (statement_id);

CREATE INDEX idx_bank_statement_transaction_value_date ON bank_statement_transaction (value_date);

CREATE INDEX idx_bank_statement_transaction_counterparty_iban ON bank_statement_transaction (counterparty_iban);

CREATE INDEX idx_bank_statement_transaction_open_amount ON bank_statement_transaction (open_amount);

CREATE INDEX idx_bank_statement_transaction_duplicate_of_transaction_id ON bank_statement_transaction (duplicate_of_transaction_id);

CREATE TABLE IF NOT EXISTS shop_configuration (shop_id BIGINT, "key" VARCHAR(100), "value" JSONB NOT NULL, description TEXT NULL, updated_at TIMESTAMP NULL, CONSTRAINT pk_shop_configuration PRIMARY KEY (shop_id, "key"), CONSTRAINT fk_shop_configuration_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT);

ALTER TABLE shop_configuration ADD CONSTRAINT shop_configuration_shop_id_key_unique UNIQUE (shop_id, "key");

CREATE TABLE IF NOT EXISTS terminals (id BIGSERIAL PRIMARY KEY, device_id VARCHAR(100) NULL, terminal_id VARCHAR(50) NOT NULL, "name" VARCHAR(100) NULL, terminal_brand VARCHAR(100) NULL, terminal_model VARCHAR(100) NULL, terminal_serial_nr VARCHAR(100) NULL, terminal_sw_brand VARCHAR(100) DEFAULT 'POS-KMP' NOT NULL, terminal_sw_version VARCHAR(50) NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, tse_client_registered BOOLEAN DEFAULT FALSE NOT NULL, "role" VARCHAR(40) DEFAULT 'CASHIER' NOT NULL, client_kind VARCHAR(10) DEFAULT 'NATIVE' NOT NULL, fiscal BOOLEAN DEFAULT TRUE NOT NULL, device_token_hash VARCHAR(128) NULL, device_token_expires_at TIMESTAMP NULL, bound_at TIMESTAMP NULL, "location" VARCHAR(150) NULL, display_config TEXT NULL, shop_info_id BIGINT NULL, registered_at TIMESTAMP NOT NULL, last_seen_at TIMESTAMP NOT NULL, CONSTRAINT fk_terminals_shop_info_id__shop_id FOREIGN KEY (shop_info_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT);

ALTER TABLE terminals ADD CONSTRAINT terminals_device_id_unique UNIQUE (device_id);

ALTER TABLE terminals ADD CONSTRAINT uq_terminals_terminal_id UNIQUE (terminal_id);

CREATE TABLE IF NOT EXISTS terminal_pairing_codes (id BIGSERIAL PRIMARY KEY, terminal_id BIGINT NOT NULL, code VARCHAR(12) NOT NULL, expires_at TIMESTAMP NOT NULL, consumed_at TIMESTAMP NULL, admin_session_epoch BIGINT NULL, register_tse_client BOOLEAN DEFAULT FALSE NOT NULL, created_at TIMESTAMP NOT NULL, CONSTRAINT fk_terminal_pairing_codes_terminal_id__id FOREIGN KEY (terminal_id) REFERENCES terminals(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE INDEX idx_terminal_pairing_codes_code ON terminal_pairing_codes (code);

CREATE TABLE IF NOT EXISTS work_schedules (id uuid PRIMARY KEY, employee_id uuid NOT NULL, day_of_week INT NOT NULL, start_time VARCHAR(5) NOT NULL, end_time VARCHAR(5) NOT NULL, break_duration INT DEFAULT 30 NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS refresh_tokens (id uuid PRIMARY KEY, jti VARCHAR(36) NOT NULL, token_hash VARCHAR(64) NOT NULL, employee_id uuid NOT NULL, device_id VARCHAR(255) NOT NULL, issued_at TIMESTAMP NOT NULL, expires_at TIMESTAMP NOT NULL, revoked_at TIMESTAMP NULL, replaced_by_jti VARCHAR(36) NULL, last_used_at TIMESTAMP NULL);

ALTER TABLE refresh_tokens ADD CONSTRAINT ux_refresh_tokens_jti UNIQUE (jti);

CREATE INDEX ix_refresh_tokens_employee ON refresh_tokens (employee_id);

CREATE INDEX ix_refresh_tokens_expires ON refresh_tokens (expires_at);

CREATE TABLE IF NOT EXISTS permission_group (id SERIAL PRIMARY KEY, code VARCHAR(50) NOT NULL, "name" VARCHAR(100) NOT NULL, description VARCHAR(500) NULL, is_system BOOLEAN NOT NULL, is_deletable BOOLEAN NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);

ALTER TABLE permission_group ADD CONSTRAINT permission_group_code_key UNIQUE (code);

CREATE TABLE IF NOT EXISTS permission_group_capability (group_id INT, capability VARCHAR(64), CONSTRAINT permission_group_capability_pkey PRIMARY KEY (group_id, capability), CONSTRAINT fk_permission_group_capability_group_id__id FOREIGN KEY (group_id) REFERENCES permission_group(id) ON DELETE CASCADE ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS employee_permission_group (employee_id uuid PRIMARY KEY, group_id INT NOT NULL);

CREATE TABLE IF NOT EXISTS export_definition (id BIGSERIAL PRIMARY KEY, shop_id BIGINT NOT NULL, "name" VARCHAR(100) NOT NULL, subject_key VARCHAR(100) NOT NULL, created_by_employee_id VARCHAR(100) NULL, date_from TIMESTAMP NULL, date_to TIMESTAMP NULL, enabled_toggles TEXT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL, CONSTRAINT fk_export_definition_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE INDEX idx_export_definition_shop ON export_definition (shop_id);

CREATE TABLE IF NOT EXISTS export_definition_field (id BIGSERIAL PRIMARY KEY, definition_id BIGINT NOT NULL, field_key VARCHAR(100) NOT NULL, "position" INT NOT NULL, heading VARCHAR(100) NOT NULL, CONSTRAINT fk_export_definition_field_definition_id__id FOREIGN KEY (definition_id) REFERENCES export_definition(id) ON DELETE CASCADE ON UPDATE RESTRICT);

CREATE INDEX idx_export_definition_field_definition ON export_definition_field (definition_id);

CREATE TABLE IF NOT EXISTS r_table (table_id BIGSERIAL PRIMARY KEY, table_number VARCHAR(10) NOT NULL, seats INT NULL, location_type_id BIGINT NOT NULL, table_status VARCHAR(50) DEFAULT 'FREE' NOT NULL, created_at TIMESTAMP NOT NULL, current_table_session_id BIGINT NULL, position_x REAL NULL, position_y REAL NULL, rotation REAL NULL, width REAL NULL, height REAL NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, assignment_priority INT DEFAULT 0 NOT NULL, is_system BOOLEAN DEFAULT FALSE NOT NULL);

ALTER TABLE r_table ADD CONSTRAINT r_table_table_number_unique UNIQUE (table_number);

CREATE TABLE IF NOT EXISTS zbon (zbon_id BIGSERIAL PRIMARY KEY, shop_info_id BIGINT NOT NULL, employee_id uuid NOT NULL, start_time TIMESTAMP NOT NULL, end_time TIMESTAMP NOT NULL, cancelled_amount DECIMAL(19, 4) NOT NULL, total_discounts DECIMAL(19, 4) DEFAULT 0 NOT NULL, total_promotions DECIMAL(19, 4) DEFAULT 0 NOT NULL, total_pos_revenue DECIMAL(19, 4) NOT NULL, total_receivable_cleared DECIMAL(19, 4) DEFAULT 0 NOT NULL, admin_tip_revenue DECIMAL(19, 4) DEFAULT 0 NOT NULL, opening_balance DECIMAL(19, 4) NOT NULL, expenses DECIMAL(19, 4) NOT NULL, cash_revenue DECIMAL(19, 4) NOT NULL, closing_balance DECIMAL(19, 4) NOT NULL, created_at TIMESTAMP NOT NULL, training_revenue DECIMAL(19, 4) DEFAULT 0 NOT NULL, training_bill_count INT DEFAULT 0 NOT NULL, refund_amount DECIMAL(19, 4) DEFAULT 0 NOT NULL, storno_bill_count INT DEFAULT 0 NOT NULL, rebook_storno_count INT DEFAULT 0 NOT NULL, rebook_storno_amount DECIMAL(19, 4) DEFAULT 0 NOT NULL, zbon_nummer BIGINT DEFAULT 0 NOT NULL, stamm_name VARCHAR(255) NULL, stamm_strasse VARCHAR(500) NULL, stamm_plz VARCHAR(10) NULL, stamm_ort VARCHAR(100) NULL, stamm_land VARCHAR(100) NULL, stamm_stnr VARCHAR(50) NULL, stamm_ustid VARCHAR(15) NULL, stamm_kasse_snapshot_at TIMESTAMP NULL, stamm_kasse_brand VARCHAR(50) NULL, stamm_kasse_modell VARCHAR(50) NULL, stamm_kasse_sw_brand VARCHAR(50) NULL, stamm_kasse_sw_version VARCHAR(50) NULL);

ALTER TABLE zbon ADD CONSTRAINT uq_zbon_shop_nummer UNIQUE (shop_info_id, zbon_nummer);

CREATE TABLE IF NOT EXISTS tse_transaction (id BIGSERIAL PRIMARY KEY, tse_serial_number VARCHAR(100) NULL, transaction_number BIGINT NULL, process_type VARCHAR(100) NULL, process_data_hash TEXT NULL, signature VARCHAR(1000) NULL, start_time TIMESTAMP NULL, end_time TIMESTAMP NULL, client_id VARCHAR(100) NULL, tse_mode VARCHAR(20) DEFAULT 'SIMULATION' NOT NULL, reference_id VARCHAR(100) NULL, entity_type VARCHAR(30) NULL, exported_file_reference VARCHAR(500) NULL, tse_timestamp BIGINT NULL, tse_start_timestamp BIGINT NULL, signature_counter BIGINT NULL, signature_algorithm VARCHAR(100) NULL, log_time_format VARCHAR(31) NULL, public_key TEXT NULL, certificate TEXT NULL, "state" VARCHAR(16) DEFAULT 'FINISHED' NOT NULL, superseded_by_id BIGINT NULL, tse_serial_hex VARCHAR(100) NULL);

ALTER TABLE tse_transaction ADD CONSTRAINT tse_transaction_serial_number_unique UNIQUE (tse_serial_number, transaction_number);

ALTER TABLE tse_transaction ADD CONSTRAINT idx_tse_tx_serial_hex_tanr UNIQUE (tse_serial_hex, transaction_number);

CREATE UNIQUE INDEX tse_transaction_one_live_per_vorgang ON tse_transaction (reference_id, entity_type) WHERE (tse_transaction."state" <> 'SUPERSEDED') AND (tse_transaction.reference_id IS NOT NULL) AND (tse_transaction.entity_type IS NOT NULL);

CREATE INDEX idx_tse_transaction_reference ON tse_transaction (reference_id, entity_type);

CREATE INDEX idx_tse_tx_start_time ON tse_transaction (start_time);

CREATE TABLE IF NOT EXISTS customers (customer_id uuid PRIMARY KEY, customer_number VARCHAR(20) NOT NULL, first_name VARCHAR(100) NOT NULL, last_name VARCHAR(100) NOT NULL, email VARCHAR(255) NULL, phone VARCHAR(20) NULL, notes TEXT NULL, marketing_consent BOOLEAN DEFAULT FALSE NOT NULL, data_processing_consent BOOLEAN DEFAULT TRUE NOT NULL, last_purchase_at TIMESTAMP NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);

ALTER TABLE customers ADD CONSTRAINT customers_customer_number_unique UNIQUE (customer_number);

ALTER TABLE customers ADD CONSTRAINT customers_email_unique UNIQUE (email);

ALTER TABLE customers ADD CONSTRAINT customers_phone_unique UNIQUE (phone);

CREATE TABLE IF NOT EXISTS customer_addresses (address_id uuid PRIMARY KEY, customer_id uuid NOT NULL, address_type VARCHAR(20) DEFAULT 'delivery' NOT NULL, is_default BOOLEAN DEFAULT FALSE NOT NULL, street VARCHAR(255) NOT NULL, house_number VARCHAR(10) NOT NULL, apartment VARCHAR(50) NULL, postal_code VARCHAR(10) NOT NULL, city VARCHAR(100) NOT NULL, "state" VARCHAR(100) NULL, country VARCHAR(100) DEFAULT 'Germany' NOT NULL, additional_info TEXT NULL, latitude DECIMAL(10, 8) NULL, longitude DECIMAL(11, 8) NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT fk_customer_addresses_customer_id__customer_id FOREIGN KEY (customer_id) REFERENCES customers(customer_id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS table_session (table_session_id BIGSERIAL PRIMARY KEY, table_id BIGINT NOT NULL, employee_id uuid NOT NULL, start_time TIMESTAMP NOT NULL, end_time TIMESTAMP NULL, completed BOOLEAN DEFAULT FALSE NOT NULL, zbon_id BIGINT NULL, note VARCHAR(500) NULL, session_type VARCHAR(20) DEFAULT 'DINING' NOT NULL, tse_transaction_id BIGINT NULL, is_training BOOLEAN DEFAULT FALSE NOT NULL, delivery BOOLEAN DEFAULT FALSE NOT NULL, customer_id uuid NULL, delivery_address_id uuid NULL, delivery_phone_number VARCHAR(20) NULL);

CREATE INDEX idx_table_session_table_completed ON table_session (table_id, completed);

CREATE INDEX idx_table_session_employee ON table_session (employee_id);

CREATE INDEX idx_table_session_start_time ON table_session (start_time);

CREATE TABLE IF NOT EXISTS debtor (id BIGSERIAL PRIMARY KEY, shop_id BIGINT NOT NULL, partner_id BIGINT NOT NULL, customer_id uuid NULL, debtor_no VARCHAR(20) NULL, default_revenue_account_no VARCHAR(20) NULL, default_bu_code VARCHAR(10) NULL, payment_terms_days INT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, notes TEXT NULL, einvoice_format VARCHAR(20) DEFAULT 'NONE' NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL);

CREATE INDEX idx_debtor_shop_id ON debtor (shop_id);

ALTER TABLE debtor ADD CONSTRAINT idx_debtor_partner_unique UNIQUE (partner_id);

CREATE INDEX idx_debtor_debtor_no ON debtor (debtor_no);

CREATE INDEX idx_debtor_customer_id ON debtor (customer_id);

CREATE TABLE IF NOT EXISTS reservations (id BIGSERIAL PRIMARY KEY, customer_id uuid NULL, guest_name VARCHAR(100) NOT NULL, guest_phone VARCHAR(20) NULL, party_size INT NOT NULL, reservation_date DATE NOT NULL, reservation_time TIME NOT NULL, duration_minutes INT NULL, status VARCHAR(20) DEFAULT 'CONFIRMED' NOT NULL, notes VARCHAR(500) NULL, created_by uuid NOT NULL, updated_by uuid NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, table_groups INT DEFAULT 1 NOT NULL, max_tables_per_group INT NULL, location_preference VARCHAR(20) NULL);

CREATE TABLE IF NOT EXISTS reservation_rules (id BIGSERIAL PRIMARY KEY, rule_date DATE NOT NULL, rule_type VARCHAR(20) NOT NULL, duration_minutes INT NULL, time_slots TEXT NULL, start_time TIME NULL, end_time TIME NULL, created_at TIMESTAMP NOT NULL);

ALTER TABLE reservation_rules ADD CONSTRAINT reservation_rules_rule_date_unique UNIQUE (rule_date);

CREATE TABLE IF NOT EXISTS reservation_table_assignments (id BIGSERIAL PRIMARY KEY, reservation_id BIGINT NOT NULL, table_id BIGINT NOT NULL, group_number INT NOT NULL, assigned_by uuid NOT NULL, assigned_at TIMESTAMP NOT NULL);

ALTER TABLE reservation_table_assignments ADD CONSTRAINT uq_reservation_table UNIQUE (reservation_id, table_id);

CREATE INDEX idx_rta_reservation ON reservation_table_assignments (reservation_id);

CREATE INDEX idx_rta_table ON reservation_table_assignments (table_id);

CREATE TABLE IF NOT EXISTS opening_hours (id BIGSERIAL PRIMARY KEY, day_of_week INT NOT NULL, open_time TIME NOT NULL, close_time TIME NOT NULL, is_closed BOOLEAN DEFAULT FALSE NOT NULL, shop_id BIGINT NOT NULL, created_at TIMESTAMP NOT NULL, CONSTRAINT fk_opening_hours_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS opening_hours_override (id BIGSERIAL PRIMARY KEY, override_date DATE NOT NULL, open_time TIME NULL, close_time TIME NULL, is_closed BOOLEAN DEFAULT FALSE NOT NULL, reason VARCHAR(200) NULL, shop_id BIGINT NOT NULL, created_at TIMESTAMP NOT NULL, CONSTRAINT fk_opening_hours_override_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT);

ALTER TABLE opening_hours_override ADD CONSTRAINT opening_hours_override_override_date_shop_id_unique UNIQUE (override_date, shop_id);

CREATE TABLE IF NOT EXISTS combinable_tables (table_a_id BIGINT, table_b_id BIGINT, CONSTRAINT pk_combinable_tables PRIMARY KEY (table_a_id, table_b_id));

CREATE TABLE IF NOT EXISTS product_category (id SERIAL PRIMARY KEY, "name" VARCHAR(100) NOT NULL, en_name VARCHAR(100) NULL, ch_name VARCHAR(100) NULL, description TEXT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, sort_position DECIMAL(8, 5) NOT NULL, updated_at TIMESTAMP NOT NULL, visibility VARCHAR(50) DEFAULT 'EVERYWHERE' NOT NULL);

ALTER TABLE product_category ADD CONSTRAINT product_category_name_unique UNIQUE ("name");

CREATE TABLE IF NOT EXISTS pfand_type (id BIGSERIAL PRIMARY KEY, "name" VARCHAR(60) NOT NULL, deposit_value DECIMAL(12, 4) NOT NULL, vat_class VARCHAR(2) DEFAULT 'A' NOT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS product (id BIGSERIAL PRIMARY KEY, product_number VARCHAR(100) NOT NULL, "name" VARCHAR(100) NOT NULL, en_name VARCHAR(100) NULL, ch_name VARCHAR(100) NULL, description TEXT NULL, price DECIMAL(19, 4) NOT NULL, category_id INT NOT NULL, product_type VARCHAR(50) NOT NULL, product_code VARCHAR(100) NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, updated_at TIMESTAMP NOT NULL, is_deposit BOOLEAN DEFAULT FALSE NOT NULL, is_deposit_return BOOLEAN DEFAULT FALSE NOT NULL, allow_custom_price BOOLEAN DEFAULT FALSE NOT NULL, image_url VARCHAR(500) NULL, pfand_type_id BIGINT NULL, CONSTRAINT fk_product_category_id__id FOREIGN KEY (category_id) REFERENCES product_category(id) ON DELETE RESTRICT ON UPDATE RESTRICT, CONSTRAINT fk_product_pfand_type_id__id FOREIGN KEY (pfand_type_id) REFERENCES pfand_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

ALTER TABLE product ADD CONSTRAINT product_product_number_unique UNIQUE (product_number);

ALTER TABLE product ADD CONSTRAINT product_product_code_unique UNIQUE (product_code);

CREATE INDEX idx_product_category_active ON product (category_id, is_active);

CREATE TABLE IF NOT EXISTS product_extras (id SERIAL PRIMARY KEY, "name" VARCHAR(255) NOT NULL, en_name VARCHAR(255) NULL, ch_name VARCHAR(255) NULL, price DECIMAL(19, 4) NOT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, updated_at TIMESTAMP NOT NULL, linked_product_id BIGINT NULL, CONSTRAINT fk_product_extras_linked_product_id__id FOREIGN KEY (linked_product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS product_extras_assignment (product_id BIGINT, extras_id INT, updated_at TIMESTAMP NOT NULL, CONSTRAINT pk_product_extras_assignment PRIMARY KEY (product_id, extras_id), CONSTRAINT fk_product_extras_assignment_product_id__id FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT, CONSTRAINT fk_product_extras_assignment_extras_id__id FOREIGN KEY (extras_id) REFERENCES product_extras(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS choice_group (id SERIAL PRIMARY KEY, "name" VARCHAR(255) NOT NULL, en_name VARCHAR(255) NULL, ch_name VARCHAR(255) NULL, min_selections INT DEFAULT 0 NOT NULL, max_selections INT DEFAULT 1 NOT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, updated_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS choice_group_option (group_id INT, option_id INT, price_delta DECIMAL(19, 4) NOT NULL, sort_position INT DEFAULT 0 NOT NULL, is_default BOOLEAN DEFAULT FALSE NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT choice_group_option_pkey PRIMARY KEY (group_id, option_id), CONSTRAINT fk_choice_group_option_group_id__id FOREIGN KEY (group_id) REFERENCES choice_group(id) ON DELETE RESTRICT ON UPDATE RESTRICT, CONSTRAINT fk_choice_group_option_option_id__id FOREIGN KEY (option_id) REFERENCES product_extras(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE INDEX idx_cgo_group ON choice_group_option (group_id);

CREATE INDEX idx_cgo_option ON choice_group_option (option_id);

CREATE TABLE IF NOT EXISTS favourite_product (id BIGSERIAL PRIMARY KEY, product_id BIGINT NOT NULL, sorting_position INT NOT NULL, order_count BIGINT DEFAULT 0 NOT NULL, total_revenue DECIMAL(19, 4) DEFAULT 0 NOT NULL, last_period_count BIGINT DEFAULT 0 NOT NULL, last_period_revenue DECIMAL(19, 4) DEFAULT 0 NOT NULL, calculated_at VARCHAR(50) NULL, period_days INT DEFAULT 30 NOT NULL, CONSTRAINT fk_favourite_product_product_id__id FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS product_choice_group (product_id BIGINT, group_id INT, sort_position INT DEFAULT 0 NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT product_choice_group_pkey PRIMARY KEY (product_id, group_id), CONSTRAINT fk_product_choice_group_product_id__id FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT, CONSTRAINT fk_product_choice_group_group_id__id FOREIGN KEY (group_id) REFERENCES choice_group(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE INDEX idx_pcg_product ON product_choice_group (product_id);

CREATE INDEX idx_pcg_group ON product_choice_group (group_id);

CREATE TABLE IF NOT EXISTS vat (id VARCHAR(10) PRIMARY KEY, vat_class VARCHAR(50) NOT NULL, vat_rate DECIMAL(5, 4) NOT NULL);

ALTER TABLE vat ADD CONSTRAINT vat_vat_class_unique UNIQUE (vat_class);

CREATE TABLE IF NOT EXISTS t_order (id BIGSERIAL PRIMARY KEY, order_number VARCHAR(100) NOT NULL, employee_id uuid NOT NULL, table_session_id BIGINT NOT NULL, order_status VARCHAR(50) NOT NULL, order_time TIMESTAMP NOT NULL, order_total DECIMAL(19, 4) NOT NULL, tse_transaction_id BIGINT NULL, zbon_id BIGINT NULL, tse_signing_status VARCHAR(20) DEFAULT 'PENDING' NOT NULL, is_training BOOLEAN DEFAULT FALSE NOT NULL, terminal_id BIGINT NULL);

ALTER TABLE t_order ADD CONSTRAINT t_order_order_number_unique UNIQUE (order_number);

CREATE INDEX idx_order_table_session ON t_order (table_session_id);

CREATE INDEX idx_order_employee ON t_order (employee_id);

CREATE INDEX idx_t_order_zbon_id ON t_order (zbon_id);

CREATE TABLE IF NOT EXISTS order_number_sequence (id BIGSERIAL PRIMARY KEY, prefix VARCHAR(10) NOT NULL, next_value BIGINT NOT NULL);

ALTER TABLE order_number_sequence ADD CONSTRAINT order_number_sequence_prefix_unique UNIQUE (prefix);

CREATE TABLE IF NOT EXISTS bill (id BIGSERIAL PRIMARY KEY, employee_id uuid NOT NULL, tip_recipient VARCHAR(50) DEFAULT 'EMPLOYEE' NOT NULL, table_session BIGINT NOT NULL, bill_number VARCHAR(100) NOT NULL, bill_amount DECIMAL(19, 4) NOT NULL, discount_amount DECIMAL(19, 4) DEFAULT 0 NOT NULL, promotion_amount DECIMAL(19, 4) DEFAULT 0 NOT NULL, paid_amount DECIMAL(19, 4) NOT NULL, tips DECIMAL(19, 4) DEFAULT 0 NOT NULL, start_time TIMESTAMP NOT NULL, end_time TIMESTAMP NOT NULL, deleting_reason VARCHAR(10000) NULL, tse_transaction_id BIGINT NULL, deleted_bill_id BIGINT NULL, storno_reason VARCHAR(32) NULL, rebooks_bill_id BIGINT NULL, zbon_id BIGINT NULL, tse_signing_status VARCHAR(20) DEFAULT 'PENDING' NOT NULL, is_training BOOLEAN DEFAULT FALSE NOT NULL, terminal_id BIGINT NULL, clears_sales_invoice_id BIGINT NULL);

ALTER TABLE bill ADD CONSTRAINT bill_bill_number_unique UNIQUE (bill_number);

CREATE INDEX idx_bill_end_time ON bill (end_time);

CREATE INDEX idx_bill_employee_end_time ON bill (employee_id, end_time);

CREATE INDEX idx_bill_table_session ON bill (table_session);

CREATE INDEX idx_bill_zbon_id ON bill (zbon_id);

CREATE INDEX idx_bill_deleted_bill_id ON bill (deleted_bill_id);

CREATE INDEX idx_bill_clears_sales_invoice_id ON bill (clears_sales_invoice_id);

CREATE INDEX idx_bill_rebooks_bill_id ON bill (rebooks_bill_id);

CREATE TABLE IF NOT EXISTS t_order_item (id BIGSERIAL PRIMARY KEY, orders_id BIGINT NULL, table_session_id BIGINT NOT NULL, bill_id BIGINT NULL, product_id BIGINT NOT NULL, unit_price DECIMAL(19, 4) NOT NULL, final_price DECIMAL(19, 4) DEFAULT 0 NOT NULL, item_status VARCHAR(50) NOT NULL, vat_id VARCHAR(10) NOT NULL, discount DECIMAL(4, 2) DEFAULT 1.0 NOT NULL, custom_price BOOLEAN DEFAULT FALSE NOT NULL, take_away BOOLEAN NOT NULL, transferred BOOLEAN DEFAULT FALSE NOT NULL, side_notes VARCHAR(10000) NULL, duplicated_from_bill_id BIGINT NULL, "timestamp" TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL);

CREATE INDEX idx_order_item_session_status ON t_order_item (table_session_id, item_status);

CREATE INDEX idx_order_item_orders_id ON t_order_item (orders_id);

CREATE INDEX idx_order_item_product_id ON t_order_item (product_id);

CREATE INDEX idx_order_item_bill_id ON t_order_item (bill_id);

CREATE TABLE IF NOT EXISTS cancellation (id BIGSERIAL PRIMARY KEY, order_item_id BIGINT NOT NULL, reason VARCHAR(500) NULL, user_mapping_id uuid NOT NULL, created_at TIMESTAMP NOT NULL, zbon_id BIGINT NULL, tse_transaction_id BIGINT NULL, tse_signing_status VARCHAR(20) DEFAULT 'PENDING' NOT NULL, is_training BOOLEAN DEFAULT FALSE NOT NULL, batch_id VARCHAR(36) NULL);

CREATE INDEX idx_cancellation_created_at ON cancellation (created_at);

CREATE INDEX idx_cancellation_batch_id ON cancellation (batch_id);

CREATE TABLE IF NOT EXISTS item_transfer (id BIGSERIAL PRIMARY KEY, order_item_id BIGINT NULL, order_item_ids JSONB NULL, employee_id uuid NOT NULL, from_table_id BIGINT NOT NULL, to_table_id BIGINT NOT NULL, transfer_time TIMESTAMP NOT NULL, reason VARCHAR(500) NULL, CONSTRAINT item_transfer_shape_chk CHECK ((order_item_id IS NULL) <> (order_item_ids IS NULL)));

CREATE INDEX idx_item_transfer_transfer_time ON item_transfer (transfer_time);

CREATE TABLE IF NOT EXISTS item_extras (id BIGSERIAL PRIMARY KEY, order_item_id BIGINT NOT NULL, product_extras_id INT NULL, option_name_snapshot VARCHAR(255) DEFAULT '' NOT NULL, price_delta_snapshot DECIMAL(19, 4) DEFAULT 0 NOT NULL, group_name_snapshot VARCHAR(255) NULL, quantity INT DEFAULT 1 NOT NULL, group_id INT NULL);

CREATE INDEX idx_item_extras_order_item ON item_extras (order_item_id);

CREATE INDEX idx_item_extras_group ON item_extras (group_id);

CREATE TABLE IF NOT EXISTS voucher (id BIGSERIAL PRIMARY KEY, order_item_id BIGINT NOT NULL, voucher_number VARCHAR(50) NOT NULL, original_value DECIMAL(10, 2) NOT NULL, remaining_value DECIMAL(10, 2) NOT NULL, created_at TIMESTAMP NOT NULL, fully_redeemed_at TIMESTAMP NULL, zbon_id BIGINT NULL, status VARCHAR(20) DEFAULT 'ACTIVE' NOT NULL, invalidation_reason VARCHAR(1000) NULL, invalidated_at TIMESTAMP NULL, invalidation_source VARCHAR(30) NULL);

ALTER TABLE voucher ADD CONSTRAINT voucher_voucher_number_unique UNIQUE (voucher_number);

CREATE TABLE IF NOT EXISTS payment_type (id BIGSERIAL PRIMARY KEY, "name" VARCHAR(100) NOT NULL, en_name VARCHAR(100) NULL, ch_name VARCHAR(100) NULL, is_cash BOOLEAN DEFAULT FALSE NOT NULL, is_voucher BOOLEAN DEFAULT FALSE NOT NULL, creates_receivable BOOLEAN DEFAULT FALSE NOT NULL, is_active BOOLEAN NOT NULL, updated_at TIMESTAMP NOT NULL);

ALTER TABLE payment_type ADD CONSTRAINT payment_type_name_unique UNIQUE ("name");

CREATE TABLE IF NOT EXISTS payment (id BIGSERIAL PRIMARY KEY, bill_id BIGINT NOT NULL, payment_type_id BIGINT NOT NULL, amount DECIMAL(19, 4) NOT NULL, payment_status VARCHAR(50) NOT NULL, payment_time TIMESTAMP NOT NULL, refunded_bill_id BIGINT NULL, currency VARCHAR(10) NOT NULL, creates_receivable BOOLEAN DEFAULT FALSE NOT NULL, refund_time TIMESTAMP NULL, transaction_id VARCHAR(255) NULL);

CREATE INDEX idx_payment_bill_id ON payment (bill_id);

CREATE INDEX idx_payment_payment_type_id ON payment (payment_type_id);

CREATE INDEX idx_payment_refunded_bill_id ON payment (refunded_bill_id);

CREATE TABLE IF NOT EXISTS voucher_redeem (id BIGSERIAL PRIMARY KEY, voucher_id BIGINT NULL, payment_id BIGINT NOT NULL, redeem_amount DECIMAL(10, 2) NOT NULL, redeemed_at TIMESTAMP NOT NULL, voucher_type VARCHAR(40) NOT NULL, voucher_number VARCHAR(50) NOT NULL, zbon_id BIGINT NULL, reversed_by_bill_id BIGINT NULL);

CREATE INDEX idx_voucher_redeem_reversed_by_bill_id ON voucher_redeem (reversed_by_bill_id);

CREATE TABLE IF NOT EXISTS bill_number_sequence (id BIGSERIAL PRIMARY KEY, period VARCHAR(4) NOT NULL, next_value BIGINT NOT NULL);

ALTER TABLE bill_number_sequence ADD CONSTRAINT bill_number_sequence_period_unique UNIQUE (period);

CREATE TABLE IF NOT EXISTS bill_vat_detail (id BIGSERIAL PRIMARY KEY, bill_id BIGINT NOT NULL, vat_id VARCHAR(10) NOT NULL, vat_amount DECIMAL(19, 4) NOT NULL, net_amount DECIMAL(19, 4) NOT NULL, total_amount DECIMAL(19, 4) NOT NULL);

CREATE TABLE IF NOT EXISTS sales_invoice (id BIGSERIAL PRIMARY KEY, shop_id BIGINT NOT NULL, invoice_number VARCHAR(50) NULL, status VARCHAR(20) DEFAULT 'DRAFT' NOT NULL, revenue_origin VARCHAR(20) NOT NULL, invoice_type_code VARCHAR(10) DEFAULT '380' NOT NULL, preceding_sales_invoice_id BIGINT NULL, bill_id BIGINT NULL, debtor_id BIGINT NULL, buyer_name VARCHAR(255) NOT NULL, buyer_vat_id VARCHAR(50) NULL, buyer_street VARCHAR(255) NULL, buyer_zip VARCHAR(20) NULL, buyer_city VARCHAR(100) NULL, buyer_country VARCHAR(10) NULL, buyer_email VARCHAR(255) NULL, seller_name VARCHAR(255) NULL, seller_vat_id VARCHAR(50) NULL, seller_tax_number VARCHAR(50) NULL, seller_street VARCHAR(255) NULL, seller_zip VARCHAR(20) NULL, seller_city VARCHAR(100) NULL, seller_country VARCHAR(10) NULL, issue_date TIMESTAMP NOT NULL, service_date TIMESTAMP NOT NULL, due_date TIMESTAMP NULL, currency VARCHAR(3) DEFAULT 'EUR' NOT NULL, line_net_total DECIMAL(19, 4) NULL, allowance_total DECIMAL(19, 4) NULL, charge_total DECIMAL(19, 4) NULL, tax_exclusive_total DECIMAL(19, 4) NULL, tax_total DECIMAL(19, 4) NULL, tax_inclusive_total DECIMAL(19, 4) NULL, prepaid_amount DECIMAL(19, 4) NULL, amount_due DECIMAL(19, 4) NULL, open_amount DECIMAL(19, 4) NULL, payment_terms_text VARCHAR(255) NULL, payment_reference VARCHAR(255) NULL, notes TEXT NULL, tse_serial_number VARCHAR(100) NULL, tse_transaction_number BIGINT NULL, tse_signature_counter BIGINT NULL, tse_signature VARCHAR(1000) NULL, tse_signature_algorithm VARCHAR(100) NULL, tse_log_time_format VARCHAR(31) NULL, tse_process_type VARCHAR(100) NULL, tse_start_time TIMESTAMP NULL, tse_end_time TIMESTAMP NULL, tse_timestamp BIGINT NULL, tse_start_timestamp BIGINT NULL, tse_qr_code_payload TEXT NULL, issued_at TIMESTAMP NULL, issued_by uuid NULL, cancelled_at TIMESTAMP NULL, cancelled_by uuid NULL, cancellation_reason VARCHAR(500) NULL, document_id BIGINT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NULL);

ALTER TABLE sales_invoice ADD CONSTRAINT sales_invoice_invoice_number_unique UNIQUE (invoice_number);

CREATE INDEX idx_sales_invoice_shop_id ON sales_invoice (shop_id);

CREATE INDEX idx_sales_invoice_status ON sales_invoice (status);

CREATE INDEX idx_sales_invoice_bill_id ON sales_invoice (bill_id);

CREATE INDEX idx_sales_invoice_debtor_id ON sales_invoice (debtor_id);

CREATE INDEX idx_sales_invoice_issue_date ON sales_invoice (issue_date);

CREATE INDEX idx_sales_invoice_open_amount ON sales_invoice (open_amount);

CREATE UNIQUE INDEX sales_invoice_one_live_per_bill ON sales_invoice (bill_id) WHERE (sales_invoice.bill_id IS NOT NULL) AND (sales_invoice.status <> 'CANCELLED');

CREATE TABLE IF NOT EXISTS sales_invoice_line (id BIGSERIAL PRIMARY KEY, sales_invoice_id BIGINT NOT NULL, line_no INT NOT NULL, item_name VARCHAR(500) NOT NULL, item_description TEXT NULL, quantity DECIMAL(19, 4) NOT NULL, unit_code VARCHAR(10) DEFAULT 'C62' NOT NULL, net_unit_price DECIMAL(19, 4) NOT NULL, line_net_amount DECIMAL(19, 4) NOT NULL, vat_rate DECIMAL(5, 2) NOT NULL, vat_category_code VARCHAR(5) DEFAULT 'S' NOT NULL, vat_amount DECIMAL(19, 4) NOT NULL, line_gross_amount DECIMAL(19, 4) NOT NULL, gross_unit_price DECIMAL(19, 4) DEFAULT 0 NOT NULL, source_order_item_id BIGINT NULL);

CREATE INDEX idx_sales_invoice_line_invoice_id ON sales_invoice_line (sales_invoice_id);

ALTER TABLE sales_invoice_line ADD CONSTRAINT sales_invoice_line_no_unique UNIQUE (sales_invoice_id, line_no);

CREATE TABLE IF NOT EXISTS sales_invoice_vat_breakdown (id BIGSERIAL PRIMARY KEY, sales_invoice_id BIGINT NOT NULL, vat_category_code VARCHAR(5) NOT NULL, vat_rate DECIMAL(5, 2) NOT NULL, taxable_amount DECIMAL(19, 4) NOT NULL, vat_amount DECIMAL(19, 4) NOT NULL, exemption_reason_text VARCHAR(500) NULL);

CREATE INDEX idx_sales_invoice_vat_invoice_id ON sales_invoice_vat_breakdown (sales_invoice_id);

CREATE TABLE IF NOT EXISTS sales_invoice_booking (id BIGSERIAL PRIMARY KEY, sales_invoice_id BIGINT NOT NULL, bp_account_no VARCHAR(20) NULL, revenue_account_no VARCHAR(20) NULL, bu_code VARCHAR(10) NULL, cost_center VARCHAR(20) NULL, booking_text VARCHAR(255) NULL, posted_at TIMESTAMP NULL);

ALTER TABLE sales_invoice_booking ADD CONSTRAINT sales_invoice_booking_invoice_unique UNIQUE (sales_invoice_id);

CREATE TABLE IF NOT EXISTS ar_number_sequence (id BIGSERIAL PRIMARY KEY, prefix VARCHAR(10) NOT NULL, "year" INT NOT NULL, next_value BIGINT NOT NULL);

ALTER TABLE ar_number_sequence ADD CONSTRAINT ar_number_sequence_prefix_year_unique UNIQUE (prefix, "year");

CREATE TABLE IF NOT EXISTS promotion (id BIGSERIAL PRIMARY KEY, "name" VARCHAR(200) NOT NULL, description VARCHAR(1000) NULL, discount_type VARCHAR(20) NOT NULL, discount_value DECIMAL(19, 4) NOT NULL, scope VARCHAR(20) NOT NULL, target_product_id BIGINT NULL, is_multi_use BOOLEAN DEFAULT FALSE NOT NULL, combinable BOOLEAN DEFAULT TRUE NOT NULL, valid_from TIMESTAMP NOT NULL, valid_until TIMESTAMP NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, created_by uuid NOT NULL, created_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS bill_promotion (id BIGSERIAL PRIMARY KEY, bill_id BIGINT NOT NULL, promotion_id BIGINT NOT NULL, order_item_id BIGINT NULL, deducted_amount DECIMAL(19, 4) NOT NULL, applied_by uuid NOT NULL, applied_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS sales_invoice_allowance_charge (id BIGSERIAL PRIMARY KEY, sales_invoice_id BIGINT NOT NULL, "position" INT NOT NULL, is_charge BOOLEAN NOT NULL, amount DECIMAL(19, 4) NOT NULL, base_amount DECIMAL(19, 4) NULL, percentage DECIMAL(5, 2) NULL, vat_category_code VARCHAR(5) NOT NULL, vat_rate DECIMAL(5, 2) NOT NULL, vat_amount DECIMAL(19, 4) NOT NULL, gross_amount DECIMAL(19, 4) NOT NULL, reason_text VARCHAR(500) NULL, reason_code VARCHAR(10) NULL, bill_promotion_id BIGINT NULL);

CREATE INDEX idx_sales_invoice_allowance_charge_invoice_id ON sales_invoice_allowance_charge (sales_invoice_id);

ALTER TABLE sales_invoice_allowance_charge ADD CONSTRAINT sales_invoice_allowance_charge_position_unique UNIQUE (sales_invoice_id, "position");

CREATE TABLE IF NOT EXISTS printer_setup (id BIGSERIAL PRIMARY KEY, printer_type VARCHAR(50) NOT NULL, printer_name VARCHAR(255) NULL, printer_ip VARCHAR(500) NULL, printer_port INT NULL, default_printer BOOLEAN NULL, ipp_document_format VARCHAR(20) NULL);

CREATE TABLE IF NOT EXISTS printer_location (id BIGSERIAL PRIMARY KEY, printer_location VARCHAR(255) NOT NULL, print_bill BOOLEAN NOT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, "language" VARCHAR(20) DEFAULT 'GERMAN' NOT NULL, beep_mode VARCHAR(20) DEFAULT 'DISABLED' NOT NULL, printer_setup_id BIGINT NOT NULL, CONSTRAINT fk_printer_location_printer_setup_id__id FOREIGN KEY (printer_setup_id) REFERENCES printer_setup(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

ALTER TABLE printer_location ADD CONSTRAINT printer_location_printer_location_unique UNIQUE (printer_location);

ALTER TABLE printer_location ADD CONSTRAINT printer_location_printer_setup_id_unique UNIQUE (printer_setup_id);

CREATE TABLE IF NOT EXISTS product_category_printer_location (product_category_id INT, printer_location_id BIGINT, CONSTRAINT pk_product_category_printer_location PRIMARY KEY (product_category_id, printer_location_id), CONSTRAINT fk_product_category_printer_location_product_category_id__id FOREIGN KEY (product_category_id) REFERENCES product_category(id) ON DELETE RESTRICT ON UPDATE RESTRICT, CONSTRAINT fk_product_category_printer_location_printer_location_id__id FOREIGN KEY (printer_location_id) REFERENCES printer_location(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS print_job_history (id BIGSERIAL PRIMARY KEY, print_type VARCHAR(20) NOT NULL, printer_type VARCHAR(20) NOT NULL, document_id VARCHAR(100) NOT NULL, status VARCHAR(20) NOT NULL, error_message TEXT NULL, printed_at TIMESTAMP NOT NULL, printed_by VARCHAR(100) NOT NULL, printer_location_id BIGINT NULL, CONSTRAINT fk_print_job_history_printer_location_id__id FOREIGN KEY (printer_location_id) REFERENCES printer_location(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE INDEX print_job_history_document_id ON print_job_history (document_id);

CREATE INDEX print_job_history_printed_at ON print_job_history (printed_at);

CREATE INDEX print_job_history_status ON print_job_history (status);

CREATE INDEX print_job_history_printer_location_id ON print_job_history (printer_location_id);

CREATE TABLE IF NOT EXISTS entry_log (id BIGSERIAL PRIMARY KEY, "type" VARCHAR(50) NOT NULL, operation VARCHAR(50) NOT NULL, entity_id VARCHAR(50) NOT NULL, entity_name VARCHAR(50) NOT NULL, message VARCHAR(500) NULL, employee_id uuid NULL, created_at TIMESTAMP NOT NULL);

CREATE INDEX idx_entry_log_created_at ON entry_log (created_at);

CREATE INDEX idx_entry_log_type_op_created ON entry_log ("type", operation, created_at);

CREATE INDEX idx_entry_log_entity_id ON entry_log (entity_id);

CREATE TABLE IF NOT EXISTS transaction_audit_log (id BIGSERIAL PRIMARY KEY, transaction_id VARCHAR(100) NOT NULL, employee_id VARCHAR(100) NOT NULL, employee_number VARCHAR(50) NOT NULL, authorization_type VARCHAR(50) NOT NULL, authorizing_manager_id VARCHAR(100) NULL, authorizing_manager_name VARCHAR(255) NULL, operation VARCHAR(100) NOT NULL, entity_type VARCHAR(50) NOT NULL, entity_id VARCHAR(50) NOT NULL, entity_name VARCHAR(255) NULL, before_state TEXT NULL, after_state TEXT NULL, changes_summary TEXT NULL, device_id VARCHAR(100) NULL, ip_address VARCHAR(50) NULL, reason TEXT NULL, amount_impact DECIMAL(10, 2) NULL, currency_code VARCHAR(3) DEFAULT 'EUR' NOT NULL, metadata TEXT NULL, "timestamp" VARCHAR(50) NOT NULL, fiscal_record_id VARCHAR(100) NULL, trace_id VARCHAR(64) NULL, created_at VARCHAR(50) NOT NULL);

ALTER TABLE transaction_audit_log ADD CONSTRAINT transaction_audit_log_transaction_id_unique UNIQUE (transaction_id);

CREATE INDEX transaction_audit_log_employee_id ON transaction_audit_log (employee_id);

CREATE INDEX transaction_audit_log_authorizing_manager_id ON transaction_audit_log (authorizing_manager_id);

CREATE INDEX transaction_audit_log_operation ON transaction_audit_log (operation);

CREATE INDEX transaction_audit_log_entity_type ON transaction_audit_log (entity_type);

CREATE INDEX transaction_audit_log_entity_id ON transaction_audit_log (entity_id);

CREATE INDEX transaction_audit_log_device_id ON transaction_audit_log (device_id);

CREATE INDEX transaction_audit_log_timestamp ON transaction_audit_log ("timestamp");

CREATE INDEX idx_transaction_audit_log_trace_id ON transaction_audit_log (trace_id);

CREATE TABLE IF NOT EXISTS tse_signing_queue (id BIGSERIAL PRIMARY KEY, reference_id VARCHAR(100) NOT NULL, open_tse_transaction_number BIGINT NULL, entity_type VARCHAR(20) NOT NULL, process_type VARCHAR(50) NOT NULL, process_data TEXT NOT NULL, client_id VARCHAR(100) NOT NULL, signing_status VARCHAR(20) DEFAULT 'PENDING' NOT NULL, retry_count INT DEFAULT 0 NOT NULL, max_retries INT DEFAULT 10 NOT NULL, last_error TEXT NULL, last_error_code VARCHAR(50) NULL, created_at TIMESTAMP NOT NULL, last_attempt_at TIMESTAMP NULL, signed_at TIMESTAMP NULL, next_retry_at TIMESTAMP NULL, priority INT DEFAULT 5 NOT NULL, tse_transaction_id BIGINT NULL, CONSTRAINT fk_tse_signing_queue_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE INDEX idx_tse_queue_status_retry ON tse_signing_queue (signing_status, next_retry_at);

CREATE TABLE IF NOT EXISTS tse_late_signing (id BIGSERIAL PRIMARY KEY, entity_type VARCHAR(20) NOT NULL, reference_id VARCHAR(100) NOT NULL, queued_at TIMESTAMP NOT NULL, reason_code VARCHAR(50) NOT NULL, reason_text VARCHAR(500) NOT NULL, signed_at TIMESTAMP NULL, tse_transaction_id BIGINT NULL, abandoned_at TIMESTAMP NULL, failed_at TIMESTAMP NULL, CONSTRAINT fk_tse_late_signing_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

ALTER TABLE tse_late_signing ADD CONSTRAINT uq_tse_late_signing_ref UNIQUE (entity_type, reference_id);

CREATE TABLE IF NOT EXISTS tse_explanation (id BIGSERIAL PRIMARY KEY, tse_serial_hex VARCHAR(100) NOT NULL, tanr_from BIGINT NOT NULL, tanr_to BIGINT NOT NULL, category VARCHAR(40) NOT NULL, "text" VARCHAR(2000) NOT NULL, "source" VARCHAR(10) NOT NULL, created_at TIMESTAMP NOT NULL, created_by_employee_id VARCHAR(100) NULL, supersedes_id BIGINT NULL);

CREATE INDEX idx_tse_explanation_serial_range ON tse_explanation (tse_serial_hex, tanr_from, tanr_to);

CREATE UNIQUE INDEX tse_explanation_one_correction_per_entry ON tse_explanation (supersedes_id) WHERE tse_explanation.supersedes_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS tse_export_archive (id BIGSERIAL PRIMARY KEY, file_name VARCHAR(255) NOT NULL, file_path VARCHAR(1024) NOT NULL, tse_serial_hex VARCHAR(100) NOT NULL, tanr_from BIGINT NULL, tanr_to BIGINT NULL, signature_counter_from BIGINT NULL, signature_counter_to BIGINT NULL, log_time_from BIGINT NULL, log_time_to BIGINT NULL, size_bytes BIGINT NOT NULL, sha256 VARCHAR(64) NOT NULL, origin VARCHAR(20) NOT NULL, created_at TIMESTAMP NOT NULL, created_by_employee_id VARCHAR(100) NULL);

ALTER TABLE tse_export_archive ADD CONSTRAINT tse_export_archive_sha256_unique UNIQUE (sha256);

CREATE INDEX idx_tse_export_archive_serial_tanr ON tse_export_archive (tse_serial_hex, tanr_from, tanr_to);

CREATE TABLE IF NOT EXISTS zbon_stamm_terminals (id BIGSERIAL PRIMARY KEY, zbon_id BIGINT NOT NULL, terminal_id VARCHAR(50) NOT NULL, terminal_brand VARCHAR(50) NULL, terminal_modell VARCHAR(50) NULL, terminal_seriennr VARCHAR(70) NULL, terminal_sw_brand VARCHAR(50) NOT NULL, terminal_sw_version VARCHAR(50) NULL);

CREATE INDEX zbon_stamm_terminals_zbon_id ON zbon_stamm_terminals (zbon_id);

CREATE TABLE IF NOT EXISTS tax_group (id BIGSERIAL PRIMARY KEY, vat_id VARCHAR(10) NOT NULL, net_amount DECIMAL(19, 4) NOT NULL, tax_amount DECIMAL(19, 4) NOT NULL, gross_amount DECIMAL(19, 4) NOT NULL, zbon_id BIGINT NOT NULL);

CREATE TABLE IF NOT EXISTS zbon_payment_summary (id BIGSERIAL PRIMARY KEY, zbon_id BIGINT NOT NULL, payment_type_name BIGINT NOT NULL, currency VARCHAR(3) NOT NULL, amount DECIMAL(19, 4) NOT NULL);

CREATE TABLE IF NOT EXISTS employee_zbon_summary (id BIGSERIAL PRIMARY KEY, z_bon_id BIGINT NOT NULL, employee_id uuid NOT NULL, tips DECIMAL(19, 4) NOT NULL, total_revenue DECIMAL(19, 4) NOT NULL, created_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS employee_zbon_payment_breakdown (id BIGSERIAL PRIMARY KEY, employee_zbon_summary_id BIGINT NOT NULL, payment_type_id BIGINT NOT NULL, currency VARCHAR(3) NOT NULL, amount DECIMAL(19, 4) NOT NULL);

CREATE TABLE IF NOT EXISTS zbon_promotion_summary (id BIGSERIAL PRIMARY KEY, zbon_id BIGINT NOT NULL, promotion_id BIGINT NOT NULL, promotion_name VARCHAR(200) NOT NULL, discount_type VARCHAR(20) NOT NULL, times_applied INT DEFAULT 0 NOT NULL, total_deducted DECIMAL(19, 4) DEFAULT 0 NOT NULL, created_at TIMESTAMP NOT NULL);

CREATE INDEX idx_zbon_promotion_zbon_id ON zbon_promotion_summary (zbon_id);

CREATE TABLE IF NOT EXISTS cash_book (id BIGSERIAL PRIMARY KEY, shop_id BIGINT NOT NULL, "name" VARCHAR(60) NOT NULL, is_fiscal BOOLEAN NOT NULL, datev_account VARCHAR(5) NOT NULL, kost1 VARCHAR(36) NULL, kost2 VARCHAR(36) NULL, close_interval VARCHAR(20) DEFAULT 'MANUAL' NOT NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, sort_order INT DEFAULT 0 NOT NULL, signing_terminal_id BIGINT NULL, created_at TIMESTAMP NOT NULL, CONSTRAINT fk_cash_book_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT, CONSTRAINT fk_cash_book_signing_terminal FOREIGN KEY (signing_terminal_id) REFERENCES terminals(id) ON DELETE SET NULL ON UPDATE RESTRICT);

CREATE INDEX idx_cash_book_shop ON cash_book (shop_id);

CREATE UNIQUE INDEX idx_cash_book_one_fiscal_per_shop ON cash_book (shop_id) WHERE cash_book.is_fiscal;

CREATE TABLE IF NOT EXISTS kassenbuch_header (id BIGSERIAL PRIMARY KEY, shop_id BIGINT NOT NULL, cash_book_id BIGINT NOT NULL, counterparty_book_id BIGINT NULL, transfer_id VARCHAR(36) NULL, employee_id uuid NOT NULL, entry_type VARCHAR(50) NOT NULL, beleg_nr VARCHAR(20) NOT NULL, beleg_datum VARCHAR(10) NOT NULL, belegtext VARCHAR(60) NOT NULL, waehrung VARCHAR(3) DEFAULT 'EUR' NOT NULL, bu VARCHAR(4) NULL, gegenkonto VARCHAR(5) NULL, kost1 VARCHAR(36) NULL, kost2 VARCHAR(36) NULL, nachricht VARCHAR(120) NULL, late_booking_reason VARCHAR(500) NULL, total_amount DECIMAL(19, 4) NOT NULL, current_balance DECIMAL(19, 4) NOT NULL, tse_transaction_id BIGINT NULL, zbon_id BIGINT NULL, tse_signing_status VARCHAR(20) DEFAULT 'PENDING' NOT NULL, linked_document_id BIGINT NULL, corrects_header_id BIGINT NULL, correction_role VARCHAR(20) NULL, is_locked BOOLEAN DEFAULT FALSE NOT NULL, is_zbon_aggregate BOOLEAN DEFAULT FALSE NOT NULL, created_at TIMESTAMP NOT NULL);

ALTER TABLE kassenbuch_header ADD CONSTRAINT kassenbuch_header_linked_document_id_unique UNIQUE (linked_document_id);

CREATE INDEX kassenbuch_header_shop_id ON kassenbuch_header (shop_id);

CREATE INDEX kassenbuch_header_beleg_nr ON kassenbuch_header (beleg_nr);

CREATE INDEX kassenbuch_header_created_at ON kassenbuch_header (created_at);

CREATE INDEX kassenbuch_header_employee_id ON kassenbuch_header (employee_id);

CREATE INDEX idx_kassenbuch_header_cash_book ON kassenbuch_header (cash_book_id);

CREATE INDEX idx_kassenbuch_header_transfer ON kassenbuch_header (transfer_id);

CREATE INDEX idx_kassenbuch_header_corrects_header_id ON kassenbuch_header (corrects_header_id);

ALTER TABLE kassenbuch_header ADD CONSTRAINT uq_kassenbuch_header_cash_book_beleg_nr UNIQUE (cash_book_id, beleg_nr);

CREATE TABLE IF NOT EXISTS cash_book_close (id BIGSERIAL PRIMARY KEY, cash_book_id BIGINT NOT NULL, period_start DATE NOT NULL, period_end DATE NOT NULL, book_balance DECIMAL(19, 4) NOT NULL, counted_balance DECIMAL(19, 4) NOT NULL, difference DECIMAL(19, 4) NOT NULL, difference_header_id BIGINT NULL, closed_by uuid NOT NULL, closed_at TIMESTAMP NOT NULL, notes VARCHAR(500) NULL);

CREATE INDEX idx_cash_book_close_book ON cash_book_close (cash_book_id, period_end DESC);

CREATE TABLE IF NOT EXISTS kassenbuch_line_item (id BIGSERIAL PRIMARY KEY, header_id BIGINT NOT NULL, line_number INT NOT NULL, vorz_betrag DECIMAL(12, 2) NOT NULL, ust_satz VARCHAR(5) NULL, belegtext VARCHAR(60) NULL, kostmenge DECIMAL(16, 4) NULL, skonto DECIMAL(10, 2) NULL, sub_balance DECIMAL(19, 4) NOT NULL, kind VARCHAR(30) DEFAULT 'STANDARD' NOT NULL, payment_type_id BIGINT NULL);

ALTER TABLE kassenbuch_line_item ADD CONSTRAINT kassenbuch_line_item_header_id_line_number_unique UNIQUE (header_id, line_number);

CREATE INDEX kassenbuch_line_item_header_id ON kassenbuch_line_item (header_id);

CREATE TABLE IF NOT EXISTS employee_tip_payout (id BIGSERIAL PRIMARY KEY, zbon_id BIGINT NOT NULL, employee_id uuid NOT NULL, kassenbuch_header_id BIGINT NULL, "method" VARCHAR(16) DEFAULT 'CASH' NOT NULL, amount DECIMAL(19, 4) NOT NULL, created_by_employee_id uuid NOT NULL, created_at TIMESTAMP NOT NULL, reverses_payout_id BIGINT NULL, CONSTRAINT employee_tip_payout_method_entry CHECK (("method" = 'CASH') = (kassenbuch_header_id IS NOT NULL)));

ALTER TABLE employee_tip_payout ADD CONSTRAINT employee_tip_payout_kassenbuch_header_id_unique UNIQUE (kassenbuch_header_id);

ALTER TABLE employee_tip_payout ADD CONSTRAINT employee_tip_payout_reverses_payout_id_unique UNIQUE (reverses_payout_id);

CREATE INDEX employee_tip_payout_zbon_id_employee_id ON employee_tip_payout (zbon_id, employee_id);

CREATE TABLE IF NOT EXISTS document_links (id BIGSERIAL PRIMARY KEY, document_id BIGINT NOT NULL, bank_statement_document_id BIGINT NOT NULL, linked_by VARCHAR(100) NOT NULL, linked_at TIMESTAMP NOT NULL, notes TEXT NULL);

ALTER TABLE document_links ADD CONSTRAINT document_links_document_id_bank_statement_document_id_unique UNIQUE (document_id, bank_statement_document_id);

CREATE INDEX document_links_document_id ON document_links (document_id);

CREATE INDEX document_links_bank_statement_document_id ON document_links (bank_statement_document_id);

CREATE INDEX document_links_linked_by ON document_links (linked_by);

CREATE INDEX document_links_linked_at ON document_links (linked_at);

CREATE TABLE IF NOT EXISTS payment_allocation (id BIGSERIAL PRIMARY KEY, source_kind VARCHAR(20) NOT NULL, bank_transaction_id BIGINT NULL, kassenbuch_header_id BIGINT NULL, bill_id BIGINT NULL, target_kind VARCHAR(30) NOT NULL, invoice_id BIGINT NULL, sales_invoice_id BIGINT NULL, contract_instalment_id BIGINT NULL, counter_kassenbuch_header_id BIGINT NULL, counter_bank_account_id BIGINT NULL, amount DECIMAL(19, 4) NOT NULL, account_no VARCHAR(20) NULL, booking_text VARCHAR(60) NULL, matched_by VARCHAR(20) NOT NULL, matched_signal VARCHAR(40) NULL, rule_id BIGINT NULL, confidence DECIMAL(5, 4) NULL, note TEXT NULL, created_at TIMESTAMP NOT NULL, created_by VARCHAR(64) NULL);

CREATE INDEX idx_payment_allocation_bank_transaction_id ON payment_allocation (bank_transaction_id);

CREATE INDEX idx_payment_allocation_kassenbuch_header_id ON payment_allocation (kassenbuch_header_id);

CREATE INDEX idx_payment_allocation_invoice_id ON payment_allocation (invoice_id);

CREATE INDEX idx_payment_allocation_contract_instalment_id ON payment_allocation (contract_instalment_id);

CREATE INDEX idx_payment_allocation_sales_invoice_id ON payment_allocation (sales_invoice_id);

CREATE INDEX idx_payment_allocation_bill_id ON payment_allocation (bill_id);

CREATE TABLE IF NOT EXISTS wage_type (id uuid PRIMARY KEY, code INT NOT NULL, "name" VARCHAR(100) NOT NULL, description VARCHAR(255) NULL, is_default BOOLEAN DEFAULT FALSE NOT NULL);

ALTER TABLE wage_type ADD CONSTRAINT wage_type_code_unique UNIQUE (code);

CREATE TABLE IF NOT EXISTS time_entry (id uuid PRIMARY KEY, employee_id uuid NOT NULL, "date" DATE NOT NULL, clock_in TIMESTAMP NOT NULL, clock_out TIMESTAMP NULL, manual_entry BOOLEAN DEFAULT FALSE NOT NULL, cost_center_id uuid NULL, "comment" TEXT NULL, status VARCHAR(20) DEFAULT 'DRAFT' NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS time_break (id uuid PRIMARY KEY, time_entry_id uuid NOT NULL, break_start TIMESTAMP NOT NULL, break_end TIMESTAMP NULL);

CREATE TABLE IF NOT EXISTS time_approval (id uuid PRIMARY KEY, employee_id uuid NOT NULL, approved_by uuid NULL, period_year INT NOT NULL, period_month INT NOT NULL, submitted_at TIMESTAMP NOT NULL, approved_at TIMESTAMP NULL, status VARCHAR(20) DEFAULT 'SUBMITTED' NOT NULL, rejection_reason TEXT NULL);

ALTER TABLE time_approval ADD CONSTRAINT uq_approval_employee_period UNIQUE (employee_id, period_year, period_month);

CREATE TABLE IF NOT EXISTS scheduled_jobs (id uuid PRIMARY KEY, "name" TEXT NOT NULL, "type" TEXT NOT NULL, enabled BOOLEAN DEFAULT TRUE NOT NULL, frequency TEXT NOT NULL, time_of_day TEXT NOT NULL, day_of_week INT NULL, day_of_month INT NULL, parameters_json TEXT DEFAULT '{}' NOT NULL, timezone TEXT DEFAULT 'Europe/Berlin' NOT NULL, next_run_at TIMESTAMP NOT NULL, last_run_at TIMESTAMP NULL, last_status TEXT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL);

CREATE TABLE IF NOT EXISTS job_executions (id uuid PRIMARY KEY, job_id uuid NOT NULL, started_at TIMESTAMP NOT NULL, finished_at TIMESTAMP NULL, status TEXT NOT NULL, trigger_source TEXT NOT NULL, result_message TEXT NULL, error_message TEXT NULL, CONSTRAINT fk_job_executions_job_id__id FOREIGN KEY (job_id) REFERENCES scheduled_jobs(id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS update_settings (id SMALLINT DEFAULT 1 PRIMARY KEY, channel TEXT DEFAULT 'PUBLIC' NOT NULL, api_base_url TEXT DEFAULT 'https://api.github.com' NOT NULL, auto_apply BOOLEAN DEFAULT FALSE NOT NULL, token_ciphertext TEXT NULL, token_nonce TEXT NULL, token_set_at TIMESTAMP WITH TIME ZONE NULL, last_checked_at TIMESTAMP WITH TIME ZONE NULL, last_check_outcome TEXT NULL, last_blocked_reason TEXT NULL, available_version TEXT NULL, available_notes TEXT NULL, available_asset_id BIGINT NULL, staged_path TEXT NULL, updated_at TIMESTAMP WITH TIME ZONE DEFAULT now() NOT NULL, CONSTRAINT update_settings_singleton_chk CHECK (id = 1), CONSTRAINT update_settings_token_pair_chk CHECK ((token_ciphertext IS NULL) = (token_nonce IS NULL)));

CREATE TABLE IF NOT EXISTS issue_report_settings (id SMALLINT DEFAULT 1 PRIMARY KEY, "owner" TEXT NULL, repo TEXT NULL, api_base_url TEXT DEFAULT 'https://api.github.com' NOT NULL, is_public BOOLEAN NULL, use_update_token BOOLEAN DEFAULT FALSE NOT NULL, token_ciphertext TEXT NULL, token_nonce TEXT NULL, token_set_at TIMESTAMP WITH TIME ZONE NULL, updated_at TIMESTAMP WITH TIME ZONE DEFAULT now() NOT NULL, CONSTRAINT issue_report_settings_singleton_chk CHECK (id = 1), CONSTRAINT issue_report_settings_token_pair_chk CHECK (((token_ciphertext IS NULL) AND (token_nonce IS NULL) AND (token_set_at IS NULL)) OR ((token_ciphertext IS NOT NULL) AND (token_nonce IS NOT NULL) AND (token_set_at IS NOT NULL))));

CREATE TABLE IF NOT EXISTS card_terminal (id BIGSERIAL PRIMARY KEY, "name" VARCHAR(100) NOT NULL, host VARCHAR(255) NOT NULL, port INT DEFAULT 20007 NOT NULL, "password" VARCHAR(20) DEFAULT '000000' NOT NULL, terminal_id VARCHAR(50) NULL, software_version VARCHAR(50) NULL, is_active BOOLEAN DEFAULT TRUE NOT NULL, is_connected BOOLEAN DEFAULT FALSE NOT NULL, is_busy BOOLEAN DEFAULT FALSE NOT NULL, shop_info_id BIGINT NOT NULL, created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, CONSTRAINT fk_card_terminal_shop_info_id__shop_id FOREIGN KEY (shop_info_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT);

CREATE TABLE IF NOT EXISTS card_transaction (id BIGSERIAL PRIMARY KEY, payment_id BIGINT NULL, card_terminal_id BIGINT NOT NULL, trace_number VARCHAR(50) NOT NULL, receipt_number VARCHAR(50) NULL, amount_cents BIGINT NOT NULL, currency VARCHAR(3) DEFAULT 'EUR' NOT NULL, card_type INT NULL, card_type_name VARCHAR(100) NULL, pan_last4 VARCHAR(4) NULL, expiry_date VARCHAR(4) NULL, aid VARCHAR(50) NULL, payment_type VARCHAR(20) NOT NULL, result_code INT DEFAULT 0 NOT NULL, receipt_text_merchant TEXT NULL, receipt_text_customer TEXT NULL, transaction_time TIMESTAMP NOT NULL, created_at TIMESTAMP NOT NULL);

CREATE INDEX idx_card_tx_payment_id ON card_transaction (payment_id);

CREATE INDEX idx_card_tx_terminal_time ON card_transaction (card_terminal_id, transaction_time);

CREATE TABLE IF NOT EXISTS card_settlement (id BIGSERIAL PRIMARY KEY, card_terminal_id BIGINT NOT NULL, zbon_id BIGINT NULL, settlement_time TIMESTAMP NOT NULL, success BOOLEAN NOT NULL, result_code INT DEFAULT 0 NOT NULL, receipt_text TEXT NULL, total_amount_cents BIGINT DEFAULT 0 NOT NULL, total_transaction_count INT DEFAULT 0 NOT NULL, created_at TIMESTAMP NOT NULL);

CREATE INDEX idx_card_settlement_terminal ON card_settlement (card_terminal_id);

CREATE INDEX idx_card_settlement_zbon ON card_settlement (zbon_id);

CREATE TABLE IF NOT EXISTS card_settlement_detail (id BIGSERIAL PRIMARY KEY, card_settlement_id BIGINT NOT NULL, card_type INT NOT NULL, card_type_name VARCHAR(100) NOT NULL, transaction_count INT DEFAULT 0 NOT NULL, total_amount_cents BIGINT DEFAULT 0 NOT NULL);

CREATE TABLE IF NOT EXISTS datev_export_log (id BIGSERIAL PRIMARY KEY, export_type VARCHAR(32) NOT NULL, period_start TIMESTAMP NOT NULL, period_end TIMESTAMP NOT NULL, exported_at TIMESTAMP NOT NULL, exported_by_user_id uuid NOT NULL, file_hash VARCHAR(64) NOT NULL, file_name VARCHAR(255) NOT NULL, "row_count" INT NOT NULL, entry_count INT NOT NULL, period_folder VARCHAR(64) NOT NULL, "source" VARCHAR(8) NOT NULL);

CREATE TABLE IF NOT EXISTS changelog_release (release_version VARCHAR(60) PRIMARY KEY, release_date TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL, title_en TEXT NOT NULL, title_de TEXT NOT NULL, title_zh TEXT NOT NULL, summary_en TEXT NOT NULL, summary_de TEXT NOT NULL, summary_zh TEXT NOT NULL, highlights_en JSONB NOT NULL, highlights_de JSONB NOT NULL, highlights_zh JSONB NOT NULL, known_issues_en JSONB NOT NULL, known_issues_de JSONB NOT NULL, known_issues_zh JSONB NOT NULL, applied_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL, applied_by TEXT DEFAULT 'current_user' NOT NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL);

ALTER TABLE employee_info ADD CONSTRAINT fk_employee_info_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employees ADD CONSTRAINT fk_employees_info_id__employee_info_id FOREIGN KEY (info_id) REFERENCES employee_info(employee_info_id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE employees ADD CONSTRAINT fk_employees_default_cost_center_id__id FOREIGN KEY (default_cost_center_id) REFERENCES cost_center(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE documents ADD CONSTRAINT fk_documents_uploaded_by__employee_id FOREIGN KEY (uploaded_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE document_invoice_metadata ADD CONSTRAINT fk_document_invoice_metadata_pdf_document_id__id FOREIGN KEY (pdf_document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE document_bank_statement_metadata ADD CONSTRAINT fk_document_bank_statement_metadata_pdf_document_id__id FOREIGN KEY (pdf_document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE business_partner ADD CONSTRAINT fk_business_partner_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE business_partner ADD CONSTRAINT fk_business_partner_merged_into_partner_id__id FOREIGN KEY (merged_into_partner_id) REFERENCES business_partner(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE supplier ADD CONSTRAINT fk_supplier_partner_id__id FOREIGN KEY (partner_id) REFERENCES business_partner(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE supplier_bank_account ADD CONSTRAINT fk_supplier_bank_account_partner_id__id FOREIGN KEY (partner_id) REFERENCES business_partner(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE contract ADD CONSTRAINT fk_contract_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE contract ADD CONSTRAINT fk_contract_supplier_id__id FOREIGN KEY (supplier_id) REFERENCES supplier(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE contract ADD CONSTRAINT fk_contract_document_id__id FOREIGN KEY (document_id) REFERENCES documents(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE invoice ADD CONSTRAINT fk_invoice_source_document_id__id FOREIGN KEY (source_document_id) REFERENCES documents(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE invoice ADD CONSTRAINT fk_invoice_supplier_id__id FOREIGN KEY (supplier_id) REFERENCES supplier(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE invoice ADD CONSTRAINT fk_invoice_contract_id__id FOREIGN KEY (contract_id) REFERENCES contract(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE invoice_line ADD CONSTRAINT fk_invoice_line_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE invoice_vat_breakdown ADD CONSTRAINT fk_invoice_vat_breakdown_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE invoice_allowance_charge ADD CONSTRAINT fk_invoice_allowance_charge_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE invoice_booking ADD CONSTRAINT fk_invoice_booking_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE contract_instalment ADD CONSTRAINT fk_contract_instalment_contract_id__id FOREIGN KEY (contract_id) REFERENCES contract(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE contract_instalment ADD CONSTRAINT fk_contract_instalment_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE bank_statement ADD CONSTRAINT fk_bank_statement_source_document_id__id FOREIGN KEY (source_document_id) REFERENCES documents(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE bank_statement ADD CONSTRAINT fk_bank_statement_bank_account_id__id FOREIGN KEY (bank_account_id) REFERENCES bank_account(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE bank_statement ADD CONSTRAINT fk_bank_statement_overlapping_statement_id__id FOREIGN KEY (overlapping_statement_id) REFERENCES bank_statement(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE bank_statement_transaction ADD CONSTRAINT fk_bank_statement_transaction_statement_id__id FOREIGN KEY (statement_id) REFERENCES bank_statement(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE bank_statement_transaction ADD CONSTRAINT fk_bank_statement_transaction_duplicate_of_transaction_id__id FOREIGN KEY (duplicate_of_transaction_id) REFERENCES bank_statement_transaction(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE work_schedules ADD CONSTRAINT fk_work_schedules_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE refresh_tokens ADD CONSTRAINT fk_refresh_tokens_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_permission_group ADD CONSTRAINT fk_employee_permission_group_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE employee_permission_group ADD CONSTRAINT fk_employee_permission_group_group_id__id FOREIGN KEY (group_id) REFERENCES permission_group(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE r_table ADD CONSTRAINT fk_r_table_location_type_id__id FOREIGN KEY (location_type_id) REFERENCES location_types(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE r_table ADD CONSTRAINT fk_r_table_current_table_session_id__table_session_id FOREIGN KEY (current_table_session_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE zbon ADD CONSTRAINT fk_zbon_shop_info_id__shop_id FOREIGN KEY (shop_info_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE zbon ADD CONSTRAINT fk_zbon_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE table_session ADD CONSTRAINT fk_table_session_table_id__table_id FOREIGN KEY (table_id) REFERENCES r_table(table_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE table_session ADD CONSTRAINT fk_table_session_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE table_session ADD CONSTRAINT fk_table_session_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE table_session ADD CONSTRAINT fk_table_session_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE table_session ADD CONSTRAINT fk_table_session_customer_id__customer_id FOREIGN KEY (customer_id) REFERENCES customers(customer_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE table_session ADD CONSTRAINT fk_table_session_delivery_address_id__address_id FOREIGN KEY (delivery_address_id) REFERENCES customer_addresses(address_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE debtor ADD CONSTRAINT fk_debtor_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE debtor ADD CONSTRAINT fk_debtor_partner_id__id FOREIGN KEY (partner_id) REFERENCES business_partner(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE debtor ADD CONSTRAINT fk_debtor_customer_id__customer_id FOREIGN KEY (customer_id) REFERENCES customers(customer_id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE reservations ADD CONSTRAINT fk_reservations_customer_id__customer_id FOREIGN KEY (customer_id) REFERENCES customers(customer_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE reservations ADD CONSTRAINT fk_reservations_created_by__employee_id FOREIGN KEY (created_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE reservations ADD CONSTRAINT fk_reservations_updated_by__employee_id FOREIGN KEY (updated_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE reservation_table_assignments ADD CONSTRAINT fk_reservation_table_assignments_reservation_id__id FOREIGN KEY (reservation_id) REFERENCES reservations(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE reservation_table_assignments ADD CONSTRAINT fk_reservation_table_assignments_table_id__table_id FOREIGN KEY (table_id) REFERENCES r_table(table_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE reservation_table_assignments ADD CONSTRAINT fk_reservation_table_assignments_assigned_by__employee_id FOREIGN KEY (assigned_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE combinable_tables ADD CONSTRAINT fk_combinable_tables_table_a_id__table_id FOREIGN KEY (table_a_id) REFERENCES r_table(table_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE combinable_tables ADD CONSTRAINT fk_combinable_tables_table_b_id__table_id FOREIGN KEY (table_b_id) REFERENCES r_table(table_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order ADD CONSTRAINT fk_t_order_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order ADD CONSTRAINT fk_t_order_table_session_id__table_session_id FOREIGN KEY (table_session_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order ADD CONSTRAINT fk_t_order_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order ADD CONSTRAINT fk_t_order_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order ADD CONSTRAINT fk_t_order_terminal_id__id FOREIGN KEY (terminal_id) REFERENCES terminals(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill ADD CONSTRAINT fk_bill_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill ADD CONSTRAINT fk_bill_table_session__table_session_id FOREIGN KEY (table_session) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill ADD CONSTRAINT fk_bill_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill ADD CONSTRAINT fk_bill_deleted_bill_id__id FOREIGN KEY (deleted_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill ADD CONSTRAINT fk_bill_rebooks_bill_id__id FOREIGN KEY (rebooks_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill ADD CONSTRAINT fk_bill_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill ADD CONSTRAINT fk_bill_terminal_id__id FOREIGN KEY (terminal_id) REFERENCES terminals(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order_item ADD CONSTRAINT fk_t_order_item_orders_id__id FOREIGN KEY (orders_id) REFERENCES t_order(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order_item ADD CONSTRAINT fk_t_order_item_table_session_id__table_session_id FOREIGN KEY (table_session_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order_item ADD CONSTRAINT fk_t_order_item_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order_item ADD CONSTRAINT fk_t_order_item_product_id__id FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order_item ADD CONSTRAINT fk_t_order_item_vat_id__id FOREIGN KEY (vat_id) REFERENCES vat(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE t_order_item ADD CONSTRAINT fk_t_order_item_duplicated_from_bill_id__id FOREIGN KEY (duplicated_from_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE cancellation ADD CONSTRAINT fk_cancellation_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE cancellation ADD CONSTRAINT fk_cancellation_user_mapping_id__employee_id FOREIGN KEY (user_mapping_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE cancellation ADD CONSTRAINT fk_cancellation_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE cancellation ADD CONSTRAINT fk_cancellation_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE item_transfer ADD CONSTRAINT fk_item_transfer_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE item_transfer ADD CONSTRAINT fk_item_transfer_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE item_transfer ADD CONSTRAINT fk_item_transfer_from_table_id__table_session_id FOREIGN KEY (from_table_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE item_transfer ADD CONSTRAINT fk_item_transfer_to_table_id__table_session_id FOREIGN KEY (to_table_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE item_extras ADD CONSTRAINT fk_item_extras_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE item_extras ADD CONSTRAINT fk_item_extras_product_extras_id__id FOREIGN KEY (product_extras_id) REFERENCES product_extras(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE item_extras ADD CONSTRAINT fk_item_extras_group_id__id FOREIGN KEY (group_id) REFERENCES choice_group(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE voucher ADD CONSTRAINT fk_voucher_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE voucher ADD CONSTRAINT fk_voucher_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE payment ADD CONSTRAINT fk_payment_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE payment ADD CONSTRAINT fk_payment_payment_type_id__id FOREIGN KEY (payment_type_id) REFERENCES payment_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE payment ADD CONSTRAINT fk_payment_refunded_bill_id__id FOREIGN KEY (refunded_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE voucher_redeem ADD CONSTRAINT fk_voucher_redeem_voucher_id__id FOREIGN KEY (voucher_id) REFERENCES voucher(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE voucher_redeem ADD CONSTRAINT fk_voucher_redeem_payment_id__id FOREIGN KEY (payment_id) REFERENCES payment(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE voucher_redeem ADD CONSTRAINT fk_voucher_redeem_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE voucher_redeem ADD CONSTRAINT fk_voucher_redeem_reversed_by_bill_id__id FOREIGN KEY (reversed_by_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill_vat_detail ADD CONSTRAINT fk_bill_vat_detail_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill_vat_detail ADD CONSTRAINT fk_bill_vat_detail_vat_id__id FOREIGN KEY (vat_id) REFERENCES vat(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE sales_invoice ADD CONSTRAINT fk_sales_invoice_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE sales_invoice ADD CONSTRAINT fk_sales_invoice_preceding_sales_invoice_id__id FOREIGN KEY (preceding_sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE sales_invoice ADD CONSTRAINT fk_sales_invoice_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE sales_invoice ADD CONSTRAINT fk_sales_invoice_debtor_id__id FOREIGN KEY (debtor_id) REFERENCES debtor(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE sales_invoice ADD CONSTRAINT fk_sales_invoice_issued_by__employee_id FOREIGN KEY (issued_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE sales_invoice ADD CONSTRAINT fk_sales_invoice_cancelled_by__employee_id FOREIGN KEY (cancelled_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE sales_invoice ADD CONSTRAINT fk_sales_invoice_document_id__id FOREIGN KEY (document_id) REFERENCES documents(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE sales_invoice_line ADD CONSTRAINT fk_sales_invoice_line_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE sales_invoice_line ADD CONSTRAINT fk_sales_invoice_line_source_order_item_id__id FOREIGN KEY (source_order_item_id) REFERENCES t_order_item(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE sales_invoice_vat_breakdown ADD CONSTRAINT fk_sales_invoice_vat_breakdown_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE sales_invoice_booking ADD CONSTRAINT fk_sales_invoice_booking_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE promotion ADD CONSTRAINT fk_promotion_target_product_id__id FOREIGN KEY (target_product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE promotion ADD CONSTRAINT fk_promotion_created_by__employee_id FOREIGN KEY (created_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill_promotion ADD CONSTRAINT fk_bill_promotion_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill_promotion ADD CONSTRAINT fk_bill_promotion_promotion_id__id FOREIGN KEY (promotion_id) REFERENCES promotion(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill_promotion ADD CONSTRAINT fk_bill_promotion_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE bill_promotion ADD CONSTRAINT fk_bill_promotion_applied_by__employee_id FOREIGN KEY (applied_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE sales_invoice_allowance_charge ADD CONSTRAINT fk_sales_invoice_allowance_charge_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE sales_invoice_allowance_charge ADD CONSTRAINT fk_sales_invoice_allowance_charge_bill_promotion_id__id FOREIGN KEY (bill_promotion_id) REFERENCES bill_promotion(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE entry_log ADD CONSTRAINT fk_entry_log_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE zbon_stamm_terminals ADD CONSTRAINT fk_zbon_stamm_terminals_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE tax_group ADD CONSTRAINT fk_tax_group_vat_id__id FOREIGN KEY (vat_id) REFERENCES vat(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE tax_group ADD CONSTRAINT fk_tax_group_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE zbon_payment_summary ADD CONSTRAINT fk_zbon_payment_summary_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE zbon_payment_summary ADD CONSTRAINT fk_zbon_payment_summary_payment_type_name__id FOREIGN KEY (payment_type_name) REFERENCES payment_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_zbon_summary ADD CONSTRAINT fk_employee_zbon_summary_z_bon_id__zbon_id FOREIGN KEY (z_bon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_zbon_summary ADD CONSTRAINT fk_employee_zbon_summary_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_zbon_payment_breakdown ADD CONSTRAINT fk_employee_zbon_payment_breakdown_employee_zbon_summary_id__id FOREIGN KEY (employee_zbon_summary_id) REFERENCES employee_zbon_summary(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_zbon_payment_breakdown ADD CONSTRAINT fk_employee_zbon_payment_breakdown_payment_type_id__id FOREIGN KEY (payment_type_id) REFERENCES payment_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE zbon_promotion_summary ADD CONSTRAINT fk_zbon_promotion_summary_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_cash_book_id__id FOREIGN KEY (cash_book_id) REFERENCES cash_book(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_counterparty_book_id__id FOREIGN KEY (counterparty_book_id) REFERENCES cash_book(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_corrects_header_id__id FOREIGN KEY (corrects_header_id) REFERENCES kassenbuch_header(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE cash_book_close ADD CONSTRAINT fk_cash_book_close_cash_book_id__id FOREIGN KEY (cash_book_id) REFERENCES cash_book(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE cash_book_close ADD CONSTRAINT fk_cash_book_close_difference_header_id__id FOREIGN KEY (difference_header_id) REFERENCES kassenbuch_header(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE cash_book_close ADD CONSTRAINT fk_cash_book_close_closed_by__employee_id FOREIGN KEY (closed_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_line_item ADD CONSTRAINT fk_kassenbuch_line_item_header_id__id FOREIGN KEY (header_id) REFERENCES kassenbuch_header(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_line_item ADD CONSTRAINT fk_kassenbuch_line_item_payment_type_id__id FOREIGN KEY (payment_type_id) REFERENCES payment_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_tip_payout ADD CONSTRAINT fk_employee_tip_payout_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_tip_payout ADD CONSTRAINT fk_employee_tip_payout_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_tip_payout ADD CONSTRAINT fk_employee_tip_payout_kassenbuch_header_id__id FOREIGN KEY (kassenbuch_header_id) REFERENCES kassenbuch_header(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_tip_payout ADD CONSTRAINT fk_employee_tip_payout_created_by_employee_id__employee_id FOREIGN KEY (created_by_employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE employee_tip_payout ADD CONSTRAINT fk_employee_tip_payout_reverses_payout_id__id FOREIGN KEY (reverses_payout_id) REFERENCES employee_tip_payout(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE document_links ADD CONSTRAINT fk_document_links_document_id__id FOREIGN KEY (document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE document_links ADD CONSTRAINT fk_document_links_bank_statement_document_id__id FOREIGN KEY (bank_statement_document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE payment_allocation ADD CONSTRAINT fk_payment_allocation_bank_transaction_id__id FOREIGN KEY (bank_transaction_id) REFERENCES bank_statement_transaction(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE payment_allocation ADD CONSTRAINT fk_payment_allocation_kassenbuch_header_id__id FOREIGN KEY (kassenbuch_header_id) REFERENCES kassenbuch_header(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE payment_allocation ADD CONSTRAINT fk_payment_allocation_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE payment_allocation ADD CONSTRAINT fk_payment_allocation_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE payment_allocation ADD CONSTRAINT fk_payment_allocation_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE payment_allocation ADD CONSTRAINT fk_payment_allocation_contract_instalment_id__id FOREIGN KEY (contract_instalment_id) REFERENCES contract_instalment(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE payment_allocation ADD CONSTRAINT fk_payment_allocation_counter_kassenbuch_header_id__id FOREIGN KEY (counter_kassenbuch_header_id) REFERENCES kassenbuch_header(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE payment_allocation ADD CONSTRAINT fk_payment_allocation_counter_bank_account_id__id FOREIGN KEY (counter_bank_account_id) REFERENCES bank_account(id) ON DELETE SET NULL ON UPDATE RESTRICT;

ALTER TABLE time_entry ADD CONSTRAINT fk_time_entry_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE time_entry ADD CONSTRAINT fk_time_entry_cost_center_id__id FOREIGN KEY (cost_center_id) REFERENCES cost_center(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE time_break ADD CONSTRAINT fk_time_break_time_entry_id__id FOREIGN KEY (time_entry_id) REFERENCES time_entry(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE time_approval ADD CONSTRAINT fk_time_approval_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE time_approval ADD CONSTRAINT fk_time_approval_approved_by__employee_id FOREIGN KEY (approved_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE card_transaction ADD CONSTRAINT fk_card_transaction_payment_id__id FOREIGN KEY (payment_id) REFERENCES payment(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE card_transaction ADD CONSTRAINT fk_card_transaction_card_terminal_id__id FOREIGN KEY (card_terminal_id) REFERENCES card_terminal(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE card_settlement ADD CONSTRAINT fk_card_settlement_card_terminal_id__id FOREIGN KEY (card_terminal_id) REFERENCES card_terminal(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE card_settlement ADD CONSTRAINT fk_card_settlement_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE card_settlement_detail ADD CONSTRAINT fk_card_settlement_detail_card_settlement_id__id FOREIGN KEY (card_settlement_id) REFERENCES card_settlement(id) ON DELETE CASCADE ON UPDATE RESTRICT;

ALTER TABLE bill ADD CONSTRAINT fk_bill_clears_sales_invoice_id__id FOREIGN KEY (clears_sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_linked_document_id__id FOREIGN KEY (linked_document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT;
