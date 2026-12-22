create schema if not exists tp;
set search_path to tp;

create table if not exists admin_login_failures (
    id bigint generated always as identity primary key,
    attempted_at timestamptz not null default now(),
    login varchar(128),
    ip inet not null,
    country varchar(2)
);
alter table admin_login_failures add column if not exists password_length integer;
create index if not exists admin_login_failures_time on admin_login_failures(attempted_at);

create table if not exists stocks (
    id integer generated always as identity primary key,
    market text not null,
    symbol text not null,
    name text,
    unique (market, symbol)
);

create table if not exists prices (
    stock_id integer not null references stocks(id),
    ts bigint not null,
    price numeric not null,
    primary key (stock_id, ts)
);

alter table prices add column if not exists open_price numeric;
alter table prices add column if not exists turnover numeric;

create table if not exists rsi_state (
    stock_id integer primary key references stocks(id) on delete cascade,
    ts bigint not null,
    rsi double precision check (rsi between 0 and 100),
    zone text not null check (zone in ('LOW', 'NORMAL', 'HIGH'))
);

create table if not exists watches (
    symbol text not null,
    days integer not null,
    threshold numeric not null,
    zone integer not null default 0,
    checked bigint not null default 0,
    automatic boolean not null default false,
    alert_ts bigint,
    alert_price numeric,
    primary key (symbol, days)
);

create table if not exists muted (symbol text primary key);

create table if not exists messages (
    id bigserial primary key,
    stock_id integer references stocks(id),
    body text not null
);

alter table messages add column if not exists chat_id bigint;
alter table messages add column if not exists photo bytea;
alter table messages add column if not exists reply_markup jsonb;
alter table messages add column if not exists reply_type text not null default 'other'
    check (reply_type in ('other', 'top'));

create table if not exists message_delivery (
    message_id bigint primary key references messages(id) on delete cascade,
    attempts integer not null,
    next_attempt_at timestamptz,
    last_error text
);

create table if not exists quote_polls (
    market text primary key,
    finished bigint not null,
    total integer not null,
    updated integer not null,
    failed integer not null,
    last_data bigint
);

create table if not exists gateway_receipts (
    update_id bigint primary key,
    processed_at timestamptz not null default now()
);

create table if not exists bot_cursor (
    id integer primary key,
    next_id bigint not null
);

create table if not exists recovery (
    symbol text primary key,
    stopped_at bigint not null,
    base_ts bigint not null,
    base_price numeric not null,
    ready boolean not null default false,
    reported boolean not null default false,
    triggered boolean not null default false,
    loaded bigint not null default 0,
    final_price numeric
);

create table if not exists market_outages (
    market text primary key,
    started bigint not null,
    notified boolean not null default false
);

create table if not exists feedback (
    id bigserial primary key,
    chat_id bigint not null,
    body text not null,
    created_at timestamptz not null default now(),
    reply_message_id bigint unique references messages(id) on delete set null
);

create table if not exists feedback_drafts (
    chat_id bigint primary key,
    ticket_id bigint,
    expires_at timestamptz not null
);

create table if not exists bot_users (
    telegram_id bigint primary key,
    username text,
    first_name text,
    created_at timestamptz not null,
    last_active_at timestamptz not null,
    commands_count bigint not null default 0,
    is_blocked boolean not null default false
);

create table if not exists user_activity (
    id bigint generated always as identity primary key,
    telegram_id bigint not null references bot_users(telegram_id) on delete cascade,
    update_id bigint unique,
    event_at timestamptz not null,
    recorded_at timestamptz not null default clock_timestamp(),
    action varchar(40) not null
);
create index if not exists user_activity_event_at_idx on user_activity(event_at);

create table if not exists failed_updates (
    update_id bigint primary key,
    payload text not null,
    attempts integer not null,
    error_type text not null,
    failed_at timestamptz not null default now()
);

create table if not exists delivery_daily (
    day date not null,
    outcome text not null,
    total bigint not null,
    primary key (day, outcome)
);

create table if not exists metric_samples (
    ts bigint primary key,
    cpu real,
    ram bigint,
    swap bigint,
    db_bytes bigint not null,
    active integer not null,
    hits bigint not null,
    misses bigint not null
);

alter table metric_samples add column if not exists process_cpu real;

create table if not exists api_latency (
    ts bigint not null references metric_samples(ts) on delete cascade,
    ms integer not null,
    requests bigint not null,
    primary key (ts, ms)
);

create table if not exists network_hourly (
    ts bigint primary key check (ts % 3600 = 0),
    metrics jsonb not null,
    sampled_at bigint not null
);
