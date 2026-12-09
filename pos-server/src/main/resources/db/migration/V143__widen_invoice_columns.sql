-- V143__widen_invoice_columns.sql
--
-- These columns were VARCHAR(10) while the country is free text: shop_info.shop_country (copied into
-- sales_invoice.seller_country when a bill is invoiced) allows 100 characters, and "Deutschland" has 11. Creating the
-- invoice failed with "value too long for type character varying(10)".
ALTER TABLE IF EXISTS sales_invoice ALTER COLUMN buyer_country TYPE VARCHAR(50);
ALTER TABLE IF EXISTS sales_invoice ALTER COLUMN seller_country TYPE VARCHAR(50);
ALTER TABLE IF EXISTS invoice ALTER COLUMN seller_country TYPE VARCHAR(50);
ALTER TABLE IF EXISTS business_partner ALTER COLUMN country TYPE VARCHAR(50);
-- The seller street is copied from shop_info.shop_address, which allows 500 characters.
ALTER TABLE IF EXISTS sales_invoice ALTER COLUMN seller_street TYPE VARCHAR(500);
