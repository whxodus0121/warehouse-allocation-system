import http from 'k6/http';
import exec from 'k6/execution';

const cfg = JSON.parse(__ENV.ORDER_RUN);
const base = 'http://127.0.0.1:' + cfg.port;
const session = __ENV.LOGIN_EVERY !== undefined;
const loginEvery = Number(__ENV.LOGIN_EVERY);
const users = Array.from({length: cfg.chunks}, (_, i) => JSON.parse(__ENV['ORDER_USERS_' + i])).flat();
export const options = {
  scenarios: { orders: {
    executor: 'constant-arrival-rate', rate: cfg.rate, timeUnit: '1s', duration: cfg.seconds + 's',
    preAllocatedVUs: cfg.vus, maxVUs: cfg.vus, gracefulStop: cfg.diagnose ? '13s' : '8s',
  }},
  maxRedirects: 0,
  noCookiesReset: session,
};

let initialized = false;

function freshSession(user) {
  const jar = new http.CookieJar();
  const options = {jar, timeout: '10s'};
  const guest = http.get(base + '/csrf', options);
  if (guest.status !== 200) throw new Error('Anonymous CSRF failed');
  const csrf = guest.json();
  const username = 'customer' + String(user.id).padStart(3, '0');
  const login = http.post(base + '/api/v1/auth/login', {username, password: __ENV.LOGIN_SECRET},
    {...options, headers: {[csrf.headerName]: csrf.token}});
  if (login.status !== 200 || login.json('customerId') !== user.id) throw new Error('Login failed');
  const renewed = http.get(base + '/csrf', options);
  if (renewed.status !== 200) throw new Error('Authenticated CSRF failed');
  return {jar, csrf: renewed.json(), ms: login.timings.duration};
}

export default function () {
  const n = exec.scenario.iterationInTest;
  const user = users[exec.vu.idInTest - 1];
  const flowStart = Date.now();
  const fresh = loginEvery > 0 && n % loginEvery === 0 ? freshSession(user) : null;
  const jar = fresh ? fresh.jar : http.cookieJar();
  if (session && !fresh) {
    const value = user.cookie.split('=')[1];
    if (!initialized) {
      jar.set(base + '/', 'JSESSIONID', value, {path: '/'});
      initialized = true;
    }
    const cookies = jar.cookiesForURL(base + '/');
    if (!cookies.JSESSIONID || cookies.JSESSIONID[0] !== value) throw new Error('VU lost session');
  }
  const items = [];
  for (let j = 0; j < (cfg.shape === 'multi' ? 3 : cfg.shape === 'inbound' ? 2 : 1); j++) {
    const productId = cfg.shape === 'edge' ? 1 + Math.floor(n / 40) % 100 :
      cfg.shape === 'inbound' ? 1 + 2 * ((cfg.seed + 37*n) % 50) + j :
      cfg.shape === 'disjoint' ? user.id :
      ['hot', 'short', 'split', 'distinct'].includes(cfg.shape) ? 1 : 1 + (cfg.seed + 37*n + 13*j) % 100;
    items.push({ productId, quantity: 1 });
  }
  const key = cfg.id + '-' + n;
  const payload = JSON.stringify({ addressId: user.id, items, deliveryDeadline: cfg.deadline });
  if (cfg.diagnose) console.log(['S', n, exec.scenario.startTime, exec.vu.idInTest, Date.now()].join(','));
  const start = Date.now();
  const headers = {'Content-Type': 'application/json', 'Idempotency-Key': key};
  if (!session) {
    headers.Authorization = user.auth;
    headers.Cookie = user.cookie;
  }
  if (fresh) headers[fresh.csrf.headerName] = fresh.csrf.token;
  else headers[user.header] = user.token;
  const res = http.post(base + '/api/v1/orders', payload, {
    jar, headers, timeout: cfg.diagnose ? '10s' : '5s',
  });
  const end = Date.now();
  if (fresh) {
    const logout = http.post(base + '/api/v1/auth/logout', null, {
      jar, headers: {[fresh.csrf.headerName]: fresh.csrf.token}, timeout: '10s',
    });
    if (logout.status !== 204 || jar.cookiesForURL(base + '/').JSESSIONID) throw new Error('Logout failed');
  }
  if (loginEvery > 0) console.log(['F', fresh ? fresh.ms : '', Date.now() - flowStart].join(','));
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
