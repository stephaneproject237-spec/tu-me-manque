-- Désactive temporairement l'abonnement payant de Free tune (accès libre et illimité pour tout le monde),
-- en attendant que le paiement Campay soit réparé. Réversible en une ligne (voir tout en bas).
-- À coller dans Supabase > SQL Editor > + New query > Run. Peut être relancé sans danger.

create or replace function public.c_sub_status()
returns json language plpgsql security definer set search_path = public as $$
declare s public.c_subs;
begin
  if auth.uid() is null then return json_build_object('status', 'unauthenticated'); end if;
  insert into public.c_subs (user_id) values (auth.uid()) on conflict (user_id) do nothing;
  select * into s from public.c_subs where user_id = auth.uid();
  if public.is_admin() or not public.c__setting('paywall_enabled', true) then
    return json_build_object('status', 'ok', 'state', 'active', 'paid_until', s.paid_until, 'trial_end', s.trial_start + interval '1 day', 'trial_left', 3, 'now', now());
  end if;
  return json_build_object(
    'status', 'ok',
    'state', case when s.paid_until is not null and s.paid_until > now() then 'active'
                  when now() < s.trial_start + interval '1 day' and s.trial_dl < 3 then 'trial'
                  else 'expired' end,
    'paid_until', s.paid_until,
    'trial_end', s.trial_start + interval '1 day',
    'trial_left', greatest(0, 3 - s.trial_dl),
    'now', now()
  );
end $$;

-- Avant un téléchargement : a-t-on le droit ? (ne décompte rien)
create or replace function public.c_sub_can()
returns json language plpgsql security definer set search_path = public as $$
declare s public.c_subs;
begin
  if auth.uid() is null then return json_build_object('status', 'unauthenticated'); end if;
  if not public.c__setting('paywall_enabled', true) then return json_build_object('status', 'ok', 'state', 'active'); end if;
  if public.is_admin() then return json_build_object('status', 'ok', 'state', 'active'); end if;
  insert into public.c_subs (user_id) values (auth.uid()) on conflict (user_id) do nothing;
  select * into s from public.c_subs where user_id = auth.uid();
  if s.paid_until is not null and s.paid_until > now() then return json_build_object('status', 'ok', 'state', 'active'); end if;
  if now() < s.trial_start + interval '1 day' and s.trial_dl < 3 then return json_build_object('status', 'ok', 'state', 'trial', 'trial_left', 3 - s.trial_dl); end if;
  return json_build_object('status', 'pay');
end $$;

create or replace function public.c_relay_create(p_yid text, p_q text, p_ti text, p_ch text, p_d int, p_art text, p_fmt text)
returns json language plpgsql security definer set search_path = public, extensions as $$
declare me uuid := auth.uid(); n int; rid bigint; notified boolean; tgt uuid; ids uuid[]; sb public.c_subs; inflight int;
        v_yid text := nullif(btrim(coalesce(p_yid, '')), '');
        v_q text := left(btrim(coalesce(p_q, '')), 120);
        v_fmt text := coalesce(nullif(btrim(coalesce(p_fmt, '')), ''), 'a');
        v_art text := left(btrim(coalesce(p_art, '')), 300);
begin
  if me is null then return json_build_object('status', 'unauthenticated'); end if;
  if v_fmt not in ('a', 'al', 'ah', 'v', 'vl', 'vh') then return json_build_object('status', 'bad_request'); end if;
  if v_yid is not null and v_yid !~ '^[A-Za-z0-9_-]{11}$' then return json_build_object('status', 'bad_request'); end if;
  if v_yid is null and (v_q = '' or v_q ~ '[[:cntrl:]]') then return json_build_object('status', 'bad_request'); end if;
  if v_art <> '' and v_art !~* '^https://[^[:space:]]+$' then v_art := ''; end if;
  if not public._rate_ok('rc:' || me::text, 20, 60) then return json_build_object('status', 'rate_limited'); end if;
  if (select count(*) from public.c_relay where from_id = me and status in ('open', 'taken')) >= 8 then
    return json_build_object('status', 'rate_limited');
  end if;
  select count(*) into n from public.c__helpers(me);
  if n = 0 then return json_build_object('status', 'no_helper'); end if;
  select id into rid from public.c_relay
    where from_id = me and status in ('open', 'taken') and fmt = v_fmt
      and ((v_yid is not null and yid = v_yid) or (v_yid is null and q = v_q))
    order by id desc limit 1;
  if rid is not null then return json_build_object('status', 'ok', 'id', rid, 'helpers', n); end if;
  -- Abonnement payant désactivé tant que public.c__setting('paywall_enabled', true) vaut false (voir en bas de ce fichier).
  if public.c__setting('paywall_enabled', true) and not public.is_admin() then
    insert into public.c_subs (user_id) values (me) on conflict (user_id) do nothing;
    select * into sb from public.c_subs where user_id = me;
    if not (sb.paid_until is not null and sb.paid_until > now()) then
      select count(*) into inflight from public.c_relay where from_id = me and status in ('open', 'taken');
      if not (now() < sb.trial_start + interval '1 day' and sb.trial_dl + inflight < 3) then
        return json_build_object('status', 'pay');
      end if;
    end if;
  end if;
  if public.c__setting('random_dispatch', true) then tgt := public.c__pick_server(me, '{}'); end if;
  notified := exists (select 1 from public.c_relay where from_id = me and status in ('open', 'taken') and created_at > now() - interval '40 seconds' and target_id is null);
  insert into public.c_relay (from_id, yid, q, ti, ch, d, art, fmt, target_id, assigned_at)
    values (me, v_yid, v_q, left(regexp_replace(coalesce(p_ti, ''), '[[:cntrl:]]', ' ', 'g'), 120), left(regexp_replace(coalesce(p_ch, ''), '[[:cntrl:]]', ' ', 'g'), 60),
            least(greatest(coalesce(p_d, 0), 0), 43200), v_art, v_fmt,
            tgt, case when tgt is null then null else now() end)
    returning id into rid;
  if tgt is not null then
    perform public.c__fcm(array[tgt], 'relay');
  elsif not notified then
    select array_agg(h) into ids from public.c__helpers(me) h;
    perform public.c__fcm(ids, 'relay');
  end if;
  perform public.c__ping_stale(me);
  return json_build_object('status', 'ok', 'id', rid, 'helpers', n);
end $$;

-- Coupe l'interrupteur maintenant : accès libre pour tout le monde dès l'exécution de ce script.
insert into public.c_settings (key, value) values ('paywall_enabled', 'false'::jsonb)
  on conflict (key) do update set value = excluded.value;

-- Pour RÉTABLIR l'abonnement payant plus tard, recoller juste cette ligne seule (sans le reste du fichier) :
-- insert into public.c_settings (key, value) values ('paywall_enabled', 'true'::jsonb) on conflict (key) do update set value = excluded.value;
