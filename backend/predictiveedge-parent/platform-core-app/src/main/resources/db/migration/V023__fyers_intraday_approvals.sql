create table market_intelligence.fyers_intraday_approvals (
    user_id uuid not null,
    trading_date date not null,
    symbols text[] not null check (cardinality(symbols) > 0),
    uploaded_at timestamptz not null,
    primary key (user_id, trading_date)
);
