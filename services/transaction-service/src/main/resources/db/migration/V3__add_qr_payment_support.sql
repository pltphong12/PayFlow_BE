ALTER TABLE transactions
    ADD COLUMN merchant_id UUID,
    ADD COLUMN qr_id UUID,
    ALTER COLUMN receiver_user_id DROP NOT NULL,
    DROP CONSTRAINT transactions_type_check,
    ADD CONSTRAINT transactions_type_check
        CHECK (type IN ('TRANSFER', 'QR_PAYMENT')),
    ADD CONSTRAINT transactions_receiver_check CHECK (
        (type = 'TRANSFER'
            AND receiver_user_id IS NOT NULL
            AND merchant_id IS NULL
            AND qr_id IS NULL)
        OR
        (type = 'QR_PAYMENT'
            AND receiver_user_id IS NULL
            AND merchant_id IS NOT NULL
            AND qr_id IS NOT NULL)
    );

ALTER TABLE saga_steps
    DROP CONSTRAINT saga_steps_name_check,
    ADD CONSTRAINT saga_steps_name_check
        CHECK (step_name IN ('DEBIT_SENDER', 'CREDIT_RECEIVER', 'CREDIT_MERCHANT_PENDING'));
