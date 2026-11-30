create table if not exists orders (
    id uuid primary key,
    sku text not null,
    status text not null default 'PLACED'
);

create table if not exists shipments (
    order_id uuid primary key references orders(id),
    status text not null
);
