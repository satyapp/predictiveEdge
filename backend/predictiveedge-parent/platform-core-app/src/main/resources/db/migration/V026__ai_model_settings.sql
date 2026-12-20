-- The AI models each user chose in Settings. A user without a row uses the defaults (Ollama for Level 1).
create table chart_intelligence.ai_model_settings (
    user_id uuid primary key,
    pre_open_level_one varchar(16) not null check (pre_open_level_one in ('OLLAMA', 'HAIKU')),
    updated_at timestamptz not null
);
