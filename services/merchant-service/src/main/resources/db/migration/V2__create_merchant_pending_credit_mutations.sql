CREATE TABLE merchant_pending_credit_mutations (
    id              UUID           PRIMARY KEY,
    merchant_id     UUID           NOT NULL,
    transaction_id  UUID           NOT NULL,
    amount          DECIMAL(19, 2) NOT NULL,
    created_at      TIMESTAMPTZ    NOT NULL,

    CONSTRAINT fk_merchant_pending_credit_mutations_merchant
        FOREIGN KEY (merchant_id)
        REFERENCES merchants (id)
        ON DELETE CASCADE,

    CONSTRAINT merchant_pending_credit_mutations_amount_positive
        CHECK (amount > 0),

    CONSTRAINT uq_merchant_pending_credit_mutations_merchant_transaction
        UNIQUE (merchant_id, transaction_id)
);