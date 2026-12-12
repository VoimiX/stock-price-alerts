create schema if not exists tp;

alter table if exists public.stocks set schema tp;
alter table if exists public.prices set schema tp;
alter table if exists public.watches set schema tp;
alter table if exists public.muted set schema tp;
alter table if exists public.messages set schema tp;
alter table if exists public.message_delivery set schema tp;
alter table if exists public.quote_polls set schema tp;
alter table if exists public.bot_cursor set schema tp;
alter table if exists public.recovery set schema tp;
alter table if exists public.market_outages set schema tp;
alter table if exists public.feedback set schema tp;
alter table if exists public.feedback_drafts set schema tp;
alter table if exists public.bot_users set schema tp;
