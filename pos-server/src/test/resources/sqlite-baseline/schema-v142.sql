-- Frozen schema of installation version 142. Never edit; later changes are SQLite steps.
CREATE TABLE changelog_release (
    release_version TEXT NOT NULL PRIMARY KEY,
    release_date TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000'),
    title_en TEXT NOT NULL,
    title_de TEXT NOT NULL,
    title_zh TEXT NOT NULL,
    summary_en TEXT NOT NULL,
    summary_de TEXT NOT NULL,
    summary_zh TEXT NOT NULL,
    highlights_en TEXT NOT NULL,
    highlights_de TEXT NOT NULL,
    highlights_zh TEXT NOT NULL,
    known_issues_en TEXT NOT NULL,
    known_issues_de TEXT NOT NULL,
    known_issues_zh TEXT NOT NULL,
    applied_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000'),
    applied_by TEXT NOT NULL DEFAULT 'current_user',
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000')
);
CREATE TABLE update_settings (
    id INTEGER NOT NULL PRIMARY KEY DEFAULT 1,
    channel TEXT NOT NULL DEFAULT 'PUBLIC',
    api_base_url TEXT NOT NULL DEFAULT 'https://api.github.com',
    auto_apply INTEGER NOT NULL DEFAULT 0,
    token_ciphertext TEXT,
    token_nonce TEXT,
    token_set_at TEXT,
    last_checked_at TEXT,
    last_check_outcome TEXT,
    last_blocked_reason TEXT,
    available_version TEXT,
    available_notes TEXT,
    available_asset_id INTEGER,
    staged_path TEXT,
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000Z'),
    CONSTRAINT update_settings_singleton_chk CHECK (id = 1),
    CONSTRAINT update_settings_channel_chk CHECK (channel IN ('PUBLIC', 'PRIVATE')),
    CONSTRAINT update_settings_token_pair_chk CHECK ((token_ciphertext IS NULL) = (token_nonce IS NULL))
);
CREATE TABLE scheduled_jobs (
    id TEXT NOT NULL PRIMARY KEY,
    "name" TEXT NOT NULL,
    "type" TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    frequency TEXT NOT NULL,
    time_of_day TEXT NOT NULL,
    day_of_week INTEGER,
    day_of_month INTEGER,
    parameters_json TEXT NOT NULL DEFAULT '{}',
    timezone TEXT NOT NULL DEFAULT 'Europe/Berlin',
    next_run_at TEXT NOT NULL,
    last_run_at TEXT,
    last_status TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE job_executions (
    id TEXT NOT NULL PRIMARY KEY,
    job_id TEXT NOT NULL,
    started_at TEXT NOT NULL,
    finished_at TEXT,
    status TEXT NOT NULL,
    trigger_source TEXT NOT NULL,
    result_message TEXT,
    error_message TEXT,
    CONSTRAINT fk_job_executions_job_id__id FOREIGN KEY (job_id) REFERENCES scheduled_jobs(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE cost_center (
    id TEXT NOT NULL PRIMARY KEY,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    is_active INTEGER NOT NULL DEFAULT 1,
    CONSTRAINT cost_center_code_unique UNIQUE (code)
);
CREATE TABLE employees (
    employee_id TEXT NOT NULL PRIMARY KEY,
    username TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    employee_number TEXT NOT NULL,
    employment_status TEXT NOT NULL DEFAULT 'ACTIVE',
    info_id INTEGER,
    role TEXT NOT NULL,
    pin TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    last_login TEXT,
    notes TEXT,
    language_preference TEXT NOT NULL DEFAULT 'DE',
    training_mode INTEGER NOT NULL DEFAULT 0,
    default_cost_center_id TEXT,
    personnel_number TEXT,
    in_rotation_pool INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT employees_username_unique UNIQUE (username),
    CONSTRAINT employees_employee_number_unique UNIQUE (employee_number),
    CONSTRAINT fk_employees_info_id__employee_info_id FOREIGN KEY (info_id) REFERENCES employee_info(employee_info_id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_employees_default_cost_center_id__id FOREIGN KEY (default_cost_center_id) REFERENCES cost_center(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE employee_info (
    employee_info_id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    employee_id TEXT NOT NULL,
    first_name TEXT NOT NULL,
    last_name TEXT NOT NULL,
    email TEXT,
    phone_number TEXT,
    date_of_birth TEXT,
    street TEXT,
    city TEXT,
    state TEXT,
    zip_code TEXT,
    country TEXT DEFAULT 'DE',
    hire_date TEXT,
    job_title TEXT,
    hourly_rate TEXT,
    salary TEXT,
    contracted_hours TEXT,
    contracted_hours_period TEXT DEFAULT 'WEEKLY',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT employee_info_employee_id_unique UNIQUE (employee_id),
    CONSTRAINT employee_info_email_unique UNIQUE (email),
    CONSTRAINT fk_employee_info_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE refresh_tokens (
    id TEXT NOT NULL PRIMARY KEY,
    jti TEXT NOT NULL,
    token_hash TEXT NOT NULL,
    employee_id TEXT NOT NULL,
    device_id TEXT NOT NULL,
    issued_at TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    revoked_at TEXT,
    replaced_by_jti TEXT,
    last_used_at TEXT,
    CONSTRAINT ux_refresh_tokens_jti UNIQUE (jti),
    CONSTRAINT fk_refresh_tokens_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE entry_log (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "type" TEXT NOT NULL,
    operation TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    entity_name TEXT NOT NULL,
    message TEXT,
    employee_id TEXT,
    created_at TEXT NOT NULL,
    CONSTRAINT fk_entry_log_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE transaction_audit_log (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    transaction_id TEXT NOT NULL,
    employee_id TEXT NOT NULL,
    employee_number TEXT NOT NULL,
    authorization_type TEXT NOT NULL,
    authorizing_manager_id TEXT,
    authorizing_manager_name TEXT,
    operation TEXT NOT NULL,
    entity_type TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    entity_name TEXT,
    before_state TEXT,
    after_state TEXT,
    changes_summary TEXT,
    device_id TEXT,
    ip_address TEXT,
    reason TEXT,
    amount_impact TEXT,
    currency_code TEXT NOT NULL DEFAULT 'EUR',
    metadata TEXT,
    "timestamp" TEXT NOT NULL,
    fiscal_record_id TEXT,
    trace_id TEXT,
    created_at TEXT NOT NULL,
    CONSTRAINT transaction_audit_log_transaction_id_unique UNIQUE (transaction_id)
);
CREATE TABLE shop_info (
    shop_id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_name TEXT NOT NULL,
    company_name TEXT,
    shop_address TEXT NOT NULL,
    shop_city TEXT NOT NULL,
    zip_code INTEGER NOT NULL,
    ust_id_nr TEXT,
    shop_country TEXT NOT NULL,
    shop_phone TEXT NOT NULL,
    shop_tax_number TEXT,
    shop_bank_name TEXT,
    shop_bank_bic TEXT,
    shop_bank_iban TEXT,
    shop_email TEXT,
    shop_timezone TEXT NOT NULL DEFAULT 'Europe/Berlin',
    shop_website TEXT,
    restaurant_mode INTEGER NOT NULL DEFAULT 1,
    kiosk_mode INTEGER NOT NULL DEFAULT 0,
    logo_url TEXT,
    create_at TEXT NOT NULL
);
CREATE TABLE shop_configuration (
    shop_id INTEGER NOT NULL,
    "key" TEXT NOT NULL,
    "value" TEXT NOT NULL,
    description TEXT,
    updated_at TEXT,
    CONSTRAINT pk_shop_configuration PRIMARY KEY (shop_id, "key"),
    CONSTRAINT fk_shop_configuration_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE terminals (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    device_id TEXT,
    terminal_id TEXT NOT NULL,
    name TEXT,
    terminal_brand TEXT,
    terminal_model TEXT,
    terminal_serial_nr TEXT,
    terminal_sw_brand TEXT NOT NULL DEFAULT 'POS-KMP',
    terminal_sw_version TEXT,
    is_active INTEGER NOT NULL DEFAULT 1,
    tse_client_registered INTEGER NOT NULL DEFAULT 0,
    role TEXT NOT NULL DEFAULT 'CASHIER',
    client_kind TEXT NOT NULL DEFAULT 'NATIVE',
    fiscal INTEGER NOT NULL DEFAULT 1,
    device_token_hash TEXT,
    device_token_expires_at TEXT,
    bound_at TEXT,
    location TEXT,
    display_config TEXT,
    shop_info_id INTEGER,
    registered_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    CONSTRAINT ux_terminals_device_id UNIQUE (device_id),
    CONSTRAINT uq_terminals_terminal_id UNIQUE (terminal_id),
    CONSTRAINT fk_terminals_shop_info_id__shop_id FOREIGN KEY (shop_info_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE terminal_pairing_codes (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    terminal_id INTEGER NOT NULL,
    code TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    consumed_at TEXT,
    admin_session_epoch INTEGER,
    register_tse_client INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    CONSTRAINT fk_terminal_pairing_codes_terminal_id__id FOREIGN KEY (terminal_id) REFERENCES terminals(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE permission_group (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    description TEXT,
    is_system INTEGER NOT NULL,
    is_deletable INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT permission_group_code_key UNIQUE (code)
);
CREATE TABLE permission_group_capability (
    group_id INTEGER NOT NULL,
    capability TEXT NOT NULL,
    CONSTRAINT permission_group_capability_pkey PRIMARY KEY (group_id, capability),
    CONSTRAINT fk_permission_group_capability_group_id__id FOREIGN KEY (group_id) REFERENCES permission_group(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE employee_permission_group (
    employee_id TEXT NOT NULL,
    group_id INTEGER NOT NULL,
    CONSTRAINT pk_employee_permission_group PRIMARY KEY (employee_id),
    CONSTRAINT fk_employee_permission_group_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_employee_permission_group_group_id__id FOREIGN KEY (group_id) REFERENCES permission_group(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE work_schedules (
    id TEXT NOT NULL PRIMARY KEY,
    employee_id TEXT NOT NULL,
    day_of_week INTEGER NOT NULL,
    start_time TEXT NOT NULL,
    end_time TEXT NOT NULL,
    break_duration INTEGER NOT NULL DEFAULT 30,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT fk_work_schedules_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE INDEX ix_refresh_tokens_employee ON refresh_tokens (employee_id);
CREATE INDEX ix_refresh_tokens_expires ON refresh_tokens (expires_at);
CREATE INDEX idx_entry_log_created_at ON entry_log (created_at);
CREATE INDEX idx_entry_log_type_op_created ON entry_log (type, operation, created_at);
CREATE INDEX idx_entry_log_entity_id ON entry_log (entity_id);
CREATE INDEX transaction_audit_log_employee_id ON transaction_audit_log (employee_id);
CREATE INDEX transaction_audit_log_authorizing_manager_id ON transaction_audit_log (authorizing_manager_id);
CREATE INDEX transaction_audit_log_operation ON transaction_audit_log (operation);
CREATE INDEX transaction_audit_log_entity_type ON transaction_audit_log (entity_type);
CREATE INDEX transaction_audit_log_entity_id ON transaction_audit_log (entity_id);
CREATE INDEX transaction_audit_log_device_id ON transaction_audit_log (device_id);
CREATE INDEX transaction_audit_log_timestamp ON transaction_audit_log (timestamp);
CREATE INDEX idx_transaction_audit_log_trace_id ON transaction_audit_log (trace_id);
CREATE UNIQUE INDEX shop_configuration_shop_id_key_unique ON shop_configuration (shop_id, key);
CREATE INDEX idx_terminal_pairing_codes_code ON terminal_pairing_codes (code);
CREATE TABLE vat (
    id TEXT NOT NULL PRIMARY KEY,
    vat_class TEXT NOT NULL,
    vat_rate TEXT NOT NULL,
    CONSTRAINT vat_vat_class_unique UNIQUE (vat_class)
);
CREATE TABLE payment_type (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "name" TEXT NOT NULL,
    en_name TEXT,
    ch_name TEXT,
    is_cash INTEGER NOT NULL DEFAULT 0,
    is_voucher INTEGER NOT NULL DEFAULT 0,
    creates_receivable INTEGER NOT NULL DEFAULT 0,
    is_active INTEGER NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT payment_type_name_unique UNIQUE (name)
);
CREATE TABLE pfand_type (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "name" TEXT NOT NULL,
    deposit_value TEXT NOT NULL,
    vat_class TEXT NOT NULL DEFAULT 'A',
    is_active INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE location_types (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "name" TEXT NOT NULL,
    english_name TEXT NOT NULL,
    chinese_name TEXT NOT NULL,
    is_virtual INTEGER NOT NULL DEFAULT 0,
    is_takeaway INTEGER NOT NULL DEFAULT 0,
    sort_order INTEGER NOT NULL DEFAULT 0,
    is_system INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE opening_hours (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    day_of_week INTEGER NOT NULL,
    open_time TEXT NOT NULL,
    close_time TEXT NOT NULL,
    is_closed INTEGER NOT NULL DEFAULT 0,
    shop_id INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    CONSTRAINT fk_opening_hours_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE opening_hours_override (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    override_date TEXT NOT NULL,
    open_time TEXT,
    close_time TEXT,
    is_closed INTEGER NOT NULL DEFAULT 0,
    reason TEXT,
    shop_id INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    CONSTRAINT opening_hours_override_override_date_shop_id_unique UNIQUE (override_date, shop_id),
    CONSTRAINT fk_opening_hours_override_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE product_category (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "name" TEXT NOT NULL,
    en_name TEXT,
    ch_name TEXT,
    description TEXT,
    is_active INTEGER NOT NULL DEFAULT 1,
    sort_position TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    visibility TEXT NOT NULL DEFAULT 'EVERYWHERE',
    CONSTRAINT product_category_name_unique UNIQUE (name)
);
CREATE TABLE product (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    product_number TEXT NOT NULL,
    "name" TEXT NOT NULL,
    en_name TEXT,
    ch_name TEXT,
    description TEXT,
    price TEXT NOT NULL,
    category_id INTEGER NOT NULL,
    product_type TEXT NOT NULL,
    product_code TEXT,
    is_active INTEGER NOT NULL DEFAULT 1,
    updated_at TEXT NOT NULL,
    is_deposit INTEGER NOT NULL DEFAULT 0,
    is_deposit_return INTEGER NOT NULL DEFAULT 0,
    allow_custom_price INTEGER NOT NULL DEFAULT 0,
    image_url TEXT,
    pfand_type_id INTEGER,
    CONSTRAINT product_product_number_unique UNIQUE (product_number),
    CONSTRAINT product_product_code_unique UNIQUE (product_code),
    CONSTRAINT fk_product_category_id__id FOREIGN KEY (category_id) REFERENCES product_category(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_product_pfand_type_id__id FOREIGN KEY (pfand_type_id) REFERENCES pfand_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE product_extras (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "name" TEXT NOT NULL,
    en_name TEXT,
    ch_name TEXT,
    price TEXT NOT NULL,
    is_active INTEGER NOT NULL DEFAULT 1,
    updated_at TEXT NOT NULL,
    linked_product_id INTEGER,
    CONSTRAINT fk_product_extras_linked_product_id__id FOREIGN KEY (linked_product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE choice_group (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "name" TEXT NOT NULL,
    en_name TEXT,
    ch_name TEXT,
    min_selections INTEGER NOT NULL DEFAULT 0,
    max_selections INTEGER NOT NULL DEFAULT 1,
    is_active INTEGER NOT NULL DEFAULT 1,
    updated_at TEXT NOT NULL
);
CREATE TABLE choice_group_option (
    group_id INTEGER NOT NULL,
    option_id INTEGER NOT NULL,
    price_delta TEXT NOT NULL,
    sort_position INTEGER NOT NULL DEFAULT 0,
    is_default INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT NOT NULL,
    CONSTRAINT choice_group_option_pkey PRIMARY KEY (group_id, option_id),
    CONSTRAINT fk_choice_group_option_group_id__id FOREIGN KEY (group_id) REFERENCES choice_group(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_choice_group_option_option_id__id FOREIGN KEY (option_id) REFERENCES product_extras(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE product_choice_group (
    product_id INTEGER NOT NULL,
    group_id INTEGER NOT NULL,
    sort_position INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT NOT NULL,
    CONSTRAINT product_choice_group_pkey PRIMARY KEY (product_id, group_id),
    CONSTRAINT fk_product_choice_group_product_id__id FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_product_choice_group_group_id__id FOREIGN KEY (group_id) REFERENCES choice_group(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE product_extras_assignment (
    product_id INTEGER NOT NULL,
    extras_id INTEGER NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT pk_product_extras_assignment PRIMARY KEY (product_id, extras_id),
    CONSTRAINT fk_product_extras_assignment_product_id__id FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_product_extras_assignment_extras_id__id FOREIGN KEY (extras_id) REFERENCES product_extras(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE favourite_product (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    product_id INTEGER NOT NULL,
    sorting_position INTEGER NOT NULL,
    order_count INTEGER NOT NULL DEFAULT 0,
    total_revenue TEXT NOT NULL DEFAULT '0.0000',
    last_period_count INTEGER NOT NULL DEFAULT 0,
    last_period_revenue TEXT NOT NULL DEFAULT '0.0000',
    calculated_at TEXT,
    period_days INTEGER NOT NULL DEFAULT 30,
    CONSTRAINT fk_favourite_product_product_id__id FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE printer_setup (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    printer_type TEXT NOT NULL,
    printer_name TEXT,
    printer_ip TEXT,
    printer_port INTEGER,
    default_printer INTEGER,
    ipp_document_format TEXT
);
CREATE TABLE printer_location (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    printer_location TEXT NOT NULL,
    print_bill INTEGER NOT NULL,
    is_active INTEGER NOT NULL DEFAULT 1,
    "language" TEXT NOT NULL DEFAULT 'GERMAN',
    beep_mode TEXT NOT NULL DEFAULT 'DISABLED',
    printer_setup_id INTEGER NOT NULL,
    CONSTRAINT printer_location_printer_location_unique UNIQUE (printer_location),
    CONSTRAINT printer_location_printer_setup_id_unique UNIQUE (printer_setup_id),
    CONSTRAINT fk_printer_location_printer_setup_id__id FOREIGN KEY (printer_setup_id) REFERENCES printer_setup(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE print_job_history (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    print_type TEXT NOT NULL,
    printer_type TEXT NOT NULL,
    document_id TEXT NOT NULL,
    status TEXT NOT NULL,
    error_message TEXT,
    printed_at TEXT NOT NULL,
    printed_by TEXT NOT NULL,
    printer_location_id INTEGER,
    CONSTRAINT fk_print_job_history_printer_location_id__id FOREIGN KEY (printer_location_id) REFERENCES printer_location(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE product_category_printer_location (
    product_category_id INTEGER NOT NULL,
    printer_location_id INTEGER NOT NULL,
    CONSTRAINT pk_product_category_printer_location PRIMARY KEY (product_category_id, printer_location_id),
    CONSTRAINT fk_product_category_printer_location_product_category_id__id FOREIGN KEY (product_category_id) REFERENCES product_category(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_product_category_printer_location_printer_location_id__id FOREIGN KEY (printer_location_id) REFERENCES printer_location(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE customers (
    customer_id TEXT NOT NULL PRIMARY KEY,
    customer_number TEXT NOT NULL,
    first_name TEXT NOT NULL,
    last_name TEXT NOT NULL,
    email TEXT,
    phone TEXT,
    notes TEXT,
    marketing_consent INTEGER NOT NULL DEFAULT 0,
    data_processing_consent INTEGER NOT NULL DEFAULT 1,
    last_purchase_at TEXT,
    is_active INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT customers_customer_number_unique UNIQUE (customer_number),
    CONSTRAINT customers_email_unique UNIQUE (email),
    CONSTRAINT customers_phone_unique UNIQUE (phone)
);
CREATE TABLE customer_addresses (
    address_id TEXT NOT NULL PRIMARY KEY,
    customer_id TEXT NOT NULL,
    address_type TEXT NOT NULL DEFAULT 'delivery',
    is_default INTEGER NOT NULL DEFAULT 0,
    street TEXT NOT NULL,
    house_number TEXT NOT NULL,
    apartment TEXT,
    postal_code TEXT NOT NULL,
    city TEXT NOT NULL,
    "state" TEXT,
    country TEXT NOT NULL DEFAULT 'Germany',
    additional_info TEXT,
    latitude TEXT,
    longitude TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT fk_customer_addresses_customer_id__customer_id FOREIGN KEY (customer_id) REFERENCES customers(customer_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE r_table (
    table_id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    table_number TEXT NOT NULL,
    seats INTEGER,
    location_type_id INTEGER NOT NULL,
    table_status TEXT NOT NULL DEFAULT 'FREE',
    created_at TEXT NOT NULL,
    current_table_session_id INTEGER,
    position_x REAL,
    position_y REAL,
    rotation REAL,
    width REAL,
    height REAL,
    is_active INTEGER NOT NULL DEFAULT 1,
    assignment_priority INTEGER NOT NULL DEFAULT 0,
    is_system INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT r_table_table_number_unique UNIQUE (table_number),
    CONSTRAINT fk_r_table_location_type_id__id FOREIGN KEY (location_type_id) REFERENCES location_types(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_r_table_current_table_session_id__table_session_id FOREIGN KEY (current_table_session_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE table_session (
    table_session_id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    table_id INTEGER NOT NULL,
    employee_id TEXT NOT NULL,
    start_time TEXT NOT NULL,
    end_time TEXT,
    completed INTEGER NOT NULL DEFAULT 0,
    zbon_id INTEGER,
    note TEXT,
    session_type TEXT NOT NULL DEFAULT 'DINING',
    tse_transaction_id INTEGER,
    is_training INTEGER NOT NULL DEFAULT 0,
    delivery INTEGER NOT NULL DEFAULT 0,
    customer_id TEXT,
    delivery_address_id TEXT,
    delivery_phone_number TEXT,
    CONSTRAINT fk_table_session_table_id__table_id FOREIGN KEY (table_id) REFERENCES r_table(table_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_table_session_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_table_session_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_table_session_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_table_session_customer_id__customer_id FOREIGN KEY (customer_id) REFERENCES customers(customer_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_table_session_delivery_address_id__address_id FOREIGN KEY (delivery_address_id) REFERENCES customer_addresses(address_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE combinable_tables (
    table_a_id INTEGER NOT NULL,
    table_b_id INTEGER NOT NULL,
    CONSTRAINT pk_combinable_tables PRIMARY KEY (table_a_id, table_b_id),
    CONSTRAINT fk_combinable_tables_table_a_id__table_id FOREIGN KEY (table_a_id) REFERENCES r_table(table_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_combinable_tables_table_b_id__table_id FOREIGN KEY (table_b_id) REFERENCES r_table(table_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE room_element (
    element_id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    element_type TEXT NOT NULL,
    position_x REAL NOT NULL,
    position_y REAL NOT NULL,
    width REAL NOT NULL,
    height REAL NOT NULL,
    rotation REAL NOT NULL DEFAULT 0.0,
    location_type_id INTEGER NOT NULL,
    metadata TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT fk_room_element_location_type_id__id FOREIGN KEY (location_type_id) REFERENCES location_types(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE t_order (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    order_number TEXT NOT NULL,
    employee_id TEXT NOT NULL,
    table_session_id INTEGER NOT NULL,
    order_status TEXT NOT NULL,
    order_time TEXT NOT NULL,
    order_total TEXT NOT NULL,
    tse_transaction_id INTEGER,
    zbon_id INTEGER,
    tse_signing_status TEXT NOT NULL DEFAULT 'PENDING',
    is_training INTEGER NOT NULL DEFAULT 0,
    terminal_id INTEGER,
    CONSTRAINT t_order_order_number_unique UNIQUE (order_number),
    CONSTRAINT fk_t_order_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_table_session_id__table_session_id FOREIGN KEY (table_session_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_terminal_id__id FOREIGN KEY (terminal_id) REFERENCES terminals(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE bill (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    employee_id TEXT NOT NULL,
    tip_recipient TEXT NOT NULL DEFAULT 'EMPLOYEE',
    table_session INTEGER NOT NULL,
    bill_number TEXT NOT NULL,
    bill_amount TEXT NOT NULL,
    discount_amount TEXT NOT NULL DEFAULT '0.0000',
    promotion_amount TEXT NOT NULL DEFAULT '0.0000',
    paid_amount TEXT NOT NULL,
    tips TEXT NOT NULL DEFAULT '0.0000',
    start_time TEXT NOT NULL,
    end_time TEXT NOT NULL,
    deleting_reason TEXT,
    tse_transaction_id INTEGER,
    deleted_bill_id INTEGER,
    storno_reason TEXT,
    rebooks_bill_id INTEGER,
    zbon_id INTEGER,
    tse_signing_status TEXT NOT NULL DEFAULT 'PENDING',
    is_training INTEGER NOT NULL DEFAULT 0,
    terminal_id INTEGER,
    clears_sales_invoice_id INTEGER,
    CONSTRAINT bill_bill_number_unique UNIQUE (bill_number),
    CONSTRAINT fk_bill_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_table_session__table_session_id FOREIGN KEY (table_session) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_deleted_bill_id__id FOREIGN KEY (deleted_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_rebooks_bill_id__id FOREIGN KEY (rebooks_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_terminal_id__id FOREIGN KEY (terminal_id) REFERENCES terminals(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE bill_number_sequence (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    period TEXT NOT NULL,
    next_value INTEGER NOT NULL,
    CONSTRAINT bill_number_sequence_period_unique UNIQUE (period)
);
CREATE TABLE t_order_item (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    orders_id INTEGER,
    table_session_id INTEGER NOT NULL,
    bill_id INTEGER,
    product_id INTEGER NOT NULL,
    unit_price TEXT NOT NULL,
    final_price TEXT NOT NULL DEFAULT '0.0000',
    item_status TEXT NOT NULL,
    vat_id TEXT NOT NULL,
    discount TEXT NOT NULL DEFAULT '1.00',
    custom_price INTEGER NOT NULL DEFAULT 0,
    take_away INTEGER NOT NULL,
    transferred INTEGER NOT NULL DEFAULT 0,
    side_notes TEXT,
    duplicated_from_bill_id INTEGER,
    "timestamp" TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000'),
    CONSTRAINT fk_t_order_item_orders_id__id FOREIGN KEY (orders_id) REFERENCES t_order(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_item_table_session_id__table_session_id FOREIGN KEY (table_session_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_item_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_item_product_id__id FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_item_vat_id__id FOREIGN KEY (vat_id) REFERENCES vat(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_t_order_item_duplicated_from_bill_id__id FOREIGN KEY (duplicated_from_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE bill_vat_detail (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    bill_id INTEGER NOT NULL,
    vat_id TEXT NOT NULL,
    vat_amount TEXT NOT NULL,
    net_amount TEXT NOT NULL,
    total_amount TEXT NOT NULL,
    CONSTRAINT fk_bill_vat_detail_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_vat_detail_vat_id__id FOREIGN KEY (vat_id) REFERENCES vat(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE payment (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    bill_id INTEGER NOT NULL,
    payment_type_id INTEGER NOT NULL,
    amount TEXT NOT NULL,
    payment_status TEXT NOT NULL,
    payment_time TEXT NOT NULL,
    refunded_bill_id INTEGER,
    currency TEXT NOT NULL,
    creates_receivable INTEGER NOT NULL DEFAULT 0,
    refund_time TEXT,
    transaction_id TEXT,
    CONSTRAINT fk_payment_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_payment_type_id__id FOREIGN KEY (payment_type_id) REFERENCES payment_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_refunded_bill_id__id FOREIGN KEY (refunded_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE item_extras (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    order_item_id INTEGER NOT NULL,
    product_extras_id INTEGER,
    option_name_snapshot TEXT NOT NULL DEFAULT '',
    price_delta_snapshot TEXT NOT NULL DEFAULT '0.0000',
    group_name_snapshot TEXT,
    quantity INTEGER NOT NULL DEFAULT 1,
    group_id INTEGER,
    CONSTRAINT fk_item_extras_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_item_extras_product_extras_id__id FOREIGN KEY (product_extras_id) REFERENCES product_extras(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_item_extras_group_id__id FOREIGN KEY (group_id) REFERENCES choice_group(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE item_transfer (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    order_item_id INTEGER,
    order_item_ids TEXT,
    employee_id TEXT NOT NULL,
    from_table_id INTEGER NOT NULL,
    to_table_id INTEGER NOT NULL,
    transfer_time TEXT NOT NULL,
    reason TEXT,
    CONSTRAINT fk_item_transfer_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_item_transfer_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_item_transfer_from_table_id__table_session_id FOREIGN KEY (from_table_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_item_transfer_to_table_id__table_session_id FOREIGN KEY (to_table_id) REFERENCES table_session(table_session_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT item_transfer_shape_chk CHECK ((order_item_id IS NULL) <> (order_item_ids IS NULL))
);
CREATE TABLE cancellation (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    order_item_id INTEGER NOT NULL,
    reason TEXT,
    user_mapping_id TEXT NOT NULL,
    created_at TEXT NOT NULL,
    zbon_id INTEGER,
    tse_transaction_id INTEGER,
    tse_signing_status TEXT NOT NULL DEFAULT 'PENDING',
    is_training INTEGER NOT NULL DEFAULT 0,
    batch_id TEXT,
    CONSTRAINT fk_cancellation_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_cancellation_user_mapping_id__employee_id FOREIGN KEY (user_mapping_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_cancellation_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_cancellation_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE order_number_sequence (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    prefix TEXT NOT NULL,
    next_value INTEGER NOT NULL,
    CONSTRAINT order_number_sequence_prefix_unique UNIQUE (prefix)
);
CREATE TABLE promotion (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "name" TEXT NOT NULL,
    description TEXT,
    discount_type TEXT NOT NULL,
    discount_value TEXT NOT NULL,
    scope TEXT NOT NULL,
    target_product_id INTEGER,
    is_multi_use INTEGER NOT NULL DEFAULT 0,
    combinable INTEGER NOT NULL DEFAULT 1,
    valid_from TEXT NOT NULL,
    valid_until TEXT,
    is_active INTEGER NOT NULL DEFAULT 1,
    created_by TEXT NOT NULL,
    created_at TEXT NOT NULL,
    CONSTRAINT fk_promotion_target_product_id__id FOREIGN KEY (target_product_id) REFERENCES product(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_promotion_created_by__employee_id FOREIGN KEY (created_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE bill_promotion (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    bill_id INTEGER NOT NULL,
    promotion_id INTEGER NOT NULL,
    order_item_id INTEGER,
    deducted_amount TEXT NOT NULL,
    applied_by TEXT NOT NULL,
    applied_at TEXT NOT NULL,
    CONSTRAINT fk_bill_promotion_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_promotion_promotion_id__id FOREIGN KEY (promotion_id) REFERENCES promotion(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_promotion_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_bill_promotion_applied_by__employee_id FOREIGN KEY (applied_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE voucher (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    order_item_id INTEGER NOT NULL,
    voucher_number TEXT NOT NULL,
    original_value TEXT NOT NULL,
    remaining_value TEXT NOT NULL,
    created_at TEXT NOT NULL,
    fully_redeemed_at TEXT,
    zbon_id INTEGER,
    status TEXT NOT NULL DEFAULT 'ACTIVE',
    invalidation_reason TEXT,
    invalidated_at TEXT,
    invalidation_source TEXT,
    CONSTRAINT voucher_voucher_number_unique UNIQUE (voucher_number),
    CONSTRAINT fk_voucher_order_item_id__id FOREIGN KEY (order_item_id) REFERENCES t_order_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_voucher_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE voucher_redeem (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    voucher_id INTEGER,
    payment_id INTEGER NOT NULL,
    redeem_amount TEXT NOT NULL,
    redeemed_at TEXT NOT NULL,
    voucher_type TEXT NOT NULL,
    voucher_number TEXT NOT NULL,
    zbon_id INTEGER,
    reversed_by_bill_id INTEGER,
    CONSTRAINT fk_voucher_redeem_voucher_id__id FOREIGN KEY (voucher_id) REFERENCES voucher(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_voucher_redeem_payment_id__id FOREIGN KEY (payment_id) REFERENCES payment(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_voucher_redeem_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_voucher_redeem_reversed_by_bill_id__id FOREIGN KEY (reversed_by_bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE card_terminal (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    "name" TEXT NOT NULL,
    host TEXT NOT NULL,
    port INTEGER NOT NULL DEFAULT 20007,
    password TEXT NOT NULL DEFAULT '000000',
    terminal_id TEXT,
    software_version TEXT,
    is_active INTEGER NOT NULL DEFAULT 1,
    is_connected INTEGER NOT NULL DEFAULT 0,
    is_busy INTEGER NOT NULL DEFAULT 0,
    shop_info_id INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT fk_card_terminal_shop_info_id__shop_id FOREIGN KEY (shop_info_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE card_settlement (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    card_terminal_id INTEGER NOT NULL,
    zbon_id INTEGER,
    settlement_time TEXT NOT NULL,
    success INTEGER NOT NULL,
    result_code INTEGER NOT NULL DEFAULT 0,
    receipt_text TEXT,
    total_amount_cents INTEGER NOT NULL DEFAULT 0,
    total_transaction_count INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    CONSTRAINT fk_card_settlement_card_terminal_id__id FOREIGN KEY (card_terminal_id) REFERENCES card_terminal(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_card_settlement_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE card_settlement_detail (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    card_settlement_id INTEGER NOT NULL,
    card_type INTEGER NOT NULL,
    card_type_name TEXT NOT NULL,
    transaction_count INTEGER NOT NULL DEFAULT 0,
    total_amount_cents INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT fk_card_settlement_detail_card_settlement_id__id FOREIGN KEY (card_settlement_id) REFERENCES card_settlement(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE card_transaction (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    payment_id INTEGER,
    card_terminal_id INTEGER NOT NULL,
    trace_number TEXT NOT NULL,
    receipt_number TEXT,
    amount_cents INTEGER NOT NULL,
    currency TEXT NOT NULL DEFAULT 'EUR',
    card_type INTEGER,
    card_type_name TEXT,
    pan_last4 TEXT,
    expiry_date TEXT,
    aid TEXT,
    payment_type TEXT NOT NULL,
    result_code INTEGER NOT NULL DEFAULT 0,
    receipt_text_merchant TEXT,
    receipt_text_customer TEXT,
    transaction_time TEXT NOT NULL,
    created_at TEXT NOT NULL,
    CONSTRAINT fk_card_transaction_payment_id__id FOREIGN KEY (payment_id) REFERENCES payment(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_card_transaction_card_terminal_id__id FOREIGN KEY (card_terminal_id) REFERENCES card_terminal(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE reservations (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    customer_id TEXT,
    guest_name TEXT NOT NULL,
    guest_phone TEXT,
    party_size INTEGER NOT NULL,
    reservation_date TEXT NOT NULL,
    reservation_time TEXT NOT NULL,
    duration_minutes INTEGER,
    status TEXT NOT NULL DEFAULT 'CONFIRMED',
    notes TEXT,
    created_by TEXT NOT NULL,
    updated_by TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    table_groups INTEGER NOT NULL DEFAULT 1,
    max_tables_per_group INTEGER,
    location_preference TEXT,
    CONSTRAINT fk_reservations_customer_id__customer_id FOREIGN KEY (customer_id) REFERENCES customers(customer_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_reservations_created_by__employee_id FOREIGN KEY (created_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_reservations_updated_by__employee_id FOREIGN KEY (updated_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE reservation_rules (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    rule_date TEXT NOT NULL,
    rule_type TEXT NOT NULL,
    duration_minutes INTEGER,
    time_slots TEXT,
    start_time TEXT,
    end_time TEXT,
    created_at TEXT NOT NULL,
    CONSTRAINT reservation_rules_rule_date_unique UNIQUE (rule_date)
);
CREATE TABLE reservation_table_assignments (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    reservation_id INTEGER NOT NULL,
    table_id INTEGER NOT NULL,
    group_number INTEGER NOT NULL,
    assigned_by TEXT NOT NULL,
    assigned_at TEXT NOT NULL,
    CONSTRAINT uq_reservation_table UNIQUE (reservation_id, table_id),
    CONSTRAINT fk_reservation_table_assignments_reservation_id__id FOREIGN KEY (reservation_id) REFERENCES reservations(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_reservation_table_assignments_table_id__table_id FOREIGN KEY (table_id) REFERENCES r_table(table_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_reservation_table_assignments_assigned_by__employee_id FOREIGN KEY (assigned_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE INDEX idx_product_category_active ON product (category_id, is_active);
CREATE INDEX idx_cgo_group ON choice_group_option (group_id);
CREATE INDEX idx_cgo_option ON choice_group_option (option_id);
CREATE INDEX idx_pcg_product ON product_choice_group (product_id);
CREATE INDEX idx_pcg_group ON product_choice_group (group_id);
CREATE INDEX print_job_history_document_id ON print_job_history (document_id);
CREATE INDEX print_job_history_printed_at ON print_job_history (printed_at);
CREATE INDEX print_job_history_status ON print_job_history (status);
CREATE INDEX print_job_history_printer_location_id ON print_job_history (printer_location_id);
CREATE INDEX idx_table_session_table_completed ON table_session (table_id, completed);
CREATE INDEX idx_table_session_employee ON table_session (employee_id);
CREATE INDEX idx_table_session_start_time ON table_session (start_time);
CREATE INDEX idx_order_table_session ON t_order (table_session_id);
CREATE INDEX idx_order_employee ON t_order (employee_id);
CREATE INDEX idx_t_order_zbon_id ON t_order (zbon_id);
CREATE INDEX idx_bill_end_time ON bill (end_time);
CREATE INDEX idx_bill_employee_end_time ON bill (employee_id, end_time);
CREATE INDEX idx_bill_table_session ON bill (table_session);
CREATE INDEX idx_bill_zbon_id ON bill (zbon_id);
CREATE INDEX idx_bill_deleted_bill_id ON bill (deleted_bill_id);
CREATE INDEX idx_bill_clears_sales_invoice_id ON bill (clears_sales_invoice_id);
CREATE INDEX idx_bill_rebooks_bill_id ON bill (rebooks_bill_id);
CREATE INDEX idx_order_item_session_status ON t_order_item (table_session_id, item_status);
CREATE INDEX idx_order_item_orders_id ON t_order_item (orders_id);
CREATE INDEX idx_order_item_product_id ON t_order_item (product_id);
CREATE INDEX idx_order_item_bill_id ON t_order_item (bill_id);
CREATE INDEX idx_payment_bill_id ON payment (bill_id);
CREATE INDEX idx_payment_payment_type_id ON payment (payment_type_id);
CREATE INDEX idx_payment_refunded_bill_id ON payment (refunded_bill_id);
CREATE INDEX idx_item_extras_order_item ON item_extras (order_item_id);
CREATE INDEX idx_item_extras_group ON item_extras (group_id);
CREATE INDEX idx_item_transfer_transfer_time ON item_transfer (transfer_time);
CREATE INDEX idx_cancellation_created_at ON cancellation (created_at);
CREATE INDEX idx_cancellation_batch_id ON cancellation (batch_id);
CREATE INDEX idx_voucher_redeem_reversed_by_bill_id ON voucher_redeem (reversed_by_bill_id);
CREATE INDEX idx_card_settlement_terminal ON card_settlement (card_terminal_id);
CREATE INDEX idx_card_settlement_zbon ON card_settlement (zbon_id);
CREATE INDEX idx_card_tx_payment_id ON card_transaction (payment_id);
CREATE INDEX idx_card_tx_terminal_time ON card_transaction (card_terminal_id, transaction_time);
CREATE INDEX idx_rta_reservation ON reservation_table_assignments (reservation_id);
CREATE INDEX idx_rta_table ON reservation_table_assignments (table_id);
CREATE TABLE tse_transaction (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    tse_serial_number TEXT,
    transaction_number INTEGER,
    process_type TEXT,
    process_data_hash TEXT,
    signature TEXT,
    start_time TEXT,
    end_time TEXT,
    client_id TEXT,
    tse_mode TEXT NOT NULL DEFAULT 'SIMULATION',
    reference_id TEXT,
    entity_type TEXT,
    exported_file_reference TEXT,
    tse_timestamp INTEGER,
    tse_start_timestamp INTEGER,
    signature_counter INTEGER,
    signature_algorithm TEXT,
    log_time_format TEXT,
    public_key TEXT,
    certificate TEXT,
    "state" TEXT NOT NULL DEFAULT 'FINISHED',
    superseded_by_id INTEGER,
    tse_serial_hex TEXT,
    CONSTRAINT tse_transaction_serial_number_unique UNIQUE (tse_serial_number, transaction_number),
    CONSTRAINT idx_tse_tx_serial_hex_tanr UNIQUE (tse_serial_hex, transaction_number)
);
CREATE TABLE tse_signing_queue (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    reference_id TEXT NOT NULL,
    open_tse_transaction_number INTEGER,
    entity_type TEXT NOT NULL,
    process_type TEXT NOT NULL,
    process_data TEXT NOT NULL,
    client_id TEXT NOT NULL,
    signing_status TEXT NOT NULL DEFAULT 'PENDING',
    retry_count INTEGER NOT NULL DEFAULT 0,
    max_retries INTEGER NOT NULL DEFAULT 10,
    last_error TEXT,
    last_error_code TEXT,
    created_at TEXT NOT NULL,
    last_attempt_at TEXT,
    signed_at TEXT,
    next_retry_at TEXT,
    priority INTEGER NOT NULL DEFAULT 5,
    tse_transaction_id INTEGER,
    CONSTRAINT fk_tse_signing_queue_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE tse_late_signing (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    entity_type TEXT NOT NULL,
    reference_id TEXT NOT NULL,
    queued_at TEXT NOT NULL,
    reason_code TEXT NOT NULL,
    reason_text TEXT NOT NULL,
    signed_at TEXT,
    tse_transaction_id INTEGER,
    abandoned_at TEXT,
    failed_at TEXT,
    CONSTRAINT uq_tse_late_signing_ref UNIQUE (entity_type, reference_id),
    CONSTRAINT fk_tse_late_signing_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE tse_explanation (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    tse_serial_hex TEXT NOT NULL,
    tanr_from INTEGER NOT NULL,
    tanr_to INTEGER NOT NULL,
    category TEXT NOT NULL,
    text TEXT NOT NULL,
    "source" TEXT NOT NULL,
    created_at TEXT NOT NULL,
    created_by_employee_id TEXT,
    supersedes_id INTEGER
);
CREATE TABLE tse_export_archive (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    file_name TEXT NOT NULL,
    file_path TEXT NOT NULL,
    tse_serial_hex TEXT NOT NULL,
    tanr_from INTEGER,
    tanr_to INTEGER,
    signature_counter_from INTEGER,
    signature_counter_to INTEGER,
    log_time_from INTEGER,
    log_time_to INTEGER,
    size_bytes INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    origin TEXT NOT NULL,
    created_at TEXT NOT NULL,
    created_by_employee_id TEXT,
    CONSTRAINT tse_export_archive_sha256_unique UNIQUE (sha256)
);
CREATE TABLE zbon (
    zbon_id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_info_id INTEGER NOT NULL,
    employee_id TEXT NOT NULL,
    start_time TEXT NOT NULL,
    end_time TEXT NOT NULL,
    cancelled_amount TEXT NOT NULL,
    total_discounts TEXT NOT NULL DEFAULT '0.0000',
    total_promotions TEXT NOT NULL DEFAULT '0.0000',
    total_pos_revenue TEXT NOT NULL,
    total_receivable_cleared TEXT NOT NULL DEFAULT '0.0000',
    admin_tip_revenue TEXT NOT NULL DEFAULT '0.0000',
    opening_balance TEXT NOT NULL,
    expenses TEXT NOT NULL,
    cash_revenue TEXT NOT NULL,
    closing_balance TEXT NOT NULL,
    created_at TEXT NOT NULL,
    training_revenue TEXT NOT NULL DEFAULT '0.0000',
    training_bill_count INTEGER NOT NULL DEFAULT 0,
    refund_amount TEXT NOT NULL DEFAULT '0.0000',
    storno_bill_count INTEGER NOT NULL DEFAULT 0,
    rebook_storno_count INTEGER NOT NULL DEFAULT 0,
    rebook_storno_amount TEXT NOT NULL DEFAULT '0.0000',
    zbon_nummer INTEGER NOT NULL DEFAULT 0,
    stamm_name TEXT,
    stamm_strasse TEXT,
    stamm_plz TEXT,
    stamm_ort TEXT,
    stamm_land TEXT,
    stamm_stnr TEXT,
    stamm_ustid TEXT,
    stamm_kasse_snapshot_at TEXT,
    stamm_kasse_brand TEXT,
    stamm_kasse_modell TEXT,
    stamm_kasse_sw_brand TEXT,
    stamm_kasse_sw_version TEXT,
    CONSTRAINT uq_zbon_shop_nummer UNIQUE (shop_info_id, zbon_nummer),
    CONSTRAINT fk_zbon_shop_info_id__shop_id FOREIGN KEY (shop_info_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_zbon_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE zbon_stamm_terminals (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    zbon_id INTEGER NOT NULL,
    terminal_id TEXT NOT NULL,
    terminal_brand TEXT,
    terminal_modell TEXT,
    terminal_seriennr TEXT,
    terminal_sw_brand TEXT NOT NULL,
    terminal_sw_version TEXT,
    CONSTRAINT fk_zbon_stamm_terminals_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE zbon_payment_summary (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    zbon_id INTEGER NOT NULL,
    payment_type_name INTEGER NOT NULL,
    currency TEXT NOT NULL,
    amount TEXT NOT NULL,
    CONSTRAINT fk_zbon_payment_summary_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_zbon_payment_summary_payment_type_name__id FOREIGN KEY (payment_type_name) REFERENCES payment_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE zbon_promotion_summary (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    zbon_id INTEGER NOT NULL,
    promotion_id INTEGER NOT NULL,
    promotion_name TEXT NOT NULL,
    discount_type TEXT NOT NULL,
    times_applied INTEGER NOT NULL DEFAULT 0,
    total_deducted TEXT NOT NULL DEFAULT '0.0000',
    created_at TEXT NOT NULL,
    CONSTRAINT fk_zbon_promotion_summary_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE tax_group (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    vat_id TEXT NOT NULL,
    net_amount TEXT NOT NULL,
    tax_amount TEXT NOT NULL,
    gross_amount TEXT NOT NULL,
    zbon_id INTEGER NOT NULL,
    CONSTRAINT fk_tax_group_vat_id__id FOREIGN KEY (vat_id) REFERENCES vat(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_tax_group_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE employee_zbon_summary (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    z_bon_id INTEGER NOT NULL,
    employee_id TEXT NOT NULL,
    tips TEXT NOT NULL,
    total_revenue TEXT NOT NULL,
    created_at TEXT NOT NULL,
    CONSTRAINT fk_employee_zbon_summary_z_bon_id__zbon_id FOREIGN KEY (z_bon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_employee_zbon_summary_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE employee_zbon_payment_breakdown (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    employee_zbon_summary_id INTEGER NOT NULL,
    payment_type_id INTEGER NOT NULL,
    currency TEXT NOT NULL,
    amount TEXT NOT NULL,
    CONSTRAINT fk_employee_zbon_payment_breakdown_employee_zbon_summary_id__id FOREIGN KEY (employee_zbon_summary_id) REFERENCES employee_zbon_summary(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_employee_zbon_payment_breakdown_payment_type_id__id FOREIGN KEY (payment_type_id) REFERENCES payment_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE cash_book (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_id INTEGER NOT NULL,
    "name" TEXT NOT NULL,
    is_fiscal INTEGER NOT NULL,
    datev_account TEXT NOT NULL,
    kost1 TEXT,
    kost2 TEXT,
    close_interval TEXT NOT NULL DEFAULT 'MANUAL',
    is_active INTEGER NOT NULL DEFAULT 1,
    sort_order INTEGER NOT NULL DEFAULT 0,
    signing_terminal_id INTEGER,
    created_at TEXT NOT NULL,
    CONSTRAINT fk_cash_book_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_cash_book_signing_terminal FOREIGN KEY (signing_terminal_id) REFERENCES terminals(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE kassenbuch_header (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_id INTEGER NOT NULL,
    cash_book_id INTEGER NOT NULL,
    counterparty_book_id INTEGER,
    transfer_id TEXT,
    employee_id TEXT NOT NULL,
    entry_type TEXT NOT NULL,
    beleg_nr TEXT NOT NULL,
    beleg_datum TEXT NOT NULL,
    belegtext TEXT NOT NULL,
    waehrung TEXT NOT NULL DEFAULT 'EUR',
    bu TEXT,
    gegenkonto TEXT,
    kost1 TEXT,
    kost2 TEXT,
    nachricht TEXT,
    late_booking_reason TEXT,
    total_amount TEXT NOT NULL,
    current_balance TEXT NOT NULL,
    tse_transaction_id INTEGER,
    zbon_id INTEGER,
    tse_signing_status TEXT NOT NULL DEFAULT 'PENDING',
    linked_document_id INTEGER,
    corrects_header_id INTEGER,
    correction_role TEXT,
    is_locked INTEGER NOT NULL DEFAULT 0,
    is_zbon_aggregate INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    CONSTRAINT kassenbuch_header_linked_document_id_unique UNIQUE (linked_document_id),
    CONSTRAINT fk_kassenbuch_header_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_kassenbuch_header_cash_book_id__id FOREIGN KEY (cash_book_id) REFERENCES cash_book(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_kassenbuch_header_counterparty_book_id__id FOREIGN KEY (counterparty_book_id) REFERENCES cash_book(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_kassenbuch_header_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_kassenbuch_header_tse_transaction_id__id FOREIGN KEY (tse_transaction_id) REFERENCES tse_transaction(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_kassenbuch_header_linked_document_id__id FOREIGN KEY (linked_document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_kassenbuch_header_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_kassenbuch_header_corrects_header_id__id FOREIGN KEY (corrects_header_id) REFERENCES kassenbuch_header(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE kassenbuch_line_item (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    header_id INTEGER NOT NULL,
    line_number INTEGER NOT NULL,
    vorz_betrag TEXT NOT NULL,
    ust_satz TEXT,
    belegtext TEXT,
    kostmenge TEXT,
    skonto TEXT,
    sub_balance TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'STANDARD',
    payment_type_id INTEGER,
    CONSTRAINT kassenbuch_line_item_header_id_line_number_unique UNIQUE (header_id, line_number),
    CONSTRAINT fk_kassenbuch_line_item_header_id__id FOREIGN KEY (header_id) REFERENCES kassenbuch_header(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_kassenbuch_line_item_payment_type_id__id FOREIGN KEY (payment_type_id) REFERENCES payment_type(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE employee_tip_payout (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    zbon_id INTEGER NOT NULL,
    employee_id TEXT NOT NULL,
    kassenbuch_header_id INTEGER,
    "method" TEXT NOT NULL DEFAULT 'CASH',
    amount TEXT NOT NULL,
    created_by_employee_id TEXT NOT NULL,
    created_at TEXT NOT NULL,
    reverses_payout_id INTEGER,
    CONSTRAINT employee_tip_payout_kassenbuch_header_id_unique UNIQUE (kassenbuch_header_id),
    CONSTRAINT employee_tip_payout_reverses_payout_id_unique UNIQUE (reverses_payout_id),
    CONSTRAINT employee_tip_payout_method_entry CHECK ((method = 'CASH') = (kassenbuch_header_id IS NOT NULL)),
    CONSTRAINT fk_employee_tip_payout_zbon_id__zbon_id FOREIGN KEY (zbon_id) REFERENCES zbon(zbon_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_employee_tip_payout_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_employee_tip_payout_kassenbuch_header_id__id FOREIGN KEY (kassenbuch_header_id) REFERENCES kassenbuch_header(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_employee_tip_payout_created_by_employee_id__employee_id FOREIGN KEY (created_by_employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_employee_tip_payout_reverses_payout_id__id FOREIGN KEY (reverses_payout_id) REFERENCES employee_tip_payout(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE cash_book_close (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    cash_book_id INTEGER NOT NULL,
    period_start TEXT NOT NULL,
    period_end TEXT NOT NULL,
    book_balance TEXT NOT NULL,
    counted_balance TEXT NOT NULL,
    difference TEXT NOT NULL,
    difference_header_id INTEGER,
    closed_by TEXT NOT NULL,
    closed_at TEXT NOT NULL,
    notes TEXT,
    CONSTRAINT fk_cash_book_close_cash_book_id__id FOREIGN KEY (cash_book_id) REFERENCES cash_book(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_cash_book_close_difference_header_id__id FOREIGN KEY (difference_header_id) REFERENCES kassenbuch_header(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_cash_book_close_closed_by__employee_id FOREIGN KEY (closed_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE UNIQUE INDEX tse_transaction_one_live_per_vorgang ON tse_transaction (reference_id, entity_type) WHERE state <> 'SUPERSEDED' AND reference_id IS NOT NULL AND entity_type IS NOT NULL;
CREATE INDEX idx_tse_transaction_reference ON tse_transaction (reference_id, entity_type);
CREATE INDEX idx_tse_tx_start_time ON tse_transaction (start_time);
CREATE INDEX idx_tse_queue_status_retry ON tse_signing_queue (signing_status, next_retry_at);
CREATE INDEX idx_tse_explanation_serial_range ON tse_explanation (tse_serial_hex, tanr_from, tanr_to);
CREATE UNIQUE INDEX tse_explanation_one_correction_per_entry ON tse_explanation (supersedes_id) WHERE supersedes_id IS NOT NULL;
CREATE INDEX idx_tse_export_archive_serial_tanr ON tse_export_archive (tse_serial_hex, tanr_from, tanr_to);
CREATE INDEX zbon_stamm_terminals_zbon_id ON zbon_stamm_terminals (zbon_id);
CREATE INDEX idx_zbon_promotion_zbon_id ON zbon_promotion_summary (zbon_id);
CREATE INDEX idx_cash_book_shop ON cash_book (shop_id);
CREATE UNIQUE INDEX idx_cash_book_one_fiscal_per_shop ON cash_book (shop_id) WHERE is_fiscal;
CREATE INDEX kassenbuch_header_shop_id ON kassenbuch_header (shop_id);
CREATE INDEX kassenbuch_header_beleg_nr ON kassenbuch_header (beleg_nr);
CREATE UNIQUE INDEX uq_kassenbuch_header_cash_book_beleg_nr ON kassenbuch_header (cash_book_id, beleg_nr);
CREATE INDEX kassenbuch_header_created_at ON kassenbuch_header (created_at);
CREATE INDEX kassenbuch_header_employee_id ON kassenbuch_header (employee_id);
CREATE INDEX idx_kassenbuch_header_cash_book ON kassenbuch_header (cash_book_id);
CREATE INDEX idx_kassenbuch_header_transfer ON kassenbuch_header (transfer_id);
CREATE INDEX idx_kassenbuch_header_corrects_header_id ON kassenbuch_header (corrects_header_id);
CREATE INDEX kassenbuch_line_item_header_id ON kassenbuch_line_item (header_id);
CREATE INDEX employee_tip_payout_zbon_id_employee_id ON employee_tip_payout (zbon_id, employee_id);
CREATE INDEX idx_cash_book_close_book ON cash_book_close (cash_book_id, period_end DESC);
CREATE TABLE business_partner (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_id INTEGER NOT NULL,
    "name" TEXT NOT NULL,
    legal_name TEXT,
    vat_id TEXT,
    tax_number TEXT,
    street TEXT,
    zip TEXT,
    city TEXT,
    country TEXT,
    email TEXT,
    phone TEXT,
    normalized_name TEXT NOT NULL,
    merged_into_partner_id INTEGER,
    is_active INTEGER NOT NULL DEFAULT 1,
    notes TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT,
    CONSTRAINT fk_business_partner_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_business_partner_merged_into_partner_id__id FOREIGN KEY (merged_into_partner_id) REFERENCES business_partner(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE supplier (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    partner_id INTEGER NOT NULL,
    creditor_no TEXT,
    sepa_creditor_id TEXT,
    default_account_no TEXT,
    default_bu_code TEXT,
    default_cost_center TEXT,
    payment_terms_days INTEGER,
    is_provisional INTEGER NOT NULL DEFAULT 0,
    is_active INTEGER NOT NULL DEFAULT 1,
    notes TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT,
    CONSTRAINT idx_supplier_partner_unique UNIQUE (partner_id),
    CONSTRAINT fk_supplier_partner_id__id FOREIGN KEY (partner_id) REFERENCES business_partner(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE supplier_bank_account (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    partner_id INTEGER NOT NULL,
    iban TEXT NOT NULL,
    bic TEXT,
    first_seen_on_invoice_id INTEGER,
    verified INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT idx_supplier_bank_account_partner_iban UNIQUE (partner_id, iban),
    CONSTRAINT fk_supplier_bank_account_partner_id__id FOREIGN KEY (partner_id) REFERENCES business_partner(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE bank_account (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_id INTEGER NOT NULL,
    iban TEXT NOT NULL,
    bic TEXT,
    bank_name TEXT,
    account_holder TEXT,
    ledger_account TEXT,
    currency TEXT NOT NULL DEFAULT 'EUR',
    is_active INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT,
    CONSTRAINT bank_account_iban_unique UNIQUE (iban),
    CONSTRAINT fk_bank_account_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE documents (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    filename TEXT NOT NULL,
    file_type TEXT NOT NULL,
    file_path TEXT NOT NULL,
    file_size INTEGER NOT NULL,
    uploaded_at TEXT NOT NULL,
    updated_at TEXT,
    uploaded_by TEXT NOT NULL,
    metadata_json TEXT,
    is_active INTEGER NOT NULL DEFAULT 1,
    content_hash TEXT NOT NULL,
    ocr_text TEXT,
    media_type TEXT NOT NULL DEFAULT 'application/pdf',
    processing_status TEXT NOT NULL DEFAULT 'NONE',
    processing_retry_count INTEGER NOT NULL DEFAULT 0,
    processing_error TEXT,
    processing_started_at INTEGER,
    CONSTRAINT documents_file_path_unique UNIQUE (file_path),
    CONSTRAINT fk_documents_uploaded_by__employee_id FOREIGN KEY (uploaded_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE document_links (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    document_id INTEGER NOT NULL,
    bank_statement_document_id INTEGER NOT NULL,
    linked_by TEXT NOT NULL,
    linked_at TEXT NOT NULL,
    notes TEXT,
    CONSTRAINT document_links_document_id_bank_statement_document_id_unique UNIQUE (document_id, bank_statement_document_id),
    CONSTRAINT fk_document_links_document_id__id FOREIGN KEY (document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_document_links_bank_statement_document_id__id FOREIGN KEY (bank_statement_document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE document_invoice_metadata (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    pdf_document_id INTEGER NOT NULL,
    vendor_name TEXT,
    invoice_number TEXT,
    invoice_date TEXT,
    due_date TEXT,
    net_amount TEXT,
    gross_amount TEXT,
    tax_amount TEXT,
    tax_rate TEXT,
    currency TEXT NOT NULL DEFAULT 'EUR',
    iban TEXT,
    payment_reference TEXT,
    supplier_city TEXT,
    vat_id TEXT,
    account_no TEXT,
    bp_account_no TEXT,
    delivery_date TEXT,
    booking_text TEXT,
    tax_line_items_json TEXT,
    line_items_json TEXT,
    payment_details_json TEXT,
    discount_terms_json TEXT,
    invoice_type TEXT,
    drawee_no TEXT,
    order_id TEXT,
    supplier_street TEXT,
    supplier_zip TEXT,
    supplier_country TEXT,
    supplier_phone TEXT,
    supplier_email TEXT,
    ship_to_country TEXT,
    ship_from_country TEXT,
    payment_conditions_text TEXT,
    paid_at TEXT,
    payment_dunning_block INTEGER NOT NULL DEFAULT 0,
    cost_category_id TEXT,
    cost_category_id2 TEXT,
    cost_amount TEXT,
    exchange_rate TEXT,
    eu_tax_rate TEXT,
    bu_code TEXT,
    type_of_receivable TEXT,
    delivery_date_start TEXT,
    delivery_date_end TEXT,
    additional_info_json TEXT,
    CONSTRAINT document_invoice_metadata_pdf_document_id_unique UNIQUE (pdf_document_id),
    CONSTRAINT fk_document_invoice_metadata_pdf_document_id__id FOREIGN KEY (pdf_document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE document_bank_statement_metadata (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    pdf_document_id INTEGER NOT NULL,
    bank_name TEXT,
    bic TEXT,
    iban TEXT,
    account_number TEXT,
    statement_number TEXT,
    statement_date TEXT,
    period_start TEXT,
    period_end TEXT,
    opening_balance TEXT,
    closing_balance TEXT,
    currency TEXT NOT NULL DEFAULT 'EUR',
    transactions_json TEXT,
    CONSTRAINT document_bank_statement_metadata_pdf_document_id_unique UNIQUE (pdf_document_id),
    CONSTRAINT fk_document_bank_statement_metadata_pdf_document_id__id FOREIGN KEY (pdf_document_id) REFERENCES documents(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE contract (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_id INTEGER NOT NULL,
    supplier_id INTEGER,
    "name" TEXT NOT NULL,
    description TEXT,
    expected_amount TEXT,
    tolerance_pct TEXT,
    tolerance_abs TEXT,
    "interval" TEXT NOT NULL,
    due_day INTEGER NOT NULL,
    due_weekday INTEGER,
    start_date TEXT NOT NULL,
    end_date TEXT,
    notice_period_days INTEGER,
    expects_invoice INTEGER NOT NULL DEFAULT 0,
    sepa_mandate_id TEXT,
    default_account_no TEXT,
    default_bu_code TEXT,
    default_cost_center TEXT,
    document_id INTEGER,
    is_active INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT,
    CONSTRAINT fk_contract_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_contract_supplier_id__id FOREIGN KEY (supplier_id) REFERENCES supplier(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_contract_document_id__id FOREIGN KEY (document_id) REFERENCES documents(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE invoice (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    source_document_id INTEGER,
    e_invoice_format TEXT,
    extraction_source TEXT NOT NULL DEFAULT 'MANUAL',
    invoice_number TEXT,
    issue_date TEXT,
    due_date TEXT,
    delivery_date TEXT,
    currency TEXT NOT NULL DEFAULT 'EUR',
    invoice_type_code TEXT NOT NULL DEFAULT '380',
    preceding_invoice_reference TEXT,
    buyer_reference TEXT,
    seller_name TEXT,
    seller_vat_id TEXT,
    seller_tax_number TEXT,
    seller_street TEXT,
    seller_zip TEXT,
    seller_city TEXT,
    seller_country TEXT,
    seller_phone TEXT,
    seller_email TEXT,
    supplier_id INTEGER,
    contract_id INTEGER,
    payment_iban TEXT,
    payment_reference TEXT,
    payment_terms_text TEXT,
    line_net_total TEXT,
    tax_exclusive_total TEXT,
    tax_total TEXT,
    tax_inclusive_total TEXT,
    amount_due TEXT,
    open_amount TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT,
    reviewed_at TEXT,
    CONSTRAINT fk_invoice_source_document_id__id FOREIGN KEY (source_document_id) REFERENCES documents(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_invoice_supplier_id__id FOREIGN KEY (supplier_id) REFERENCES supplier(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_invoice_contract_id__id FOREIGN KEY (contract_id) REFERENCES contract(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE invoice_line (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    invoice_id INTEGER NOT NULL,
    line_id TEXT NOT NULL,
    item_name TEXT NOT NULL,
    item_description TEXT,
    quantity TEXT NOT NULL,
    unit_code TEXT NOT NULL,
    net_unit_price TEXT NOT NULL,
    line_net_amount TEXT NOT NULL,
    vat_category_code TEXT NOT NULL,
    vat_rate TEXT NOT NULL,
    seller_item_id TEXT,
    buyer_item_id TEXT,
    item_standard_id TEXT,
    CONSTRAINT idx_invoice_line_invoice_id_line_id UNIQUE (invoice_id, line_id),
    CONSTRAINT fk_invoice_line_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE invoice_vat_breakdown (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    invoice_id INTEGER NOT NULL,
    vat_category_code TEXT NOT NULL,
    vat_rate TEXT NOT NULL,
    taxable_amount TEXT NOT NULL,
    vat_amount TEXT NOT NULL,
    exemption_reason_code TEXT,
    exemption_reason_text TEXT,
    description TEXT,
    CONSTRAINT fk_invoice_vat_breakdown_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE invoice_allowance_charge (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    invoice_id INTEGER NOT NULL,
    is_charge INTEGER NOT NULL,
    amount TEXT NOT NULL,
    base_amount TEXT,
    percentage TEXT,
    reason_code TEXT,
    reason_text TEXT,
    vat_category_code TEXT NOT NULL,
    vat_rate TEXT NOT NULL,
    CONSTRAINT fk_invoice_allowance_charge_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE invoice_booking (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    invoice_id INTEGER NOT NULL,
    account_no TEXT,
    bp_account_no TEXT,
    bu_code TEXT,
    booking_text TEXT,
    cost_category_id TEXT,
    cost_category_id2 TEXT,
    cost_amount TEXT,
    type_of_receivable TEXT,
    payment_dunning_block INTEGER NOT NULL DEFAULT 0,
    paid_at TEXT,
    CONSTRAINT idx_invoice_booking_invoice_id UNIQUE (invoice_id),
    CONSTRAINT fk_invoice_booking_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE contract_instalment (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    contract_id INTEGER NOT NULL,
    due_date TEXT NOT NULL,
    expected_amount TEXT,
    invoice_id INTEGER,
    status TEXT NOT NULL DEFAULT 'OPEN',
    open_amount TEXT,
    created_at TEXT NOT NULL,
    CONSTRAINT contract_instalment_contract_id_due_date_unique UNIQUE (contract_id, due_date),
    CONSTRAINT fk_contract_instalment_contract_id__id FOREIGN KEY (contract_id) REFERENCES contract(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_contract_instalment_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE bank_statement (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    source_document_id INTEGER,
    bank_account_id INTEGER,
    "format" TEXT NOT NULL DEFAULT 'manual',
    account_iban TEXT,
    account_bic TEXT,
    bank_name TEXT,
    account_number TEXT,
    statement_number TEXT,
    legal_sequence_number TEXT,
    statement_date TEXT,
    period_start TEXT,
    period_end TEXT,
    opening_balance TEXT,
    closing_balance TEXT,
    currency TEXT NOT NULL DEFAULT 'EUR',
    overlapping_statement_id INTEGER,
    created_at TEXT NOT NULL,
    updated_at TEXT,
    CONSTRAINT fk_bank_statement_source_document_id__id FOREIGN KEY (source_document_id) REFERENCES documents(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_bank_statement_bank_account_id__id FOREIGN KEY (bank_account_id) REFERENCES bank_account(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_bank_statement_overlapping_statement_id__id FOREIGN KEY (overlapping_statement_id) REFERENCES bank_statement(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE bank_statement_transaction (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    statement_id INTEGER NOT NULL,
    booking_date TEXT NOT NULL,
    value_date TEXT NOT NULL,
    amount TEXT NOT NULL,
    currency TEXT NOT NULL DEFAULT 'EUR',
    credit_debit TEXT NOT NULL,
    status TEXT,
    bank_tx_domain TEXT,
    bank_tx_family TEXT,
    bank_tx_subfamily TEXT,
    account_servicer_reference TEXT,
    end_to_end_id TEXT,
    mandate_id TEXT,
    creditor_id TEXT,
    counterparty_name TEXT,
    counterparty_iban TEXT,
    counterparty_bic TEXT,
    remittance_unstructured TEXT,
    remittance_structured_ref TEXT,
    reversal_indicator INTEGER NOT NULL DEFAULT 0,
    reversal_processed_at TEXT,
    raw_entry TEXT,
    open_amount TEXT,
    duplicate_of_transaction_id INTEGER,
    CONSTRAINT fk_bank_statement_transaction_statement_id__id FOREIGN KEY (statement_id) REFERENCES bank_statement(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_bank_statement_transaction_duplicate_of_transaction_id__id FOREIGN KEY (duplicate_of_transaction_id) REFERENCES bank_statement_transaction(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE datev_export_log (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    export_type TEXT NOT NULL,
    period_start TEXT NOT NULL,
    period_end TEXT NOT NULL,
    exported_at TEXT NOT NULL,
    exported_by_user_id TEXT NOT NULL,
    file_hash TEXT NOT NULL,
    file_name TEXT NOT NULL,
    "row_count" INTEGER NOT NULL,
    entry_count INTEGER NOT NULL,
    period_folder TEXT NOT NULL,
    "source" TEXT NOT NULL
);
CREATE TABLE issue_report_settings (
    id INTEGER NOT NULL PRIMARY KEY DEFAULT 1,
    "owner" TEXT,
    repo TEXT,
    api_base_url TEXT NOT NULL DEFAULT 'https://api.github.com',
    is_public INTEGER,
    use_update_token INTEGER NOT NULL DEFAULT 0,
    token_ciphertext TEXT,
    token_nonce TEXT,
    token_set_at TEXT,
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000Z'),
    CONSTRAINT issue_report_settings_singleton_chk CHECK (id = 1),
    CONSTRAINT issue_report_settings_token_pair_chk CHECK ((token_ciphertext IS NULL AND token_nonce IS NULL AND token_set_at IS NULL) OR (token_ciphertext IS NOT NULL AND token_nonce IS NOT NULL AND token_set_at IS NOT NULL))
);
CREATE TABLE debtor (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_id INTEGER NOT NULL,
    partner_id INTEGER NOT NULL,
    customer_id TEXT,
    debtor_no TEXT,
    default_revenue_account_no TEXT,
    default_bu_code TEXT,
    payment_terms_days INTEGER,
    is_active INTEGER NOT NULL DEFAULT 1,
    notes TEXT,
    einvoice_format TEXT NOT NULL DEFAULT 'NONE',
    created_at TEXT NOT NULL,
    updated_at TEXT,
    CONSTRAINT idx_debtor_partner_unique UNIQUE (partner_id),
    CONSTRAINT fk_debtor_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_debtor_partner_id__id FOREIGN KEY (partner_id) REFERENCES business_partner(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_debtor_customer_id__customer_id FOREIGN KEY (customer_id) REFERENCES customers(customer_id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE sales_invoice (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_id INTEGER NOT NULL,
    invoice_number TEXT,
    status TEXT NOT NULL DEFAULT 'DRAFT',
    revenue_origin TEXT NOT NULL,
    invoice_type_code TEXT NOT NULL DEFAULT '380',
    preceding_sales_invoice_id INTEGER,
    bill_id INTEGER,
    debtor_id INTEGER,
    buyer_name TEXT NOT NULL,
    buyer_vat_id TEXT,
    buyer_street TEXT,
    buyer_zip TEXT,
    buyer_city TEXT,
    buyer_country TEXT,
    buyer_email TEXT,
    seller_name TEXT,
    seller_vat_id TEXT,
    seller_tax_number TEXT,
    seller_street TEXT,
    seller_zip TEXT,
    seller_city TEXT,
    seller_country TEXT,
    issue_date TEXT NOT NULL,
    service_date TEXT NOT NULL,
    due_date TEXT,
    currency TEXT NOT NULL DEFAULT 'EUR',
    line_net_total TEXT,
    allowance_total TEXT,
    charge_total TEXT,
    tax_exclusive_total TEXT,
    tax_total TEXT,
    tax_inclusive_total TEXT,
    prepaid_amount TEXT,
    amount_due TEXT,
    open_amount TEXT,
    payment_terms_text TEXT,
    payment_reference TEXT,
    notes TEXT,
    tse_serial_number TEXT,
    tse_transaction_number INTEGER,
    tse_signature_counter INTEGER,
    tse_signature TEXT,
    tse_signature_algorithm TEXT,
    tse_log_time_format TEXT,
    tse_process_type TEXT,
    tse_start_time TEXT,
    tse_end_time TEXT,
    tse_timestamp INTEGER,
    tse_start_timestamp INTEGER,
    tse_qr_code_payload TEXT,
    issued_at TEXT,
    issued_by TEXT,
    cancelled_at TEXT,
    cancelled_by TEXT,
    cancellation_reason TEXT,
    document_id INTEGER,
    created_at TEXT NOT NULL,
    updated_at TEXT,
    CONSTRAINT sales_invoice_invoice_number_unique UNIQUE (invoice_number),
    CONSTRAINT fk_sales_invoice_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_sales_invoice_preceding_sales_invoice_id__id FOREIGN KEY (preceding_sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_sales_invoice_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_sales_invoice_debtor_id__id FOREIGN KEY (debtor_id) REFERENCES debtor(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_sales_invoice_issued_by__employee_id FOREIGN KEY (issued_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_sales_invoice_cancelled_by__employee_id FOREIGN KEY (cancelled_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_sales_invoice_document_id__id FOREIGN KEY (document_id) REFERENCES documents(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE sales_invoice_line (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    sales_invoice_id INTEGER NOT NULL,
    line_no INTEGER NOT NULL,
    item_name TEXT NOT NULL,
    item_description TEXT,
    quantity TEXT NOT NULL,
    unit_code TEXT NOT NULL DEFAULT 'C62',
    net_unit_price TEXT NOT NULL,
    line_net_amount TEXT NOT NULL,
    vat_rate TEXT NOT NULL,
    vat_category_code TEXT NOT NULL DEFAULT 'S',
    vat_amount TEXT NOT NULL,
    line_gross_amount TEXT NOT NULL,
    gross_unit_price TEXT NOT NULL DEFAULT '0.0000',
    source_order_item_id INTEGER,
    CONSTRAINT sales_invoice_line_no_unique UNIQUE (sales_invoice_id, line_no),
    CONSTRAINT fk_sales_invoice_line_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_sales_invoice_line_source_order_item_id__id FOREIGN KEY (source_order_item_id) REFERENCES t_order_item(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE sales_invoice_vat_breakdown (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    sales_invoice_id INTEGER NOT NULL,
    vat_category_code TEXT NOT NULL,
    vat_rate TEXT NOT NULL,
    taxable_amount TEXT NOT NULL,
    vat_amount TEXT NOT NULL,
    exemption_reason_text TEXT,
    CONSTRAINT fk_sales_invoice_vat_breakdown_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE sales_invoice_allowance_charge (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    sales_invoice_id INTEGER NOT NULL,
    "position" INTEGER NOT NULL,
    is_charge INTEGER NOT NULL,
    amount TEXT NOT NULL,
    base_amount TEXT,
    percentage TEXT,
    vat_category_code TEXT NOT NULL,
    vat_rate TEXT NOT NULL,
    vat_amount TEXT NOT NULL,
    gross_amount TEXT NOT NULL,
    reason_text TEXT,
    reason_code TEXT,
    bill_promotion_id INTEGER,
    CONSTRAINT sales_invoice_allowance_charge_position_unique UNIQUE (sales_invoice_id, "position"),
    CONSTRAINT fk_sales_invoice_allowance_charge_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_sales_invoice_allowance_charge_bill_promotion_id__id FOREIGN KEY (bill_promotion_id) REFERENCES bill_promotion(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE TABLE sales_invoice_booking (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    sales_invoice_id INTEGER NOT NULL,
    bp_account_no TEXT,
    revenue_account_no TEXT,
    bu_code TEXT,
    cost_center TEXT,
    booking_text TEXT,
    posted_at TEXT,
    CONSTRAINT sales_invoice_booking_invoice_unique UNIQUE (sales_invoice_id),
    CONSTRAINT fk_sales_invoice_booking_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE ar_number_sequence (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    prefix TEXT NOT NULL,
    "year" INTEGER NOT NULL,
    next_value INTEGER NOT NULL,
    CONSTRAINT ar_number_sequence_prefix_year_unique UNIQUE (prefix, "year")
);
CREATE TABLE payment_allocation (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    source_kind TEXT NOT NULL,
    bank_transaction_id INTEGER,
    kassenbuch_header_id INTEGER,
    bill_id INTEGER,
    target_kind TEXT NOT NULL,
    invoice_id INTEGER,
    sales_invoice_id INTEGER,
    contract_instalment_id INTEGER,
    counter_kassenbuch_header_id INTEGER,
    counter_bank_account_id INTEGER,
    amount TEXT NOT NULL,
    account_no TEXT,
    booking_text TEXT,
    matched_by TEXT NOT NULL,
    matched_signal TEXT,
    rule_id INTEGER,
    confidence TEXT,
    note TEXT,
    created_at TEXT NOT NULL,
    created_by TEXT,
    CONSTRAINT fk_payment_allocation_bank_transaction_id__id FOREIGN KEY (bank_transaction_id) REFERENCES bank_statement_transaction(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_allocation_kassenbuch_header_id__id FOREIGN KEY (kassenbuch_header_id) REFERENCES kassenbuch_header(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_allocation_bill_id__id FOREIGN KEY (bill_id) REFERENCES bill(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_allocation_invoice_id__id FOREIGN KEY (invoice_id) REFERENCES invoice(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_allocation_sales_invoice_id__id FOREIGN KEY (sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_allocation_contract_instalment_id__id FOREIGN KEY (contract_instalment_id) REFERENCES contract_instalment(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_allocation_counter_kassenbuch_header_id__id FOREIGN KEY (counter_kassenbuch_header_id) REFERENCES kassenbuch_header(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT fk_payment_allocation_counter_bank_account_id__id FOREIGN KEY (counter_bank_account_id) REFERENCES bank_account(id) ON DELETE SET NULL ON UPDATE RESTRICT
);
CREATE INDEX idx_business_partner_normalized_name ON business_partner (normalized_name);
CREATE INDEX idx_business_partner_vat_id ON business_partner (vat_id);
CREATE INDEX idx_business_partner_shop ON business_partner (shop_id);
CREATE INDEX idx_business_partner_merged_into ON business_partner (merged_into_partner_id);
CREATE INDEX idx_supplier_is_provisional ON supplier (is_provisional);
CREATE INDEX idx_supplier_bank_account_partner ON supplier_bank_account (partner_id);
CREATE INDEX idx_supplier_bank_account_iban ON supplier_bank_account (iban);
CREATE INDEX idx_bank_account_shop_id ON bank_account (shop_id);
CREATE INDEX documents_file_type ON documents (file_type);
CREATE INDEX documents_uploaded_at ON documents (uploaded_at);
CREATE INDEX documents_is_active ON documents (is_active);
CREATE INDEX documents_uploaded_by ON documents (uploaded_by);
CREATE INDEX documents_content_hash ON documents (content_hash);
CREATE INDEX documents_media_type ON documents (media_type);
CREATE INDEX documents_file_type_uploaded_at ON documents (file_type, uploaded_at);
CREATE INDEX idx_documents_processing_status_uploaded_at ON documents (processing_status, uploaded_at);
CREATE INDEX document_links_document_id ON document_links (document_id);
CREATE INDEX document_links_bank_statement_document_id ON document_links (bank_statement_document_id);
CREATE INDEX document_links_linked_by ON document_links (linked_by);
CREATE INDEX document_links_linked_at ON document_links (linked_at);
CREATE INDEX idx_contract_shop_id ON contract (shop_id);
CREATE INDEX idx_contract_supplier_id ON contract (supplier_id);
CREATE INDEX idx_contract_is_active ON contract (is_active);
CREATE INDEX idx_invoice_invoice_number ON invoice (invoice_number);
CREATE INDEX idx_invoice_issue_date ON invoice (issue_date);
CREATE INDEX idx_invoice_seller_name ON invoice (seller_name);
CREATE INDEX idx_invoice_source_document_id ON invoice (source_document_id);
CREATE INDEX idx_invoice_supplier_id ON invoice (supplier_id);
CREATE INDEX idx_invoice_contract_id ON invoice (contract_id);
CREATE INDEX idx_invoice_reviewed_at ON invoice (reviewed_at);
CREATE INDEX idx_invoice_open_amount ON invoice (open_amount);
CREATE INDEX idx_invoice_line_invoice_id ON invoice_line (invoice_id);
CREATE INDEX idx_invoice_vat_breakdown_invoice_id ON invoice_vat_breakdown (invoice_id);
CREATE INDEX idx_invoice_allowance_charge_invoice_id ON invoice_allowance_charge (invoice_id);
CREATE INDEX idx_contract_instalment_due_date ON contract_instalment (due_date);
CREATE INDEX idx_contract_instalment_invoice_id ON contract_instalment (invoice_id);
CREATE INDEX idx_bank_statement_source_document_id ON bank_statement (source_document_id);
CREATE INDEX idx_bank_statement_bank_account_id ON bank_statement (bank_account_id);
CREATE INDEX idx_bank_statement_account_iban ON bank_statement (account_iban);
CREATE INDEX idx_bank_statement_statement_date ON bank_statement (statement_date);
CREATE INDEX idx_bank_statement_overlapping_statement_id ON bank_statement (overlapping_statement_id);
CREATE INDEX idx_bank_statement_transaction_statement_id ON bank_statement_transaction (statement_id);
CREATE INDEX idx_bank_statement_transaction_value_date ON bank_statement_transaction (value_date);
CREATE INDEX idx_bank_statement_transaction_counterparty_iban ON bank_statement_transaction (counterparty_iban);
CREATE INDEX idx_bank_statement_transaction_open_amount ON bank_statement_transaction (open_amount);
CREATE INDEX idx_bank_statement_transaction_duplicate_of_transaction_id ON bank_statement_transaction (duplicate_of_transaction_id);
CREATE INDEX idx_debtor_shop_id ON debtor (shop_id);
CREATE INDEX idx_debtor_debtor_no ON debtor (debtor_no);
CREATE INDEX idx_debtor_customer_id ON debtor (customer_id);
CREATE INDEX idx_sales_invoice_shop_id ON sales_invoice (shop_id);
CREATE INDEX idx_sales_invoice_status ON sales_invoice (status);
CREATE INDEX idx_sales_invoice_bill_id ON sales_invoice (bill_id);
CREATE INDEX idx_sales_invoice_debtor_id ON sales_invoice (debtor_id);
CREATE INDEX idx_sales_invoice_issue_date ON sales_invoice (issue_date);
CREATE INDEX idx_sales_invoice_open_amount ON sales_invoice (open_amount);
CREATE UNIQUE INDEX sales_invoice_one_live_per_bill ON sales_invoice (bill_id) WHERE bill_id IS NOT NULL AND status <> 'CANCELLED';
CREATE INDEX idx_sales_invoice_line_invoice_id ON sales_invoice_line (sales_invoice_id);
CREATE INDEX idx_sales_invoice_vat_invoice_id ON sales_invoice_vat_breakdown (sales_invoice_id);
CREATE INDEX idx_sales_invoice_allowance_charge_invoice_id ON sales_invoice_allowance_charge (sales_invoice_id);
CREATE INDEX idx_payment_allocation_bank_transaction_id ON payment_allocation (bank_transaction_id);
CREATE INDEX idx_payment_allocation_kassenbuch_header_id ON payment_allocation (kassenbuch_header_id);
CREATE INDEX idx_payment_allocation_invoice_id ON payment_allocation (invoice_id);
CREATE INDEX idx_payment_allocation_contract_instalment_id ON payment_allocation (contract_instalment_id);
CREATE INDEX idx_payment_allocation_sales_invoice_id ON payment_allocation (sales_invoice_id);
CREATE INDEX idx_payment_allocation_bill_id ON payment_allocation (bill_id);
CREATE TABLE export_definition (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    shop_id INTEGER NOT NULL,
    "name" TEXT NOT NULL,
    subject_key TEXT NOT NULL,
    created_by_employee_id TEXT,
    date_from TEXT,
    date_to TEXT,
    enabled_toggles TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT,
    CONSTRAINT fk_export_definition_shop_id__shop_id FOREIGN KEY (shop_id) REFERENCES shop_info(shop_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE export_definition_field (
    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    definition_id INTEGER NOT NULL,
    field_key TEXT NOT NULL,
    "position" INTEGER NOT NULL,
    heading TEXT NOT NULL,
    CONSTRAINT fk_export_definition_field_definition_id__id FOREIGN KEY (definition_id) REFERENCES export_definition(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE TABLE time_entry (
    id TEXT NOT NULL PRIMARY KEY,
    employee_id TEXT NOT NULL,
    "date" TEXT NOT NULL,
    clock_in TEXT NOT NULL,
    clock_out TEXT,
    manual_entry INTEGER NOT NULL DEFAULT 0,
    cost_center_id TEXT,
    "comment" TEXT,
    "status" TEXT NOT NULL DEFAULT 'DRAFT',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    CONSTRAINT fk_time_entry_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_time_entry_cost_center_id__id FOREIGN KEY (cost_center_id) REFERENCES cost_center(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE time_break (
    id TEXT NOT NULL PRIMARY KEY,
    time_entry_id TEXT NOT NULL,
    break_start TEXT NOT NULL,
    break_end TEXT,
    CONSTRAINT fk_time_break_time_entry_id__id FOREIGN KEY (time_entry_id) REFERENCES time_entry(id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE time_approval (
    id TEXT NOT NULL PRIMARY KEY,
    employee_id TEXT NOT NULL,
    approved_by TEXT,
    period_year INTEGER NOT NULL,
    period_month INTEGER NOT NULL,
    submitted_at TEXT NOT NULL,
    approved_at TEXT,
    "status" TEXT NOT NULL DEFAULT 'SUBMITTED',
    rejection_reason TEXT,
    CONSTRAINT fk_time_approval_employee_id__employee_id FOREIGN KEY (employee_id) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_time_approval_approved_by__employee_id FOREIGN KEY (approved_by) REFERENCES employees(employee_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE TABLE wage_type (
    id TEXT NOT NULL PRIMARY KEY,
    "code" INTEGER NOT NULL,
    "name" TEXT NOT NULL,
    description TEXT,
    is_default INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT wage_type_code_unique UNIQUE (code)
);
CREATE INDEX idx_export_definition_shop ON export_definition (shop_id);
CREATE INDEX idx_export_definition_field_definition ON export_definition_field (definition_id);
CREATE UNIQUE INDEX uq_approval_employee_period ON time_approval (employee_id, period_year, period_month);
