import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { address, arrival, login, preview, request, systemTags } from './common.js';

const transactions = new Counter('order_payment_transactions');
const duration = new Trend('order_payment_latency', true);
export const options = {
  systemTags,
  summaryTrendStats: ['count', 'p(50)', 'p(95)', 'p(99)'],
  thresholds: { 'order_payment_transactions{success:false}': ['count==0'], dropped_iterations: ['count==0'] },
  scenarios: { payment: arrival(Number(__ENV.PERF_PAYMENT_RATE || 2), '30s', 'pay') },
};

export function setup() {
  const token = login();
  return { token, addressId: address(token), runId: Date.now() };
}

export function pay({ token, addressId, runId }) {
  const start = Date.now();
  const checkoutToken = preview(token, addressId, 'BUY_NOW').data?.checkoutToken;
  const idem = 'perf-' + runId + '-' + exec.scenario.iterationInTest;
  const orderNo = checkoutToken && request('POST', '/api/v1/trade/orders', token,
    { checkoutToken }, 'create_order', { 'Idempotency-Key': idem }).data?.orderNo;
  const paymentNo = orderNo && request('POST', '/api/v1/payments', token,
    { orderNo, channel: 'SIMULATED' }, 'create_payment').data?.paymentNo;
  const simulated = paymentNo && request('POST', '/api/v1/payments/' + paymentNo + '/simulate',
    token, {}, 'simulate_payment').data;
  const paid = simulated && request('GET', '/api/v1/trade/orders/' + orderNo,
    token, undefined, 'order_status').data?.status === 'PAID';
  const successful = paid && request('GET', '/api/v1/payments/' + paymentNo,
    token, undefined, 'payment_status').data?.status === 'SUCCESS';
  const tags = { success: String(!!successful) };
  transactions.add(1, tags);
  duration.add(Date.now() - start, tags);
}
