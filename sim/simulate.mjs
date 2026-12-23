#!/usr/bin/env node
// Tomato Live load simulator (Section 12)
// Usage: node sim/simulate.mjs [baseUrl] [orderCount] [webhookSecret]
import crypto from "node:crypto";

const BASE_URL = process.argv[2] || process.env.BASE_URL || "http://localhost:8080";
const ORDER_COUNT = Number(process.argv[3] || process.env.ORDER_COUNT || 200);
const WEBHOOK_SECRET = process.argv[4] || process.env.WEBHOOK_SECRET;

if (!WEBHOOK_SECRET) {
  console.error("WEBHOOK_SECRET is required (pass as env var or 3rd argument).");
  process.exit(1);
}

const NEAR = { lat: 19.076, lng: 72.8777 };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function sign(rawBody) {
  const ts = Math.floor(Date.now() / 1000);
  const sig = crypto.createHmac("sha256", WEBHOOK_SECRET).update(`${ts}.${rawBody}`).digest("hex");
  return `t=${ts},v1=${sig}`;
}

async function req(method, path, { token, body, headers = {} } = {}) {
  const h = { "Content-Type": "application/json", ...headers };
  if (token) h.Authorization = `Bearer ${token}`;
  const res = await fetch(`${BASE_URL}${path}`, {
    method,
    headers: h,
    body: body !== undefined ? (typeof body === "string" ? body : JSON.stringify(body)) : undefined,
  });
  const text = await res.text();
  return { status: res.status, text, json: text ? (() => { try { return JSON.parse(text); } catch { return null; } })() : null };
}

async function main() {
  console.log(`Creating actors at ${BASE_URL} (orders=${ORDER_COUNT})...`);
  const actorsRes = await req("POST", "/api/eval/actors", {
    body: { customers: 20, restaurants: 10, riders: 100, rider_capacity: 2, near: NEAR },
  });
  if (actorsRes.status !== 200) {
    throw new Error(`Eval hook failed (${actorsRes.status}): ${actorsRes.text}`);
  }
  const { customers, restaurants, riders, admin } = actorsRes.json;

  let stopRiders = false;
  const riderLoops = riders.map(async (rider, idx) => {
    let lat = NEAR.lat + (Math.random() - 0.5) * 0.02;
    let lng = NEAR.lng + (Math.random() - 0.5) * 0.02;
    while (!stopRiders) {
      await req("POST", `/api/riders/${rider.id}/location`, {
        token: rider.token,
        body: { lat, lng, ts: Date.now() },
      });
      const offersRes = await req("GET", `/api/riders/${rider.id}/offers`, { token: rider.token });
      const offers = offersRes.json?.offers || [];
      for (const offer of offers) {
        // 90% accept, 10% ignore to exercise offer expiry
        if (Math.random() < 0.9) {
          const acc = await req("POST", `/api/riders/${rider.id}/offers/${offer.offer_id}/accept`, {
            token: rider.token,
          });
          if (acc.status === 200) {
            await sleep(500 + Math.random() * 1000);
            await req("POST", `/api/orders/${offer.order_id}/status`, {
              token: rider.token,
              body: { status: "PICKED_UP" },
            });
            await sleep(800 + Math.random() * 1500);
            await req("POST", `/api/orders/${offer.order_id}/status`, {
              token: rider.token,
              body: { status: "DELIVERED" },
            });
          }
        }
      }
      lat += (Math.random() - 0.5) * 0.0005;
      lng += (Math.random() - 0.5) * 0.0005;
      await sleep(5000 + (idx % 10) * 50);
    }
  });

  console.log(`Dispatching ${ORDER_COUNT} orders at ~2.5 orders/s...`);
  const orderTasks = [];
  for (let i = 0; i < ORDER_COUNT; i++) {
    const customer = customers[i % customers.length];
    const restaurant = restaurants[i % restaurants.length];
    orderTasks.push(
      (async () => {
        const orderRes = await req("POST", "/api/orders", {
          token: customer.token,
          headers: { "Idempotency-Key": `sim-${Date.now()}-${i}` },
          body: {
            restaurant_id: restaurant.id,
            items: [{ name: "Biryani", qty: 1, price: 25000 }],
            delivery: { lat: NEAR.lat + (Math.random() - 0.5) * 0.015, lng: NEAR.lng + (Math.random() - 0.5) * 0.015 },
          },
        });
        if (orderRes.status !== 201) return;
        const orderId = orderRes.json.id;
        const webhookBody = JSON.stringify({ event_id: `sim-evt-${i}-${Date.now()}`, order_id: orderId, amount: 25000 });
        await req("POST", "/api/payments/webhook", {
          body: webhookBody,
          headers: { "X-Signature": sign(webhookBody) },
        });
        await req("POST", `/api/orders/${orderId}/status`, {
          token: restaurant.token,
          body: { status: "ACCEPTED" },
        });
        await sleep(300 + Math.random() * 1200);
        await req("POST", `/api/orders/${orderId}/status`, {
          token: restaurant.token,
          body: { status: "READY" },
        });
      })()
    );
    await sleep(400); // ~2.5 orders/s
  }

  await Promise.all(orderTasks);
  console.log("Waiting for deliveries and expiries to settle...");
  await sleep(10000);
  stopRiders = true;
  await Promise.race([Promise.all(riderLoops), sleep(6000)]);

  const inv = await req("GET", "/api/admin/invariants", { token: admin.token });
  console.log("Invariant check:", JSON.stringify(inv.json, null, 2));
  const ok =
    inv.json &&
    Object.values(inv.json).every((v) => v === 0);
  if (!ok) {
    console.error("FAIL: non-zero invariant count detected.");
    process.exit(1);
  }
  console.log("PASS: all 5 invariants are 0.");
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
