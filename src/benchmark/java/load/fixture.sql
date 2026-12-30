-- Only executed on the disposable V4 database created by OrderLoad.
DO $$
BEGIN
    IF current_database() <> 'order_load_isolated' THEN
        RAISE EXCEPTION 'Unexpected benchmark target';
    END IF;
END $$;
TRUNCATE reallocation_jobs, reservations, shipments, order_items, orders, inventory, incoming_stocks,
         warehouse_capacities, warehouse_delivery_regions, warehouses, products,
         customer_addresses, customers, idempotency_keys RESTART IDENTITY;
SELECT setseed(0.301492);
INSERT INTO customers(name,phone_number) SELECT 'C'||n,'TEST' FROM generate_series(1,100) n;
INSERT INTO customer_addresses(customer_id,recipient_name,phone_number,address,postal_code,region_code)
SELECT id,name,'TEST','TEST-'||id,'00000','LOAD' FROM customers ORDER BY id;
INSERT INTO products(name,unit_price,status) SELECT 'P'||n,100,'ACTIVE' FROM generate_series(1,100) n;
INSERT INTO warehouses(name,region,daily_capacity) SELECT 'W'||n,'LOAD',100000 FROM generate_series(1,5) n;
INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
SELECT id,'LOAD',id*5,30,CASE WHEN id<=2 THEN 'PRIMARY' ELSE 'ALTERNATIVE' END FROM warehouses;
INSERT INTO warehouse_capacities(warehouse_id,capacity_date,capacity)
SELECT id,DATE '@day',daily_capacity FROM warehouses;
INSERT INTO inventory(warehouse_id,product_id,physical_quantity)
SELECT w.id,p.id,@units + CASE WHEN w.id=1 THEN 1 ELSE 0 END
FROM warehouses w CROSS JOIN products p ORDER BY p.id,w.id;
-- One valid paid right per product at W1. Only the excess can be allocated.
INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,received_quantity,received_at,status)
SELECT 1,id,1,0,statement_timestamp(),'RECEIVED' FROM products ORDER BY id;
INSERT INTO orders(customer_id,status,created_at,expires_at,delivery_deadline,total_amount,
                   recipient_name,phone_number,address,postal_code,region_code)
SELECT 100,'CONFIRMED',statement_timestamp()-interval '20 minutes',statement_timestamp()-interval '10 minutes',
       TIMESTAMPTZ '@day 20:00+09',100,'C100','TEST','TEST-100','00000','LOAD' FROM products;
INSERT INTO order_items(order_id,product_id,product_name,unit_price,quantity)
SELECT id,id,name,100,1 FROM products ORDER BY id;
INSERT INTO reservations(order_item_id,incoming_stock_id,quantity,status,created_at,priority_at)
SELECT id,id,1,'SHORTFALL',statement_timestamp(),statement_timestamp()-random()*interval '10 minutes'
FROM products ORDER BY id;
ANALYZE;
