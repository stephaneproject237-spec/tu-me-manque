// Fonction « turn-transfert » : relais TURN Cloudflare pour l'appli Transfert (iPhone → Android par internet).
// Contrairement à « turn », elle ne demande pas de compte (l'appli Transfert n'a pas de connexion).
// Utilise les mêmes secrets que « turn » : CF_TURN_KEY_ID et CF_TURN_API_TOKEN.
// À créer avec « Verify JWT » DÉSACTIVÉ.
const KEY_ID = Deno.env.get("CF_TURN_KEY_ID") ?? "";
const API_TOKEN = Deno.env.get("CF_TURN_API_TOKEN") ?? "";

const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
  "Access-Control-Allow-Methods": "GET, OPTIONS",
};
const reply = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { ...CORS, "Content-Type": "application/json" } });

// Identifiants valables 6 h, gardés 1 h en mémoire.
let cache: { at: number; data: unknown } | null = null;

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (!KEY_ID || !API_TOKEN) return reply({ error: "not_configured" }, 503);
  if (cache && Date.now() - cache.at < 3600_000) return reply(cache.data);
  const res = await fetch(`https://rtc.live.cloudflare.com/v1/turn/keys/${KEY_ID}/credentials/generate-ice-servers`, {
    method: "POST",
    headers: { Authorization: `Bearer ${API_TOKEN}`, "Content-Type": "application/json" },
    body: JSON.stringify({ ttl: 6 * 3600 }),
  });
  if (!res.ok) return reply({ error: "cloudflare_" + res.status }, 502);
  const data = await res.json();
  cache = { at: Date.now(), data };
  return reply(data);
});
