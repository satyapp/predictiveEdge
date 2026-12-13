-- NSE's complete price band list (EQ series) a user uploaded for the date it applies to.
-- bands maps each symbol to its band in percent, or to null when NSE lists no fixed band.
create table market_intelligence.nse_price_band_lists (
    user_id uuid not null,
    effective_date date not null,
    bands jsonb not null check (jsonb_typeof(bands) = 'object'),
    uploaded_at timestamptz not null,
    primary key (user_id, effective_date)
);
