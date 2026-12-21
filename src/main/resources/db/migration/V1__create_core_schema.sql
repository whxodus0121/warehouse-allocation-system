CREATE TABLE customers (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    phone_number VARCHAR(30) NOT NULL
);

CREATE TABLE customer_addresses (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id BIGINT NOT NULL REFERENCES customers ON DELETE RESTRICT,
    recipient_name VARCHAR(100) NOT NULL,
    phone_number VARCHAR(30) NOT NULL,
    address VARCHAR(255) NOT NULL,
    detail_address VARCHAR(255),
    postal_code VARCHAR(20) NOT NULL,
    region_code VARCHAR(20) NOT NULL
);

CREATE TABLE products (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    unit_price NUMERIC(19, 2) NOT NULL CHECK (unit_price >= 0),
    status VARCHAR(30) NOT NULL CHECK (status IN ('ACTIVE', 'INACTIVE'))
);

CREATE TABLE warehouses (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    region VARCHAR(100) NOT NULL,
    daily_capacity INTEGER NOT NULL CHECK (daily_capacity >= 0)
);

CREATE TABLE warehouse_delivery_regions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    warehouse_id BIGINT NOT NULL REFERENCES warehouses ON DELETE RESTRICT,
    region_code VARCHAR(20) NOT NULL,
    distance_km NUMERIC(10, 3) NOT NULL CHECK (distance_km >= 0),
    estimated_minutes INTEGER NOT NULL CHECK (estimated_minutes >= 0),
    region_type VARCHAR(30) NOT NULL CHECK (region_type IN ('PRIMARY', 'ALTERNATIVE')),
    UNIQUE (warehouse_id, region_code)
);

CREATE TABLE warehouse_capacities (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    warehouse_id BIGINT NOT NULL REFERENCES warehouses ON DELETE RESTRICT,
    capacity_date DATE NOT NULL,
    capacity INTEGER NOT NULL CHECK (capacity >= 0),
    allocated_capacity INTEGER NOT NULL DEFAULT 0 CHECK (allocated_capacity BETWEEN 0 AND capacity),
    UNIQUE (warehouse_id, capacity_date)
);

CREATE TABLE inventory (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    warehouse_id BIGINT NOT NULL REFERENCES warehouses ON DELETE RESTRICT,
    product_id BIGINT NOT NULL REFERENCES products ON DELETE RESTRICT,
    physical_quantity INTEGER NOT NULL CHECK (physical_quantity >= 0),
    reserved_quantity INTEGER NOT NULL DEFAULT 0 CHECK (reserved_quantity BETWEEN 0 AND physical_quantity),
    UNIQUE (product_id, warehouse_id)
);

CREATE TABLE incoming_stocks (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    warehouse_id BIGINT NOT NULL REFERENCES warehouses ON DELETE RESTRICT,
    product_id BIGINT NOT NULL REFERENCES products ON DELETE RESTRICT,
    expected_quantity INTEGER NOT NULL CHECK (expected_quantity > 0),
    reserved_quantity INTEGER NOT NULL DEFAULT 0 CHECK (reserved_quantity BETWEEN 0 AND expected_quantity),
    received_quantity INTEGER CHECK (received_quantity >= 0),
    expected_arrival_at TIMESTAMPTZ,
    received_at TIMESTAMPTZ,
    status VARCHAR(30) NOT NULL CHECK (status IN ('SCHEDULED', 'DELAYED', 'RECEIVED', 'CANCELLED')),
    CHECK (status <> 'SCHEDULED' OR expected_arrival_at IS NOT NULL),
    CHECK (status NOT IN ('RECEIVED', 'CANCELLED') OR reserved_quantity = 0),
    CHECK ((status = 'RECEIVED' AND received_at IS NOT NULL AND received_quantity IS NOT NULL)
        OR (status <> 'RECEIVED' AND received_at IS NULL AND received_quantity IS NULL))
);

CREATE TABLE orders (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id BIGINT NOT NULL REFERENCES customers ON DELETE RESTRICT,
    status VARCHAR(30) NOT NULL CHECK (status IN (
        'PENDING', 'CONFIRMED', 'SHIPPING', 'DELIVERED', 'CANCELLED', 'EXPIRED'
    )),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL CHECK (expires_at > created_at),
    delivery_deadline TIMESTAMPTZ NOT NULL,
    total_amount NUMERIC(19, 2) NOT NULL CHECK (total_amount >= 0),
    recipient_name VARCHAR(100) NOT NULL,
    phone_number VARCHAR(30) NOT NULL,
    address VARCHAR(255) NOT NULL,
    detail_address VARCHAR(255),
    postal_code VARCHAR(20) NOT NULL,
    region_code VARCHAR(20) NOT NULL
);

CREATE TABLE order_items (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES orders ON DELETE RESTRICT,
    product_id BIGINT NOT NULL REFERENCES products ON DELETE RESTRICT,
    product_name VARCHAR(255) NOT NULL,
    unit_price NUMERIC(19, 2) NOT NULL CHECK (unit_price >= 0),
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    cancelled_quantity INTEGER NOT NULL DEFAULT 0 CHECK (cancelled_quantity BETWEEN 0 AND quantity),
    UNIQUE (order_id, product_id)
);

CREATE TABLE shipments (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES orders ON DELETE RESTRICT,
    warehouse_id BIGINT NOT NULL REFERENCES warehouses ON DELETE RESTRICT,
    scheduled_shipping_date DATE NOT NULL,
    shipped_at TIMESTAMPTZ,
    delivered_at TIMESTAMPTZ,
    recovered_at TIMESTAMPTZ,
    status VARCHAR(30) NOT NULL CHECK (status IN (
        'READY', 'SHIPPED', 'INTERCEPT_REQUESTED', 'DELIVERED', 'CANCELLED', 'RECOVERED'
    )),
    CHECK ((status IN ('READY', 'CANCELLED')) = (shipped_at IS NULL)),
    CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL)),
    CHECK ((status = 'RECOVERED') = (recovered_at IS NOT NULL)),
    CHECK (delivered_at >= shipped_at),
    CHECK (recovered_at >= shipped_at)
);

CREATE TABLE reservations (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_item_id BIGINT NOT NULL REFERENCES order_items ON DELETE RESTRICT,
    inventory_id BIGINT REFERENCES inventory ON DELETE RESTRICT,
    incoming_stock_id BIGINT REFERENCES incoming_stocks ON DELETE RESTRICT,
    shipment_id BIGINT REFERENCES shipments ON DELETE RESTRICT,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    status VARCHAR(30) NOT NULL CHECK (status IN (
        'HELD', 'CONFIRMED', 'SHORTFALL', 'SHIPPED', 'CANCELLED',
        'EXPIRED', 'REALLOCATED', 'SUPERSEDED', 'RECOVERED'
    )),
    created_at TIMESTAMPTZ NOT NULL,
    priority_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_reservation_source CHECK ((inventory_id IS NOT NULL) <> (incoming_stock_id IS NOT NULL)),
    CHECK (status NOT IN ('HELD', 'SHORTFALL', 'EXPIRED') OR shipment_id IS NULL),
    CHECK (status NOT IN ('SHIPPED', 'RECOVERED') OR (inventory_id IS NOT NULL AND shipment_id IS NOT NULL))
);

CREATE TABLE idempotency_keys (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    requester_id VARCHAR(128) NOT NULL,
    operation VARCHAR(80) NOT NULL,
    request_key VARCHAR(100) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_status INTEGER,
    response_body TEXT,
    response_location TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL CHECK (expires_at > created_at),
    UNIQUE (requester_id, operation, request_key)
);

CREATE INDEX idx_orders_expiry ON orders (expires_at, id) WHERE status = 'PENDING';
CREATE INDEX idx_reservations_item ON reservations (order_item_id);
CREATE INDEX idx_reservations_incoming_priority ON reservations (incoming_stock_id, priority_at, id);
CREATE INDEX idx_reservations_shipment ON reservations (shipment_id);
CREATE INDEX idx_shipments_order ON shipments (order_id);
CREATE INDEX idx_incoming_product_arrival ON incoming_stocks (product_id, expected_arrival_at);
CREATE INDEX idx_idempotency_expiry ON idempotency_keys (expires_at);
