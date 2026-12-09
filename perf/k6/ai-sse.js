import sse from 'k6/x/sse';
import { Counter, Trend } from 'k6/metrics';
import { arrival, base, login, request, systemTags } from './common.js';

const turns = new Counter('ai_sse_turns');
const ttft = new Trend('ai_sse_ttft_ms');
export const options = {
  systemTags,
  summaryTrendStats: ['count', 'p(50)', 'p(95)', 'p(99)'],
  thresholds: {
    'ai_sse_turns{success:false}': ['count==0'],
    ai_sse_ttft_ms: ['count>0'],
    dropped_iterations: ['count==0'],
  },
  scenarios: { ai_sse: arrival(Number(__ENV.PERF_AI_RATE || 4), '45s', 'stream') },
};

export function setup() { return { token: login() }; }

export function stream({ token }) {
  const conversation = request('POST', '/api/v1/ai/conversations', token, { scene: 'GUIDE' }, 'conversation').data;
  if (!conversation?.conversationNo) {
    turns.add(1, { success: 'false' });
    return;
  }
  const start = Date.now();
  let firstDelta;
  let completed = false;
  let toolRan = false;
  let streamError = false;
  const response = sse.open(base + '/api/v1/ai/conversations/' + conversation.conversationNo + '/stream', {
    method: 'POST',
    body: JSON.stringify({ message: 'NovaBook Pro 14 现在多少钱？', scene: 'GUIDE' }),
    headers: { Authorization: 'Bearer ' + token, 'X-Client-Type': 'WEB', 'Content-Type': 'application/json' },
    tags: { name: 'ai_stream' },
  }, client => {
    client.on('event', event => {
      if (firstDelta === undefined && event.name === 'message.delta' && JSON.parse(event.data).delta?.trim()) {
        firstDelta = Date.now() - start;
      }
      if (event.name === 'tool.result' && JSON.parse(event.data).status === 'SUCCESS') toolRan = true;
      if (event.name === 'message.complete') {
        const result = JSON.parse(event.data);
        completed = result.degraded === false && result.model?.modelName === 'benchmark-fixture';
      }
      if (event.name === 'error' || event.name === 'turn.cancelled') streamError = true;
    });
    client.on('error', () => { streamError = true; });
  });
  const success = !!(response?.status === 200 && !streamError && completed && toolRan && firstDelta !== undefined);
  if (success) ttft.add(firstDelta);
  turns.add(1, { success: String(success) });
}
