import http from 'k6/http';
import exec from 'k6/execution';

const cfg = JSON.parse(__ENV.ORDER_RUN);
const users = Array.from({length: cfg.chunks}, (_, i) => JSON.parse(__ENV['ORDER_USERS_' + i])).flat();
export const options = {
  scenarios: { orders: {
    executor: 'constant-arrival-rate', rate: cfg.rate, timeUnit: '1s', duration: cfg.seconds + 's',
    preAllocatedVUs: cfg.vus, maxVUs: cfg.vus, gracefulStop: cfg.diagnose ? '13s' : '8s',
  }},
  maxRedirects: 0,
};

export default function () {
  const n = exec.scenario.iterationInTest;
  const user = users[exec.vu.idInTest - 1];
  const items = [];
  for (let j = 0; j < (cfg.shape === 'multi' ? 3 : 1); j++) {
    const productId = cfg.shape === 'disjoint' ? user.id :
      ['hot', 'short', 'split', 'distinct'].includes(cfg.shape) ? 1 : 1 + (cfg.seed + 37*n + 13*j) % 100;
    items.push({ productId, quantity: 1 });
  }
  const key = cfg.id + '-' + n;
  const payload = JSON.stringify({ addressId: user.id, items, deliveryDeadline: cfg.deadline });
  if (cfg.diagnose) console.log(['S', n, exec.scenario.startTime, exec.vu.idInTest, Date.now()].join(','));
  const start = Date.now();
  const res = http.post('http://127.0.0.1:' + cfg.port + '/api/v1/orders', payload, {
    headers: { 'Content-Type': 'application/json', Authorization: user.auth, Cookie: user.cookie,
               [user.header]: user.token, 'Idempotency-Key': key }, timeout: cfg.diagnose ? '10s' : '5s',
  });
  const end = Date.now();
  let valid = false, id = 0, held = 0;
  if (res.status === 201) {
    try {
      const body = res.json();
      id = body.orderId;
      valid = id > 0 && res.headers.Location === '/api/v1/orders/' + id &&
        body.status === 'PENDING' && body.items.length === items.length &&
        Date.parse(body.deliveryDeadline) === Date.parse(cfg.deadline) &&
        Date.parse(body.expiresAt) > end && Number(body.totalAmount) === items.length * 100 &&
        items.every(item => {
          const row = body.items.find(x => x.productId === item.productId);
          if (!row || row.orderItemId <= 0 || row.requestedQuantity !== 1 || row.cancelledQuantity !== 0 ||
              ![0,1].includes(row.reservedQuantity) || row.shortageQuantity !== 1 - row.reservedQuantity) return false;
          held += row.reservedQuantity;
          return true;
        }) && body.paymentAvailable === (held === items.length);
    } catch (_) { valid = false; }
  }
  console.log(['R', n, user.id, start, end, res.status, res.error_code || 0, id, held, valid ? 1 : 0,
    res.timings.duration, items.map(x => x.productId).sort((a,b) => a-b).join(':')].join(','));
}

export function handleSummary(data) {
  const drops = data.metrics.dropped_iterations;
  return { stdout: ['D', drops ? drops.values.count : 0, data.metrics.iterations.values.count,
    data.metrics.iteration_duration.values.avg].join(',') + '\n' };
}
