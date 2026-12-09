import http from 'k6/http';
import { fail } from 'k6';

export const base = (__ENV.PERF_BASE || 'http://127.0.0.1:8088').replace(/\/$/, '');
export const skuId = __ENV.PERF_SKU_ID || '11001';
export const systemTags = ['scenario', 'method', 'status', 'name', 'expected_response'];

export function request(method, path, token, body, name, extra = {}) {
  const headers = { 'Content-Type': 'application/json', 'X-Client-Type': 'WEB', ...extra };
  if (token) headers.Authorization = 'Bearer ' + token;
  const response = http.request(method, base + path, body === undefined ? null : JSON.stringify(body),
    { headers, tags: { name }, timeout: '15s', redirects: 0 });
  let envelope;
  try {
    // Java long IDs must survive a round trip through JavaScript.
    const json = response.body.replace(/"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g,
      literal => /^-?\d{16,}$/.test(literal) ? '"' + literal + '"' : literal);
    envelope = JSON.parse(json);
  } catch (_) { /* transport or malformed response */ }
  return {
    data: response.status >= 200 && response.status < 300 && String(envelope?.code) === '0'
      ? envelope.data : null,
    outcome: envelope?.code && /^[A-Z0-9]{1,16}$/.test(envelope.code)
      ? 'code_' + envelope.code : 'http_' + response.status,
  };
}

export function login(admin = false) {
  const username = admin ? __ENV.PERF_ADMIN_USERNAME : __ENV.PERF_USERNAME;
  const password = admin ? __ENV.PERF_ADMIN_PASSWORD : __ENV.PERF_PASSWORD;
  if (!username || !password) fail('Set the benchmark fixture credentials');
  const loginResult = request('POST', '/api/v1/auth/login/password', null, { username, password }, 'login');
  if (!loginResult.data?.accessToken) fail('Benchmark fixture login failed');
  return loginResult.data.accessToken;
}

export function address(token) {
  const { data } = request('GET', '/api/v1/user/addresses', token, undefined, 'addresses');
  const selected = data?.find(row => !__ENV.PERF_ADDRESS_ID || String(row.id) === __ENV.PERF_ADDRESS_ID);
  if (!selected) fail('Seed a benchmark delivery address before running');
  return selected.id;
}

export function preview(token, addressId, source, cartItemId) {
  const selection = source === 'CART' ? { cartItemIds: [cartItemId] } : { directItem: { skuId, quantity: 1 } };
  return request('POST', '/api/v1/trade/checkout/preview', token,
    { source, addressId, deliveryMethod: 'EXPRESS', ...selection }, 'preview');
}

export function arrival(rate, duration, exec, preAllocatedVUs = 16, maxVUs = 64) {
  return {
    executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration, exec,
    preAllocatedVUs, maxVUs, gracefulStop: '20s',
  };
}
