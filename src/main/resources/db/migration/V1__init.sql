CREATE TABLE users (
  id uuid PRIMARY KEY,
  role text NOT NULL CHECK (role IN ('customer','restaurant','rider','admin')),
  email text UNIQUE,
  password_hash text,
  name text,
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE restaurants (
  id uuid PRIMARY KEY REFERENCES users,
  name text NOT NULL,
  lat double precision NOT NULL,
  lng double precision NOT NULL
);

CREATE TABLE riders (
  id uuid PRIMARY KEY REFERENCES users,
  capacity int NOT NULL DEFAULT 2 CHECK (capacity > 0),
  reserved int NOT NULL DEFAULT 0,
  CONSTRAINT slots_within_capacity CHECK (reserved >= 0 AND reserved <= capacity)  -- INVARIANT 2
);

CREATE TABLE orders (
  id uuid PRIMARY KEY,
  customer_id uuid NOT NULL REFERENCES users,
  restaurant_id uuid NOT NULL REFERENCES restaurants,
  status text NOT NULL DEFAULT 'PLACED'
    CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
  payment_status text NOT NULL DEFAULT 'PENDING'
    CHECK (payment_status IN ('PENDING','PAID','REFUND_PENDING')),
  total bigint NOT NULL CHECK (total > 0),               -- minor units (paise)
  pickup_lat double precision NOT NULL,                  -- snapshot of restaurant position
  pickup_lng double precision NOT NULL,
  drop_lat double precision NOT NULL,
  drop_lng double precision NOT NULL,
  rider_id uuid REFERENCES riders,                       -- set once, by Dispatch only
  cancelled_by text,
  cancel_reason text,
  created_at timestamptz NOT NULL DEFAULT now(),
  accepted_at timestamptz,
  ready_at timestamptz,
  assigned_at timestamptz,
  picked_up_at timestamptz,
  delivered_at timestamptz,
  CHECK (status NOT IN ('ACCEPTED','READY','PICKED_UP','DELIVERED') OR payment_status = 'PAID')  -- INVARIANT 4
);
CREATE INDEX idx_orders_customer_created ON orders (customer_id, created_at DESC);
CREATE INDEX idx_orders_restaurant_status ON orders (restaurant_id, status);
CREATE INDEX idx_orders_rider_active ON orders (rider_id) WHERE status IN ('READY','PICKED_UP');

CREATE TABLE order_items (
  order_id uuid NOT NULL REFERENCES orders,
  line_no int NOT NULL,
  name text NOT NULL,
  qty int NOT NULL CHECK (qty > 0),
  unit_price bigint NOT NULL CHECK (unit_price >= 0),
  PRIMARY KEY (order_id, line_no)
);

CREATE TABLE idempotency_keys (
  customer_id uuid NOT NULL,
  key text NOT NULL,
  request_hash text NOT NULL,
  order_id uuid NOT NULL REFERENCES orders,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (customer_id, key)  -- INVARIANT 5
);

CREATE TABLE payment_events (          -- order_id has no FK on purpose: events for unknown orders are recorded too
  event_id text PRIMARY KEY,
  order_id uuid,
  amount bigint NOT NULL,
  outcome text NOT NULL DEFAULT 'RECEIVED'
    CHECK (outcome IN ('RECEIVED','PAID','AMOUNT_MISMATCH','REFUND_PENDING','UNKNOWN_ORDER','IGNORED')),
  received_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE order_events (            -- append-only history: audit, support answers, delay classification
  id bigserial PRIMARY KEY,
  order_id uuid NOT NULL REFERENCES orders,
  type text NOT NULL,
  actor text,
  data jsonb,
  at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_order_events_order_id ON order_events (order_id, id);

CREATE TABLE dispatch_jobs (
  id bigserial PRIMARY KEY,
  order_id uuid NOT NULL REFERENCES orders,
  status text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','DONE')),
  attempt int NOT NULL DEFAULT 0,
  run_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX one_queued_job_per_order ON dispatch_jobs (order_id) WHERE status = 'QUEUED';
CREATE INDEX idx_dispatch_jobs_run_at ON dispatch_jobs (run_at) WHERE status = 'QUEUED';

CREATE TABLE offers (
  id uuid PRIMARY KEY,
  order_id uuid NOT NULL REFERENCES orders,
  rider_id uuid NOT NULL REFERENCES riders,
  status text NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING','ACCEPTED','COMPLETED','DECLINED','EXPIRED','CANCELLED')),
  distance_m int,
  created_at timestamptz NOT NULL DEFAULT now(),
  expires_at timestamptz NOT NULL,
  responded_at timestamptz
);
CREATE UNIQUE INDEX one_pending_offer_per_order ON offers (order_id) WHERE status = 'PENDING';                    -- INVARIANT 1
CREATE UNIQUE INDEX one_accepted_offer_per_order ON offers (order_id) WHERE status IN ('ACCEPTED','COMPLETED');   -- INVARIANT 1
CREATE INDEX idx_offers_rider_live ON offers (rider_id) WHERE status IN ('PENDING','ACCEPTED');
CREATE INDEX idx_offers_expires_pending ON offers (expires_at) WHERE status = 'PENDING';
