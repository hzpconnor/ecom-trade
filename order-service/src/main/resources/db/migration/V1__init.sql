create table orders (
    id uuid primary key,
    order_no varchar(20) not null unique,
    user_id uuid not null,
    status varchar(20) not null,
    items_total_cents bigint not null,
    promotion_discount_cents bigint not null default 0,
    coupon_discount_cents bigint not null default 0,
    discount_total_cents bigint not null default 0,
    payable_cents bigint not null,
    currency varchar(3) not null,
    coupon_code varchar(32),
    payment_id uuid,
    shipping_address text not null,
    remark varchar(200),
    cancel_reason varchar(200),
    expires_at timestamptz not null,
    paid_at timestamptz,
    shipped_at timestamptz,
    completed_at timestamptz,
    cancelled_at timestamptz,
    refunded_at timestamptz,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    version integer not null default 0
);

create index idx_orders_user_created on orders (user_id, created_at desc);
create index idx_orders_status_expires on orders (status, expires_at);

create table order_items (
    id uuid primary key,
    order_id uuid not null references orders (id) on delete cascade,
    sku_id uuid not null,
    product_id uuid not null,
    product_title varchar(200) not null,
    sku_code varchar(64) not null,
    specs text,
    image_url varchar(500),
    unit_price_cents bigint not null,
    quantity integer not null,
    line_discount_cents bigint not null default 0,
    line_payable_cents bigint not null,
    constraint chk_order_items_quantity check (quantity >= 1)
);

create index idx_order_items_order on order_items (order_id);

create table order_status_history (
    id uuid primary key,
    order_id uuid not null references orders (id) on delete cascade,
    from_status varchar(20),
    to_status varchar(20) not null,
    reason varchar(300),
    created_at timestamptz not null default now()
);

create index idx_order_status_history_order on order_status_history (order_id, created_at);

-- Idempotency-Key of POST /api/v1/orders, unique per user.
create table idempotency_keys (
    user_id uuid not null,
    key varchar(64) not null,
    order_id uuid not null,
    created_at timestamptz not null default now(),
    primary key (user_id, key)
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
