import { Counter } from 'k6/metrics';
import { arrival, login, request, systemTags } from './common.js';

const operations = new Counter('search_operations');
export const options = {
  systemTags,
  summaryTrendStats: ['count', 'p(50)', 'p(95)', 'p(99)'],
  thresholds: { 'search_operations{success:false}': ['count==0'], dropped_iterations: ['count==0'] },
  scenarios: {
    search: arrival(Number(__ENV.PERF_SEARCH_RATE || 40), '60s', 'search', 32),
    reindex: { ...arrival(1, '60s', 'reindex', 1, 2), timeUnit: '30s' },
  },
};

export function setup() { return { admin: login(true) }; }

export function search() {
  const { data } = request('GET', '/api/v1/search/products?keyword=Nova&page=1&pageSize=10',
    null, undefined, 'search');
  operations.add(1, { operation: 'search', success: String(!!data) });
}

export function reindex({ admin }) {
  const { data } = request('POST', '/api/v1/admin/search/reindex', admin, {}, 'reindex');
  operations.add(1, { operation: 'reindex', success: String(Number.isFinite(data?.sourceCount) && data.sourceCount === data.indexCount) });
}
