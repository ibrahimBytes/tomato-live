CREATE TABLE actors (
    id uuid PRIMARY KEY,
    role text NOT NULL CHECK (role IN ('CUSTOMER','RESTAURANT','RIDER','ADMIN'))
);
CREATE TABLE riders (
    id uuid PRIMARY KEY REFERENCES actors(id),
    capacity integer NOT NULL CHECK (capacity > 0),
    active_count integer NOT NULL DEFAULT 0 CHECK (active_count >= 0 AND active_count <= capacity),
    latitude double precision CHECK (latitude BETWEEN -90 AND 90),
    longitude double precision CHECK (longitude BETWEEN -180 AND 180),
    last_ping timestamptz
);
CREATE INDEX riders_last_ping_idx ON riders(last_ping);
CREATE TABLE orders (
    id uuid PRIMARY KEY,
    customer_id uuid NOT NULL REFERENCES actors(id),
    restaurant_id uuid NOT NULL REFERENCES actors(id),
    idempotency_key text NOT NULL,
    request_hash text NOT NULL,
    status text NOT NULL CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
    total numeric(12,2) NOT NULL CHECK (total >= 0),
    paid boolean NOT NULL DEFAULT false,
    rider_id uuid REFERENCES riders(id),
    pickup_lat double precision NOT NULL CHECK (pickup_lat BETWEEN -90 AND 90),
    pickup_lng double precision NOT NULL CHECK (pickup_lng BETWEEN -180 AND 180),
    drop_lat double precision NOT NULL CHECK (drop_lat BETWEEN -90 AND 90),
    drop_lng double precision NOT NULL CHECK (drop_lng BETWEEN -180 AND 180),
    UNIQUE(customer_id, idempotency_key)
);
CREATE TABLE offers (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders(id),
    rider_id uuid NOT NULL REFERENCES riders(id),
    expires_at timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN ('PENDING','ACCEPTED','EXPIRED','CANCELLED'))
);
CREATE UNIQUE INDEX one_pending_offer_per_order ON offers(order_id) WHERE status='PENDING';
CREATE UNIQUE INDEX one_accepted_offer_per_order ON offers(order_id) WHERE status='ACCEPTED';
CREATE TABLE dispatch_jobs (
    order_id uuid PRIMARY KEY REFERENCES orders(id),
    run_after timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX dispatch_due_idx ON dispatch_jobs(run_after);
CREATE TABLE payment_events (
    event_id text PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders(id),
    received_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE orders ADD COLUMN created_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE orders ADD COLUMN updated_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE offers ADD COLUMN created_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX orders_rider_status_idx ON orders(rider_id,status);
CREATE INDEX offers_rider_status_idx ON offers(rider_id,status,expires_at);
CREATE INDEX offers_order_rider_idx ON offers(order_id,rider_id);
CREATE TABLE event_outbox (
    id bigserial PRIMARY KEY,
    kind text NOT NULL,
    order_id uuid NOT NULL REFERENCES orders(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);
CREATE INDEX event_outbox_pending_idx ON event_outbox(id) WHERE published_at IS NULL;
CREATE INDEX riders_position_idx ON riders(latitude,longitude) WHERE latitude IS NOT NULL AND longitude IS NOT NULL;
