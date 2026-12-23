ALTER TABLE orders
  ADD COLUMN IF NOT EXISTS first_eta_seconds int;
