-- Strict control: each of the 64 VUs owns a different nearest primary route.
-- Every product-1 request also locks the same four shared inventory rows.
INSERT INTO warehouses(name,region,daily_capacity)
SELECT 'Private-'||n,'LOAD',100000 FROM generate_series(1,64) n ORDER BY n;
INSERT INTO warehouse_capacities(warehouse_id,capacity_date,capacity)
SELECT id,(SELECT capacity_date FROM warehouse_capacities WHERE warehouse_id=1),daily_capacity
FROM warehouses WHERE id>5;
INSERT INTO inventory(warehouse_id,product_id,physical_quantity)
SELECT id,1,100000 FROM warehouses WHERE id>5 ORDER BY id;
UPDATE customer_addresses SET region_code='V'||customer_id WHERE customer_id<=64;
INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
SELECT w.id,'V'||n,CASE WHEN w.id>5 THEN 5 ELSE 5+5*w.id END,30,
       CASE WHEN w.id>5 OR w.id=1 THEN 'PRIMARY' ELSE 'ALTERNATIVE' END
FROM warehouses w CROSS JOIN generate_series(1,64) n
WHERE w.id<=4 OR w.id=n+5;
ANALYZE;
