-- Synthetic development fixtures. This version is reserved for the local profile.
-- Never attach the local profile to a populated or non-development database.
DO $$
BEGIN
    IF current_database() <> 'warehouse_dev' THEN
        RAISE EXCEPTION 'Local seed requires the warehouse_dev database';
    END IF;

    IF EXISTS (SELECT 1 FROM customers)
        OR EXISTS (SELECT 1 FROM customer_addresses)
        OR EXISTS (SELECT 1 FROM products)
        OR EXISTS (SELECT 1 FROM warehouses)
        OR EXISTS (SELECT 1 FROM warehouse_delivery_regions)
        OR EXISTS (SELECT 1 FROM inventory)
        OR EXISTS (SELECT 1 FROM incoming_stocks)
        OR EXISTS (SELECT 1 FROM warehouse_capacities)
        OR EXISTS (SELECT 1 FROM orders)
        OR EXISTS (SELECT 1 FROM order_items)
        OR EXISTS (SELECT 1 FROM reservations)
        OR EXISTS (SELECT 1 FROM shipments)
        OR EXISTS (SELECT 1 FROM idempotency_keys) THEN
        RAISE EXCEPTION 'Local seed requires empty business tables';
    END IF;
END
$$;

SET LOCAL TIME ZONE 'Asia/Seoul';
SELECT setseed(20261216.0 / 2147483647);

INSERT INTO customers (id, name, phone_number) OVERRIDING SYSTEM VALUE
SELECT n, 'Dev customer ' || lpad(n::text, 3, '0'), 'DEV-' || lpad(n::text, 4, '0')
FROM generate_series(1, 100) AS n;

INSERT INTO customer_addresses
    (customer_id, recipient_name, phone_number, address, postal_code, region_code)
SELECT id, name, phone_number, 'Synthetic ' || region_code || ' address ' || id, '00000', region_code
FROM (
    SELECT id, name, phone_number,
        (ARRAY['DEV-GIMPO', 'DEV-GOYANG', 'DEV-BUCHEON', 'DEV-SIHEUNG', 'DEV-ANSAN'])[
            ((id - 1) % 5 + 1)::integer] AS region_code
    FROM customers
) AS addresses
ORDER BY id;

INSERT INTO products (id, name, unit_price, status) OVERRIDING SYSTEM VALUE
SELECT n, 'Dev product ' || lpad(n::text, 3, '0'),
    (floor(random() * 96) + 5) * 1000, 'ACTIVE'
FROM generate_series(1, 100) AS n;

INSERT INTO warehouses (id, name, region, daily_capacity) OVERRIDING SYSTEM VALUE
SELECT id, name, region, 250 + 50 * floor(random() * 5)::integer
FROM (VALUES
    (1, 'WH-01', 'Goyang'),
    (2, 'WH-02', 'Incheon'),
    (3, 'WH-03', 'Bucheon'),
    (4, 'WH-04', 'Siheung'),
    (5, 'WH-05', 'Ansan')
) AS centers(id, name, region)
ORDER BY id;

-- Fictional distance/time inputs, ordered by estimated road time.
WITH routes(region_code, warehouse_id, distance_km, estimated_minutes) AS (
    VALUES
        ('DEV-GIMPO',   1, 14.0, 25), ('DEV-GIMPO',   2, 21.0, 35), ('DEV-GIMPO',   3, 25.0, 42),
        ('DEV-GOYANG',  1,  8.0, 15), ('DEV-GOYANG',  3, 23.0, 38), ('DEV-GOYANG',  2, 29.0, 46),
        ('DEV-BUCHEON', 3,  6.0, 12), ('DEV-BUCHEON', 2, 14.0, 24), ('DEV-BUCHEON', 4, 18.0, 32),
        ('DEV-SIHEUNG', 4,  7.0, 13), ('DEV-SIHEUNG', 3, 17.0, 28), ('DEV-SIHEUNG', 5, 20.0, 34),
        ('DEV-ANSAN',   5,  8.0, 16), ('DEV-ANSAN',   4, 18.0, 30), ('DEV-ANSAN',   3, 32.0, 47)
), ranked AS (
    SELECT *, row_number() OVER (PARTITION BY region_code ORDER BY estimated_minutes, warehouse_id) AS rank
    FROM routes
)
INSERT INTO warehouse_delivery_regions (warehouse_id, region_code, distance_km, estimated_minutes, region_type)
SELECT warehouse_id, region_code, distance_km, estimated_minutes,
    CASE WHEN rank <= 2 THEN 'PRIMARY' ELSE 'ALTERNATIVE' END
FROM ranked;

INSERT INTO inventory (warehouse_id, product_id, physical_quantity)
SELECT w.id, p.id, floor(random() * 101)::integer
FROM warehouses w CROSS JOIN products p
ORDER BY w.id, p.id;

-- Seed relative to first startup, then preserve dates and quantities on restart.
INSERT INTO incoming_stocks (warehouse_id, product_id, expected_quantity, expected_arrival_at, status)
SELECT w.id, p.id, 10 + floor(random() * 41)::integer,
    CURRENT_TIMESTAMP + (6 + floor(random() * 67)::integer) * INTERVAL '1 hour', 'SCHEDULED'
FROM warehouses w CROSS JOIN products p
WHERE p.id % 5 = 0
ORDER BY w.id, p.id;

INSERT INTO warehouse_capacities (warehouse_id, capacity_date, capacity)
SELECT w.id, CURRENT_DATE + n, w.daily_capacity
FROM warehouses w CROSS JOIN generate_series(0, 13) AS n
ORDER BY w.id, n;

-- Advance identity sequences after inserting the reserved fixture IDs.
ALTER TABLE customers ALTER COLUMN id RESTART WITH 101;
ALTER TABLE products ALTER COLUMN id RESTART WITH 101;
ALTER TABLE warehouses ALTER COLUMN id RESTART WITH 6;
