-- Keep the same five candidate rows per product. Rotate the two primary warehouses by destination.
UPDATE customer_addresses SET region_code='R'||((customer_id-1)%5);
DELETE FROM warehouse_delivery_regions;
INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
SELECT w.id,'R'||n,((w.id-1-n+5)%5+1)*5,30,
       CASE WHEN (w.id-1-n+5)%5<2 THEN 'PRIMARY' ELSE 'ALTERNATIVE' END
FROM warehouses w CROSS JOIN generate_series(0,4) n;
ANALYZE warehouse_delivery_regions;
