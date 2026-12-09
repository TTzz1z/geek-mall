import exec from 'k6/execution';
import { fail } from 'k6';
import { sha256 } from 'k6/crypto';
import { Counter, Trend } from 'k6/metrics';
import { address, arrival, login, preview, request, skuId, systemTags } from './common.js';

const starts = new Counter('checkout_started');
const results = new Counter('checkout_result');
const latency = new Trend('checkout_latency', true);
const warmupMs = 60000;

export const options = {
  systemTags,
  setupTimeout: '45s',
  summaryTrendStats: ['count', 'p(50)', 'p(95)', 'p(99)'],
  scenarios: {
    cart: arrival(12, '240s', 'cart', 48, 96),
    buy_now: arrival(12, '240s', 'buyNow', 48, 96),
  },
};

export function setup() {
  const token = login();
  const addressId = address(token);
  const fixture = request('GET', '/api/v1/trade/cart', token, undefined, 'cart_fixture').data;
  const rows = Array.isArray(fixture) ? fixture : (fixture?.shops || []).flatMap(group => group.items);
  const cart = rows.find(row => String(row.skuId) === skuId && Number(row.quantity) === 1 && row.selected);
  const cartItemId = cart?.cartItemId ?? cart?.id;
  if (!cartItemId) fail('Seed one selected quantity-1 cart item for PERF_SKU_ID');
  return { token, addressId, cartItemId };
}

function run(fixture, source) {
  const begin = Date.now();
  const measurementStart = exec.scenario.startTime + warmupMs;
  const measuring = begin >= measurementStart;
  const tags = { source, measurement_start: String(measurementStart) };
  if (measuring) starts.add(1, tags);
  const { data, outcome } = preview(fixture.token, fixture.addressId, source, fixture.cartItemId);
  if (!measuring) return;

  const valid = !!(data?.checkoutToken && data?.items?.length && data?.source === source);
  // Fingerprint stable, non-secret business fields. Exclude address, generated IDs and expiry.
  const fingerprint = valid ? sha256(JSON.stringify([
    data.source, data.totalAmount, data.discountAmount, data.freightAmount, data.payableAmount,
    data.discountType, data.pointsUsed,
    data.items.map(item => [item.skuId, item.merchantId, item.shopId, item.quantity,
      item.unitPrice, item.subtotal, item.discountAmount, item.payableAmount]),
    data.shopGroups?.map(group => [group.shopId, group.warehousePlans?.map(plan =>
      [plan.warehouseId, plan.skuId, plan.quantity])]),
    data.promotionLines?.map(line => [line.type, line.sourceId, line.amount]),
  ]), 'hex') : '';
  latency.add(Date.now() - begin, { source, success: String(valid) });
  results.add(1, { source, success: String(valid), result: valid ? 'ok' : outcome, fingerprint });
}

export function cart(fixture) { run(fixture, 'CART'); }
export function buyNow(fixture) { run(fixture, 'BUY_NOW'); }
