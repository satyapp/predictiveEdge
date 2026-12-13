-- The NSE price band report a user uploaded for the date its bands take effect.
create table market_intelligence.nse_price_band_changes (
    user_id uuid not null,
    effective_date date not null,
    changes jsonb not null check (jsonb_typeof(changes) = 'array' and jsonb_array_length(changes) > 0),
    uploaded_at timestamptz not null,
    primary key (user_id, effective_date)
);
