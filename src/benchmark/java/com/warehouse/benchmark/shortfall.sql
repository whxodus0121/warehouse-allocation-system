-- Run only on a fresh Testcontainers schema. The runner substitutes the two integer parameters.
SELECT setseed(0.301492);
CREATE TEMP TABLE epoch AS
SELECT statement_timestamp() AS t, (statement_timestamp() AT TIME ZONE 'Asia/Seoul')::date AS day;

INSERT INTO customers(name, phone_number) VALUES ('fixture', 'synthetic');
INSERT INTO products(name, unit_price, status) SELECT 'P'||i, 1, 'ACTIVE' FROM generate_series(1,10) i;
INSERT INTO warehouses(name, region, daily_capacity) SELECT 'W'||i, 'TEST', 100000 FROM generate_series(1,10) i;
INSERT INTO warehouse_delivery_regions(warehouse_id, region_code, distance_km, estimated_minutes, region_type)
SELECT id, 'TEST', id, 30, CASE WHEN id=1 THEN 'PRIMARY' ELSE 'ALTERNATIVE' END FROM warehouses;
INSERT INTO warehouse_capacities(warehouse_id, capacity_date, capacity)
SELECT id, day+d, daily_capacity FROM warehouses CROSS JOIN epoch CROSS JOIN generate_series(0,1) d;
INSERT INTO inventory(warehouse_id, product_id, physical_quantity)
SELECT x%10+1, x/10+1, 100000 FROM generate_series(0,99) x ORDER BY x;

-- Each consecutive set of 100 sources covers all warehouse/product pairs once.
INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,received_quantity,
                            expected_arrival_at,received_at,status)
SELECT x%10+1, x%100/10+1, 1000, CASE WHEN x/100%5<>4 THEN 900 END,
       CASE WHEN x/100%5<>4 THEN t-interval '1 hour' ELSE t+interval '2 hours' END,
       CASE WHEN x/100%5<>4 THEN t-interval '1 hour' END,
       CASE WHEN x/100%5<>4 THEN 'RECEIVED' ELSE 'SCHEDULED' END
FROM generate_series(0,@size/10-1) x CROSS JOIN epoch ORDER BY x;

-- A seeded permutation scatters the claims through the heap.
CREATE TEMP TABLE fixture AS
WITH numbered AS (
    SELECT i, row_number() OVER (ORDER BY random(),i)::int-1 AS j
    FROM generate_series(1,@size) i
), pairs AS (
    SELECT i, j, j<@size/100 AS active,
           CASE WHEN j>=@size/100 THEN i%100
                WHEN @skew=0 THEN j%100
                WHEN j%2=0 THEN 0 ELSE 1+(j/2)%99 END AS k,
           1+floor(random()*5)::int AS q,
           CASE WHEN @skew=1 THEN j/2 ELSE j/100 END % (@size/1000*4/5) AS lot
    FROM numbered
)
SELECT *, (lot/4*5 + lot%4)*100+k+1 AS source FROM pairs ORDER BY i;
ANALYZE fixture;

INSERT INTO orders(customer_id,status,created_at,expires_at,delivery_deadline,total_amount,
                   recipient_name,phone_number,address,postal_code,region_code)
SELECT 1, CASE WHEN active THEN 'CONFIRMED' ELSE 'CANCELLED' END,
       t-interval '2 hours', t-interval '110 minutes', (day+1+time '20:00') AT TIME ZONE 'Asia/Seoul',
       q, 'fixture','synthetic','test','00000','TEST'
FROM fixture CROSS JOIN epoch ORDER BY i;
INSERT INTO order_items(order_id,product_id,product_name,unit_price,quantity,cancelled_quantity)
SELECT i,k/10+1,'P'||(k/10+1),1,q,CASE WHEN active THEN 0 ELSE q END FROM fixture ORDER BY i;
INSERT INTO reservations(order_item_id,inventory_id,incoming_stock_id,quantity,status,created_at,priority_at)
SELECT i, CASE WHEN NOT active THEN k+1 END, CASE WHEN active THEN source END, q,
       CASE WHEN active THEN 'SHORTFALL' ELSE 'CANCELLED' END,
       CASE WHEN active THEN t-interval '1 hour' ELSE t-interval '2 hours' END,
       t-interval '2 hours'+(j%120)*interval '1 second'
FROM fixture CROSS JOIN epoch ORDER BY i;
INSERT INTO reallocation_jobs(reservation_id) SELECT i FROM fixture WHERE active;
ALTER TABLE inventory ADD COLUMN protected_total bigint NOT NULL DEFAULT 0 CHECK (protected_total>=0);
UPDATE inventory SET protected_total=coalesce((SELECT sum(q) FROM fixture WHERE active AND k+1=inventory.id),0);
DROP TABLE fixture;
DROP INDEX idx_shortfall_source;
DROP INDEX idx_incoming_origin;
