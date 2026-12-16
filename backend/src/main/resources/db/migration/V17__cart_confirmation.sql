-- Also valid for carts created before V17. JSON clients can round-trip every allowed version exactly.
ALTER TABLE carts ADD COLUMN cart_version BIGINT NOT NULL DEFAULT 0
    CONSTRAINT chk_cart_version CHECK (cart_version BETWEEN 0 AND 9007199254740991);
