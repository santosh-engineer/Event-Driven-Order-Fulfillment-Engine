-- Seed inventory for local development, demos, and integration smoke tests.
-- Prices are in paise (100 paise = 1 INR).

INSERT INTO inventory (sku, name, unit_price_paise, on_hand, reserved)
VALUES
    ('SKU-KB-001', 'Mechanical Keyboard 75%',   649900, 25, 0),
    ('SKU-MS-002', 'Wireless Ergonomic Mouse',  299900, 40, 0),
    ('SKU-MN-003', 'USB-C Monitor Hub',         349900, 30, 0),
    ('SKU-HD-004', 'Noise-Cancelling Headset',  899900, 15, 0),
    ('SKU-ST-005', 'Aluminum Laptop Stand',     199900, 50, 0),
    ('SKU-CB-006', 'Braided USB-C Cable 2m',     79900, 100, 0)
ON CONFLICT (sku) DO NOTHING;
