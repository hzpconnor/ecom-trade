create table stock (
    sku_id uuid primary key,
    available_qty integer not null default 0,
    reserved_qty integer not null default 0,
    updated_at timestamptz not null default now(),
    version integer not null default 0,
    constraint chk_stock_available_non_negative check (available_qty >= 0),
    constraint chk_stock_reserved_non_negative check (reserved_qty >= 0)
);

create table reservations (
    id uuid primary key,
    order_id uuid not null,
    sku_id uuid not null,
    quantity integer not null,
    status varchar(20) not null,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    constraint uq_reservations_order_sku unique (order_id, sku_id),
    constraint chk_reservations_quantity check (quantity >= 1)
);

create index idx_reservations_order on reservations (order_id);
create index idx_reservations_created_at on reservations (created_at desc);

-- A refund restock does not change the reservation status (RESERVED -> COMMITTED | RELEASED is the
-- whole state machine), so the order id is remembered here to make a repeated order.refunded a no-op.
create table restock_log (
    order_id uuid primary key,
    restocked_at timestamptz not null default now()
);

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

-- Demo stock of ecom-contracts/demo-data.md. Seeded rows publish no events and the insert is
-- idempotent, so restarting the service never resets stock that has moved.
insert into stock (sku_id, available_qty, reserved_qty) values
    ('33333333-3333-4333-8333-333333333301', 50, 0),
    ('33333333-3333-4333-8333-333333333302', 30, 0),
    ('33333333-3333-4333-8333-333333333303', 100, 0),
    ('33333333-3333-4333-8333-333333333304', 200, 0),
    ('33333333-3333-4333-8333-333333333305', 150, 0)
on conflict (sku_id) do nothing;
