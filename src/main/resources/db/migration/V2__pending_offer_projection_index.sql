-- Accelerate refresh of the short-lived pending-offer read projection.
CREATE INDEX pending_offers_expires_idx ON offers(expires_at, rider_id) WHERE status='PENDING';
