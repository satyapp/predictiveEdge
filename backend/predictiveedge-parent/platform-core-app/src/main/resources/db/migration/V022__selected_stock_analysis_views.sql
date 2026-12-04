create table market_intelligence.selected_stock_analysis_view (
    selection_id uuid not null references market_intelligence.selected_stock (selection_id),
    horizon varchar(32) not null check (horizon in ('INTRADAY', 'SHORT_TERM_POSITIONAL', 'LONG_TERM_POSITIONAL')),
    generated_at timestamptz not null,
    result_json jsonb not null check (jsonb_typeof(result_json) = 'object'),
    primary key (selection_id, horizon)
);
