-- 009: Ventas por concepto (productos y servicios), cliente generico y piezas pendientes.
-- Ejecutar completo, una sola vez, en Supabase Dashboard > SQL Editor.
-- Es idempotente: se puede volver a ejecutar sin duplicar datos.
--
-- Incluye:
--   A. Piezas ya aplicadas en produccion pero sin migracion versionada:
--      "IsDelete" en members/payments y tabla "MemberConfiguration".
--   B. Cliente generico por organizacion (members.is_generic).
--   C. Catalogo de conceptos (public.concepts).
--   D. Ventas por concepto en payments (concept_id, quantity, unit_price,
--      customer_name, vigencia opcional, abonos con pending_amount).
--   E. Trigger de traslapes y vista member_payment_summary ignorando conceptos.

begin;

-- ---------------------------------------------------------------------------
-- A. Eliminacion logica y tarifas por miembro
-- ---------------------------------------------------------------------------

alter table public.members
  add column if not exists "IsDelete" boolean not null default false;

alter table public.payments
  add column if not exists "IsDelete" boolean not null default false;

create table if not exists public."MemberConfiguration" (
  "Id" uuid primary key default gen_random_uuid(),
  "MemberId" uuid not null references public.members(id) on delete cascade,
  "SettingName" text not null default 'PlaymentSetting',
  "value" jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default timezone('utc', now()),
  updated_at timestamptz not null default timezone('utc', now()),
  unique ("MemberId", "SettingName")
);

alter table public."MemberConfiguration" enable row level security;

drop policy if exists "member_configuration_read" on public."MemberConfiguration";
create policy "member_configuration_read"
on public."MemberConfiguration" for select to authenticated
using (
  exists (
    select 1 from public.members m
    where m.id = "MemberId"
      and public.is_organization_member(m.organization_id)
  )
);

drop policy if exists "member_configuration_write" on public."MemberConfiguration";
create policy "member_configuration_write"
on public."MemberConfiguration" for all to authenticated
using (
  exists (
    select 1 from public.members m
    where m.id = "MemberId"
      and public.has_organization_role(
        m.organization_id,
        array['owner','admin','staff']::public.organization_role[]
      )
  )
)
with check (
  exists (
    select 1 from public.members m
    where m.id = "MemberId"
      and public.has_organization_role(
        m.organization_id,
        array['owner','admin','staff']::public.organization_role[]
      )
  )
);

grant select, insert, update, delete on public."MemberConfiguration" to authenticated;

-- ---------------------------------------------------------------------------
-- B. Cliente generico ("Cliente general") por organizacion
-- ---------------------------------------------------------------------------

alter table public.members
  add column if not exists is_generic boolean not null default false;

create unique index if not exists members_one_generic_per_organization_idx
  on public.members (organization_id)
  where is_generic;

create or replace function public.ensure_generic_member(target_organization_id uuid)
returns void
language plpgsql
security definer
set search_path = public
as $$
begin
  insert into public.members (organization_id, full_name, status, is_generic, notes)
  values (
    target_organization_id,
    'Cliente general',
    'active',
    true,
    'Cliente generico para ventas a personas que no son miembros.'
  )
  on conflict do nothing;
end;
$$;

create or replace function public.create_generic_member_for_organization()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
begin
  perform public.ensure_generic_member(new.id);
  return new;
end;
$$;

drop trigger if exists organizations_create_generic_member on public.organizations;
create trigger organizations_create_generic_member
after insert on public.organizations
for each row execute function public.create_generic_member_for_organization();

-- Organizaciones existentes.
select public.ensure_generic_member(o.id) from public.organizations o;

-- ---------------------------------------------------------------------------
-- C. Catalogo de conceptos
-- ---------------------------------------------------------------------------

create table if not exists public.concepts (
  id uuid primary key default gen_random_uuid(),
  organization_id uuid not null references public.organizations(id) on delete cascade,
  name text not null check (length(trim(name)) > 0),
  kind text not null default 'service' check (kind in ('service', 'product')),
  default_price_nio numeric(12, 2) check (default_price_nio is null or default_price_nio >= 0),
  default_price_usd numeric(12, 2) check (default_price_usd is null or default_price_usd >= 0),
  is_active boolean not null default true,
  "IsDelete" boolean not null default false,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (id, organization_id)
);

create index if not exists concepts_organization_idx on public.concepts(organization_id);

drop trigger if exists concepts_touch_updated_at on public.concepts;
create trigger concepts_touch_updated_at
before update on public.concepts
for each row execute function public.touch_updated_at();

alter table public.concepts enable row level security;

drop policy if exists "concepts_read" on public.concepts;
create policy "concepts_read"
on public.concepts for select to authenticated
using (public.is_organization_member(organization_id));

drop policy if exists "concepts_write" on public.concepts;
create policy "concepts_write"
on public.concepts for all to authenticated
using (
  public.has_organization_role(
    organization_id,
    array['owner','admin']::public.organization_role[]
  )
)
with check (
  public.has_organization_role(
    organization_id,
    array['owner','admin']::public.organization_role[]
  )
);

grant select, insert, update, delete on public.concepts to authenticated;
revoke all on public.concepts from anon;

-- ---------------------------------------------------------------------------
-- D. Ventas por concepto en payments
-- ---------------------------------------------------------------------------

alter table public.payments
  add column if not exists concept_id uuid,
  add column if not exists quantity integer not null default 1,
  add column if not exists unit_price numeric(12, 2),
  add column if not exists customer_name text;

do $$ begin
  alter table public.payments
    add constraint payments_concept_fk foreign key (concept_id, organization_id)
    references public.concepts(id, organization_id);
exception when duplicate_object then null; end $$;

do $$ begin
  alter table public.payments
    add constraint payments_quantity_check check (quantity > 0);
exception when duplicate_object then null; end $$;

do $$ begin
  alter table public.payments
    add constraint payments_unit_price_check check (unit_price is null or unit_price >= 0);
exception when duplicate_object then null; end $$;

create index if not exists payments_concept_idx on public.payments(concept_id);

-- La vigencia es opcional: solo las ventas por concepto no la tienen.
alter table public.payments alter column valid_from drop not null;
alter table public.payments alter column valid_until drop not null;

-- Permite el tipo 'concept'.
alter table public.payments drop constraint if exists payments_type_check;
alter table public.payments
  add constraint payments_type_check check (
    payment_type in (
      'monthly_fee', 'enrollment', 'class_package', 'personal_training', 'other', 'concept'
    )
  );

-- Con concepto: sin vigencia. Sin concepto: vigencia obligatoria (comportamiento actual).
alter table public.payments drop constraint if exists payments_concept_validity_check;
alter table public.payments
  add constraint payments_concept_validity_check check (
    (
      concept_id is null
      and payment_type <> 'concept'
      and valid_from is not null
      and valid_until is not null
    )
    or (
      concept_id is not null
      and payment_type = 'concept'
      and valid_from is null
      and valid_until is null
    )
  );

comment on column public.payments.concept_id is
  'Concepto vendido (producto o servicio). Nulo en mensualidades y demas pagos con vigencia.';
comment on column public.payments.quantity is
  'Cantidad vendida. Total de la venta = quantity * unit_price; saldo = pending_amount.';
comment on column public.payments.customer_name is
  'Nombre del cliente cuando la venta es al Cliente general.';

-- ---------------------------------------------------------------------------
-- E. Traslapes y vista de resumen ignoran las ventas por concepto
-- ---------------------------------------------------------------------------

create or replace function public.prevent_overlapping_payment_validity()
returns trigger
language plpgsql
set search_path = public
as $$
begin
  if new.concept_id is not null or new.valid_from is null or new.valid_until is null then
    return new;
  end if;

  perform pg_advisory_xact_lock(
    hashtextextended(new.organization_id::text || ':' || new.member_id::text, 0)
  );

  if exists (
    select 1
    from public.payments existing
    where existing.organization_id = new.organization_id
      and existing.member_id = new.member_id
      and existing.id is distinct from new.id
      and existing.concept_id is null
      and existing."IsDelete" = false
      and existing.valid_from <= new.valid_until
      and existing.valid_until >= new.valid_from
  ) then
    raise exception using
      errcode = '23P01',
      message = 'Ya existe un pago para este miembro dentro del período de vigencia seleccionado.',
      hint = 'Selecciona fechas que no se superpongan con otro pago.';
  end if;

  return new;
end;
$$;

drop trigger if exists payments_prevent_overlapping_validity on public.payments;
create trigger payments_prevent_overlapping_validity
before insert or update of organization_id, member_id, valid_from, valid_until, concept_id, "IsDelete"
on public.payments
for each row execute function public.prevent_overlapping_payment_validity();

drop view if exists public.member_payment_summary;

create view public.member_payment_summary
with (security_invoker = true)
as
select
  m.id as member_id,
  m.organization_id,
  m.full_name,
  m.document_number,
  m.email,
  m.phone,
  m.status as member_status,
  last_payment.id as last_payment_id,
  last_payment.amount as last_amount,
  last_payment.pending_amount as last_pending_amount,
  last_payment.currency as last_currency,
  last_payment.paid_on as last_paid_on,
  last_payment.payment_type as last_payment_type,
  last_payment.payment_method as last_payment_method,
  last_payment.valid_from as last_valid_from,
  last_payment.valid_until as last_valid_until
from public.members m
left join lateral (
  select
    p.id,
    p.amount,
    p.pending_amount,
    p.currency,
    p.paid_on,
    p.payment_type,
    p.payment_method,
    p.valid_from,
    p.valid_until
  from public.payments p
  where p.organization_id = m.organization_id
    and p.member_id = m.id
    and p.concept_id is null
    and p."IsDelete" = false
  order by p.valid_until desc, p.created_at desc
  limit 1
) last_payment on true
where m."IsDelete" = false
  and m.is_generic = false;

grant select on public.member_payment_summary to authenticated;

commit;

notify pgrst, 'reload schema';
