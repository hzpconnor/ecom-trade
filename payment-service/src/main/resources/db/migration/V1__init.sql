create table payments (
    id uuid primary key,
    order_id uuid not null,
    user_id uuid not null,
    amount_cents bigint not null,
    currency varchar(3) not null,
    method varchar(20) not null,
    status varchar(20) not null,
    attempt_no integer not null,
    expires_at timestamptz not null,
    completed_at timestamptz,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    constraint chk_payments_attempt check (attempt_no >= 1)
);

create index idx_payments_order on payments (order_id, attempt_no desc);
create index idx_payments_user on payments (user_id);
create index idx_payments_status_expires on payments (status, expires_at);

-- One pending payment per order at a time (ecom-contracts/domain.md).
create unique index uq_payments_pending on payments (order_id) where status = 'PENDING';

create table refunds (
    id uuid primary key,
    payment_id uuid not null unique,
    order_id uuid not null,
    user_id uuid not null,
    amount_cents bigint not null,
    reason varchar(200) not null,
    status varchar(20) not null,
    created_at timestamptz not null default now(),
    completed_at timestamptz
);

create index idx_refunds_order on refunds (order_id);
create index idx_refunds_created_at on refunds (created_at desc);

-- Transactional outbox and consumer idempotency, from ecom-commons OutboxSchema.
create table if not exists outbox_events (
    id uuid primary key,
    topic varchar(120) not null,
    event_type varchar(120) not null,
    aggregate_id uuid not null,
    version integer not null default 1,
    payload text not null,
    status varchar(20) not null default 'PENDING',
    trace_id varchar(64),
    attempts integer not null default 0,
    created_at timestamptz not null default now(),
    sent_at timestamptz
);

create index if not exists idx_outbox_events_pending
    on outbox_events (created_at)
    where status = 'PENDING';

create table if not exists processed_events (
    consumer_group varchar(120) not null,
    event_id uuid not null,
    processed_at timestamptz not null default now(),
    primary key (consumer_group, event_id)
);
