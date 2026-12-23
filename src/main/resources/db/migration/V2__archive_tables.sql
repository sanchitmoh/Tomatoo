CREATE TABLE IF NOT EXISTS offers_archive (
  id uuid PRIMARY KEY,
  order_id uuid NOT NULL,
  rider_id uuid NOT NULL,
  status text NOT NULL,
  distance_m int,
  created_at timestamptz NOT NULL,
  expires_at timestamptz NOT NULL,
  responded_at timestamptz,
  archived_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS order_events_archive (
  id bigint PRIMARY KEY,
  order_id uuid NOT NULL,
  type text NOT NULL,
  actor text,
  data jsonb,
  at timestamptz NOT NULL,
  archived_at timestamptz NOT NULL DEFAULT now()
);
