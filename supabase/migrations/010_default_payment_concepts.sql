-- 010: Clasificacion manual de conceptos por organizacion y soporte en formulario de pagos.
-- Ejecutar completo en Supabase Dashboard > SQL Editor.
-- Es idempotente y no crea conceptos automaticamente.
--
-- Incluye:
--   A. Nueva columna system_code en public.concepts ('monthly_fee', 'enrollment' o null).
--   B. Elimina cualquier automatismo de una version preliminar de esta migracion.
--      El administrador debe registrar y clasificar manualmente los conceptos de cada organizacion.
--   C. Proteccion en base de datos para conceptos clasificados como base.
--   D. Ajuste de constraint de vigencia, trigger de traslapes y vista de resumen para
--      permitir concept_id en Mensualidad (con vigencia) y omitir vigencia en los demas conceptos.

begin;

-- ---------------------------------------------------------------------------
-- A. Nueva columna system_code en public.concepts
-- ---------------------------------------------------------------------------

alter table public.concepts
  add column if not exists system_code text;

alter table public.concepts drop constraint if exists concepts_system_code_check;
alter table public.concepts
  add constraint concepts_system_code_check check (
    system_code is null or system_code in ('monthly_fee', 'enrollment')
  );

create unique index if not exists concepts_org_system_code_idx
  on public.concepts (organization_id, system_code)
  where system_code is not null;

comment on column public.concepts.system_code is
  'Clasificacion funcional asignada manualmente por organizacion: monthly_fee, enrollment o null para conceptos regulares.';

-- ---------------------------------------------------------------------------
-- B. Desactivar creacion automatica de conceptos
-- ---------------------------------------------------------------------------

drop trigger if exists organizations_create_default_concepts on public.organizations;
drop function if exists public.create_default_concepts_for_organization();
drop function if exists public.ensure_default_concepts(uuid);

-- ---------------------------------------------------------------------------
-- C. Impedir baja o desactivacion accidental de los conceptos por defecto
-- ---------------------------------------------------------------------------

create or replace function public.protect_default_concepts()
returns trigger
language plpgsql
set search_path = public
as $$
begin
  if tg_op = 'DELETE' and old.system_code is not null then
    raise exception 'Los conceptos por defecto (Mensualidad y Matrícula) no se pueden eliminar.';
  end if;

  if tg_op = 'UPDATE' and old.system_code is not null then
    if new."IsDelete" = true or new.is_active = false then
      raise exception 'Los conceptos por defecto (Mensualidad y Matrícula) deben permanecer activos.';
    end if;
    new.system_code := old.system_code;
  end if;

  return new;
end;
$$;

drop trigger if exists concepts_protect_defaults on public.concepts;
create trigger concepts_protect_defaults
before update or delete on public.concepts
for each row execute function public.protect_default_concepts();

-- ---------------------------------------------------------------------------
-- D. Vigencia solo para Mensualidad; demas conceptos sin vigencia
-- ---------------------------------------------------------------------------

alter table public.payments drop constraint if exists payments_concept_validity_check;
alter table public.payments
  add constraint payments_concept_validity_check check (
    (
      valid_from is not null
      and valid_until is not null
      and valid_until >= valid_from
    )
    or (
      concept_id is not null
      and valid_from is null
      and valid_until is null
    )
  );

create or replace function public.prevent_overlapping_payment_validity()
returns trigger
language plpgsql
set search_path = public
as $$
begin
  -- Solo los pagos con vigencia (Mensualidad) validan superposicion de fechas.
  if new.valid_from is null or new.valid_until is null or new."IsDelete" = true then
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
      and existing."IsDelete" = false
      and existing.valid_from is not null
      and existing.valid_until is not null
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
    and p.valid_from is not null
    and p.valid_until is not null
    and p."IsDelete" = false
  order by p.valid_until desc, p.created_at desc
  limit 1
) last_payment on true
where m."IsDelete" = false
  and m.is_generic = false;

grant select on public.member_payment_summary to authenticated;

commit;

notify pgrst, 'reload schema';
