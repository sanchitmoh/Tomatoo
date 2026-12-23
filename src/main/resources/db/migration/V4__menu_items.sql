CREATE TABLE IF NOT EXISTS menu_items (
  id uuid PRIMARY KEY,
  restaurant_id uuid NOT NULL REFERENCES restaurants,
  name text NOT NULL,
  price_paise bigint NOT NULL CHECK (price_paise > 0),
  active boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_menu_items_restaurant_active
  ON menu_items (restaurant_id, active);
