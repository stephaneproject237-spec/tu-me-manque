// Fonction « abonnement » de Free tune : paiement Mobile Money (Orange Money / MTN MoMo) avec CamerPay ou Campay.
// Prestataire choisi par le secret PAY_PROVIDER : « camerpay » (secret CAMERPAY_TOKEN) ou « campay » (par défaut).
// - POST {action:"pay", phone}      : demande le paiement (le client confirme sur son téléphone)
// - POST {action:"check", reference}: vérifie le paiement et active 30 jours d'abonnement
// - GET  (webhook Campay)           : Campay prévient ici quand un paiement change d'état
// On ne fait jamais confiance au message reçu : on redemande toujours l'état du paiement à Campay.
//
// Secrets à créer (Edge Functions → Secrets) : CAMPAY_USERNAME, CAMPAY_PASSWORD, CAMPAY_MODE (demo | live)
// Facultatif : CAMPAY_AMOUNT (500 par défaut ; en démo Campay n'accepte parfois que de petits montants, ex. 25).
// IMPORTANT : désactiver « Verify JWT » / « Enforce JWT verification » pour cette fonction (Campay n'a pas de compte).

const SB_URL = Deno.env.get("SUPABASE_URL")!;
const SB_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const MODE = (Deno.env.get("CAMPAY_MODE") || "demo").toLowerCase();
const CP = MODE === "live" ? "https://www.campay.net/api" : "https://demo.campay.net/api";
const AMOUNT = String(Deno.env.get("CAMPAY_AMOUNT") || "500");
const DAYS = 30;
const PROVIDER = (Deno.env.get("PAY_PROVIDER") || "campay").toLowerCase();
const CPAY = "https://camerpay.biz/api";
const RETURN_URL = "https://stephaneproject237-spec.github.io/tu-me-manque/legal/merci.html";
const SELF_URL = SB_URL + "/functions/v1/abonnement";

// ---------- CamerPay : page de paiement (pay_url), état vérifié auprès de CamerPay ----------
async function camerpay(method: string, path: string, body?: unknown) {
  const r = await fetch(CPAY + path, {
    method,
    headers: { Authorization: "Bearer " + Deno.env.get("CAMERPAY_TOKEN"), "Content-Type": "application/json", Accept: "application/json" },
    body: body ? JSON.stringify(body) : undefined,
  });
  const j = await r.json().catch(() => ({}));
  return { ok: r.ok, j };
}
async function providerStatus(reference: string): Promise<string> {
  if (PROVIDER === "camerpay") {
    const { j } = await camerpay("GET", "/payment/" + encodeURIComponent(reference) + "/status");
    const st = String(j.status || "").toLowerCase();
    return st === "completed" ? "SUCCESSFUL" : st === "failed" || st === "cancelled" ? "FAILED" : "PENDING";
  }
  const { j } = await campay("/transaction/" + encodeURIComponent(reference) + "/");
  return String(j.status || "").toUpperCase();
}

const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
};
const json = (o: unknown, status = 200) => new Response(JSON.stringify(o), { status, headers: { ...cors, "Content-Type": "application/json" } });

async function db(path: string, init: RequestInit = {}) {
  const r = await fetch(SB_URL + "/rest/v1/" + path, {
    ...init,
    headers: { apikey: SB_KEY, Authorization: "Bearer " + SB_KEY, "Content-Type": "application/json", Prefer: "return=representation", ...(init.headers || {}) },
  });
  const t = await r.text();
  if (!r.ok) throw new Error("db " + r.status + " " + t);
  return t ? JSON.parse(t) : null;
}

async function userOf(req: Request): Promise<string | null> {
  const auth = req.headers.get("authorization") || "";
  if (!auth.startsWith("Bearer ")) return null;
  const r = await fetch(SB_URL + "/auth/v1/user", { headers: { apikey: SB_KEY, Authorization: auth } });
  if (!r.ok) return null;
  const u = await r.json();
  return u && u.id ? u.id : null;
}

let tok: { v: string; at: number } | null = null;
async function campayToken(): Promise<string> {
  if (tok && Date.now() - tok.at < 30 * 60 * 1000) return tok.v;
  const r = await fetch(CP + "/token/", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ username: Deno.env.get("CAMPAY_USERNAME"), password: Deno.env.get("CAMPAY_PASSWORD") }),
  });
  const j = await r.json().catch(() => ({}));
  if (!r.ok || !j.token) throw new Error("Identifiants Campay refusés");
  tok = { v: j.token, at: Date.now() };
  return j.token;
}

async function campay(path: string, body?: unknown) {
  const r = await fetch(CP + path, {
    method: body ? "POST" : "GET",
    headers: { Authorization: "Token " + (await campayToken()), "Content-Type": "application/json" },
    body: body ? JSON.stringify(body) : undefined,
  });
  const j = await r.json().catch(() => ({}));
  return { ok: r.ok, j };
}

// Vérifie le paiement auprès de Campay ; s'il est réussi, ajoute 30 jours (une seule fois par paiement).
async function settle(reference: string) {
  const rows = await db("c_payments?select=*&reference=eq." + encodeURIComponent(reference));
  const p = rows && rows[0];
  if (!p) return { status: "unknown" };
  if (p.status !== "pending") return { status: p.status };
  const st = await providerStatus(reference);
  if (st === "SUCCESSFUL") {
    // Passe le paiement à « successful » seulement s'il était encore « pending » (pas de double activation).
    const upd = await db("c_payments?id=eq." + p.id + "&status=eq.pending", { method: "PATCH", body: JSON.stringify({ status: "successful", done_at: new Date().toISOString() }) });
    if (upd && upd.length) {
      const subs = await db("c_subs?select=paid_until&user_id=eq." + p.user_id);
      const cur = subs && subs[0] && subs[0].paid_until ? new Date(subs[0].paid_until).getTime() : 0;
      const from = Math.max(cur, Date.now());
      const until = new Date(from + DAYS * 86400000).toISOString();
      await db("c_subs", { method: "POST", headers: { Prefer: "resolution=merge-duplicates,return=representation" }, body: JSON.stringify({ user_id: p.user_id, paid_until: until, updated_at: new Date().toISOString() }) });
      return { status: "successful", paid_until: until };
    }
    return { status: "successful" };
  }
  if (st === "FAILED") {
    await db("c_payments?id=eq." + p.id + "&status=eq.pending", { method: "PATCH", body: JSON.stringify({ status: "failed", done_at: new Date().toISOString() }) });
    return { status: "failed" };
  }
  return { status: "pending" };
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  try {
    // Webhook de Campay : ?reference=…&status=…
    if (req.method === "GET") {
      const ref = new URL(req.url).searchParams.get("reference");
      if (ref) await settle(ref);
      return json({ ok: true });
    }
    const body = await req.json().catch(() => ({}));
    // Notification du prestataire (Campay en POST, ou CamerPay) : on revérifie toujours l'état chez lui.
    if (!body.action) {
      const ref = body.transaction_uuid || body.uuid || body.reference || (body.data && (body.data.transaction_uuid || body.data.uuid)) || (body.transaction && body.transaction.uuid);
      if (ref) await settle(String(ref));
      return json({ ok: true });
    } // webhook en POST

    const uid = await userOf(req);
    if (!uid) return json({ status: "unauthenticated" }, 401);

    if (body.action === "pay") {
      const digits = String(body.phone || "").replace(/\D/g, "").replace(/^00/, "").replace(/^237/, "");
      if (!/^6\d{8}$/.test(digits)) return json({ status: "bad_phone" });
      const ext = crypto.randomUUID();
      if (PROVIDER === "camerpay") {
        const op = /^6(7\d|5[0-4]|8[0-4])/.test(digits) ? "mtn_momo" : /^6(9\d|5[5-9]|8[5-9])/.test(digits) ? "orange_money" : null;
        const { ok, j } = await camerpay("POST", "/payment/initiate", {
          amount: Number(AMOUNT), currency: "XAF", merchant_invoice_id: ext, idempotency_key: ext,
          merchant_callback_url: SELF_URL, merchant_return_url: RETURN_URL,
          payment_method: op, customer_phone: "237" + digits, customer_name: "Free tune", source: "freetune",
        });
        if (!ok || !j.transaction_uuid) return json({ status: "refused", message: j.message || "Paiement refusé par CamerPay" });
        await db("c_payments", { method: "POST", body: JSON.stringify({ user_id: uid, reference: j.transaction_uuid, ext_ref: ext, phone: digits, amount: Number(AMOUNT) }) });
        return json({ status: "pending", reference: j.transaction_uuid, pay_url: j.pay_url || j.redirect_url || "" });
      }
      const { ok, j } = await campay("/collect/", { amount: AMOUNT, currency: "XAF", from: "237" + digits, description: "Abonnement Free tune " + DAYS + " jours", external_reference: ext });
      if (!ok || !j.reference) return json({ status: "refused", message: j.message || j.detail || "Paiement refusé par Campay" });
      await db("c_payments", { method: "POST", body: JSON.stringify({ user_id: uid, reference: j.reference, ext_ref: ext, phone: digits, amount: Number(AMOUNT) }) });
      return json({ status: "pending", reference: j.reference, ussd_code: j.ussd_code || "", operator: j.operator || "" });
    }
    if (body.action === "check") {
      const rows = await db("c_payments?select=user_id&reference=eq." + encodeURIComponent(String(body.reference || "")));
      if (!rows || !rows[0] || rows[0].user_id !== uid) return json({ status: "unknown" });
      return json(await settle(String(body.reference)));
    }
    return json({ status: "bad_request" }, 400);
  } catch (e) {
    // Visible dans Supabase > Edge Functions > abonnement > Logs, pour voir la vraie cause d'un paiement en échec.
    console.error("abonnement error:", (e as Error).stack || e);
    return json({ status: "error", message: String((e as Error).message || e) }, 500);
  }
});
