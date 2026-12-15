-- Ejecutar desde Supabase Dashboard > SQL Editor.
--
-- IMPORTANTE: reemplaza CAMBIAR_ANTES_DE_EJECUTAR por la contraseña indicada
-- al momento de ejecutar. La contraseña no se guarda en el repositorio.
-- Este script confirma el correo y activa el trigger public.handle_new_user(),
-- que crea el perfil, la organización y la membresía con rol owner.

begin;

do $$
declare
  new_user_id uuid := gen_random_uuid();
  new_email text := lower('tommyTrejos@gmail.com');
  new_password text := 'CAMBIAR_ANTES_DE_EJECUTAR';
  created_at_utc timestamptz := now();
begin
  if new_password = 'CAMBIAR_ANTES_DE_EJECUTAR' then
    raise exception 'Reemplaza CAMBIAR_ANTES_DE_EJECUTAR por la contraseña antes de ejecutar.';
  end if;

  if exists (
    select 1
    from auth.users
    where lower(email) = new_email
  ) then
    raise exception 'Ya existe un usuario con el correo %.', new_email;
  end if;

  insert into auth.users (
    instance_id,
    id,
    aud,
    role,
    email,
    encrypted_password,
    email_confirmed_at,
    raw_app_meta_data,
    raw_user_meta_data,
    created_at,
    updated_at,
    confirmation_token,
    recovery_token,
    email_change_token_new,
    email_change
  )
  values (
    '00000000-0000-0000-0000-000000000000',
    new_user_id,
    'authenticated',
    'authenticated',
    new_email,
    extensions.crypt(new_password, extensions.gen_salt('bf')),
    created_at_utc,
    jsonb_build_object(
      'provider', 'email',
      'providers', jsonb_build_array('email')
    ),
    jsonb_build_object(
      'full_name', 'Tommy Trejos',
      'business_name', 'Tommy Trejos',
      'business_type', 'academy'
    ),
    created_at_utc,
    created_at_utc,
    '',
    '',
    '',
    ''
  );

  insert into auth.identities (
    provider_id,
    user_id,
    identity_data,
    provider,
    last_sign_in_at,
    created_at,
    updated_at
  )
  values (
    new_user_id::text,
    new_user_id,
    jsonb_build_object(
      'sub', new_user_id::text,
      'email', new_email,
      'email_verified', true,
      'phone_verified', false
    ),
    'email',
    created_at_utc,
    created_at_utc,
    created_at_utc
  );

  if not exists (
    select 1
    from public.organization_members
    where user_id = new_user_id
      and role = 'owner'
  ) then
    raise exception 'El trigger handle_new_user no creó la membresía owner.';
  end if;
end
$$;

commit;

select
  u.id as user_id,
  u.email,
  u.email_confirmed_at,
  om.organization_id,
  om.role
from auth.users u
join public.organization_members om on om.user_id = u.id
where lower(u.email) = lower('tommyTrejos@gmail.com');
