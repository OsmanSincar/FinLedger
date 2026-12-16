import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://finledger-perf-app:8080';
const SCENARIO = __ENV.SCENARIO || 'balance';
const VUS = parseInt(__ENV.VUS || '10', 10);
const WARMUP_S = parseInt(__ENV.WARMUP_SECONDS || '5', 10);
const MEASURE_S = parseInt(__ENV.MEASURE_SECONDS || '12', 10);
const RUN_ID = __ENV.RUN_ID || `${SCENARIO}_vu${VUS}`;
const SHARED_KEY = __ENV.SHARED_KEY || `K-DUP-${RUN_ID}`;

const fixture = JSON.parse(open('/fixtures/fixture.json'));

const measuredRequests = new Counter('measured_requests');
const measuredTx201 = new Counter('measured_tx_201');
const measuredBusiness422 = new Counter('measured_business_422');
const measuredSystemErrors = new Counter('measured_system_errors');
const measuredLatency = new Trend('measured_latency', true);

export const options = {
  scenarios: {
    warmup: {
      executor: 'constant-vus',
      vus: VUS,
      duration: `${WARMUP_S}s`,
      exec: 'warmupPhase',
      gracefulStop: '2s',
    },
    measure: {
      executor: 'constant-vus',
      vus: VUS,
      startTime: `${WARMUP_S + 1}s`,
      duration: `${MEASURE_S}s`,
      exec: 'measurePhase',
      gracefulStop: '3s',
    },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

function authHeaders(jwt, idempotencyKey) {
  const headers = {
    Authorization: `Bearer ${jwt}`,
    'Content-Type': 'application/json',
  };
  if (idempotencyKey) {
    headers['Idempotency-Key'] = idempotencyKey;
  }
  return headers;
}

function executeOnce(isMeasure) {
  const vuIdx = (__VU - 1);
  const iter = __ITER;
  let res;
  let isWrite = false;

  if (SCENARIO === 'balance') {
    const pair = fixture.independentPairs[vuIdx % fixture.independentPairs.length];
    res = http.get(`${BASE_URL}/api/v1/accounts/${pair.srcAccountId}/balance`, {
      headers: authHeaders(pair.srcJwt),
      timeout: '10s',
    });
  } else if (SCENARIO === 'history') {
    const h = fixture.historyAccount;
    res = http.get(`${BASE_URL}/api/v1/accounts/${h.accountId}/transactions?limit=20&offset=0`, {
      headers: authHeaders(h.jwt),
      timeout: '10s',
    });
  } else if (SCENARIO === 'independent_transfers') {
    isWrite = true;
    const pair = fixture.independentPairs[vuIdx % fixture.independentPairs.length];
    const key = `${RUN_ID}-${isMeasure ? 'M' : 'W'}-${__VU}-${iter}`;
    const body = JSON.stringify({
      sourceAccountId: pair.srcAccountId,
      destinationAccountId: pair.dstAccountId,
      money: { amount: '1.00', currency: 'USD', description: 'perf-indep' },
    });
    res = http.post(`${BASE_URL}/api/v1/transfers`, body, {
      headers: authHeaders(pair.srcJwt, key),
      timeout: '10s',
    });
  } else if (SCENARIO === 'competing_balance') {
    isWrite = true;
    // Warmup uses an independent balance read so we do not drain the contested balance before measurement!
    if (!isMeasure) {
      const pair = fixture.independentPairs[vuIdx % fixture.independentPairs.length];
      res = http.get(`${BASE_URL}/api/v1/accounts/${pair.srcAccountId}/balance`, {
        headers: authHeaders(pair.srcJwt),
        timeout: '10s',
      });
      return;
    }
    const c = fixture.competing[RUN_ID] || fixture.competing.default;
    const key = `${RUN_ID}-M-${__VU}-${iter}`;
    const body = JSON.stringify({
      sourceAccountId: c.srcAccountId,
      destinationAccountId: c.dstAccountId,
      money: { amount: '10.00', currency: 'USD', description: 'perf-compete' },
    });
    res = http.post(`${BASE_URL}/api/v1/transfers`, body, {
      headers: authHeaders(c.srcJwt, key),
      timeout: '10s',
    });
  } else if (SCENARIO === 'opposite_transfers') {
    isWrite = true;
    const opp = fixture.opposite;
    const aToB = (__VU % 2 === 0);
    const key = `${RUN_ID}-${isMeasure ? 'M' : 'W'}-${__VU}-${iter}`;
    const body = JSON.stringify({
      sourceAccountId: aToB ? opp.accountA : opp.accountB,
      destinationAccountId: aToB ? opp.accountB : opp.accountA,
      money: { amount: '1.00', currency: 'USD', description: 'perf-opp' },
    });
    res = http.post(`${BASE_URL}/api/v1/transfers`, body, {
      headers: authHeaders(aToB ? opp.jwtA : opp.jwtB, key),
      timeout: '10s',
    });
  } else if (SCENARIO === 'duplicate_idempotent') {
    isWrite = true;
    if (!isMeasure) {
      const pair = fixture.independentPairs[vuIdx % fixture.independentPairs.length];
      res = http.get(`${BASE_URL}/api/v1/accounts/${pair.srcAccountId}/balance`, {
        headers: authHeaders(pair.srcJwt),
        timeout: '10s',
      });
      return;
    }
    const dup = fixture.duplicate[RUN_ID] || fixture.duplicate.default;
    const body = JSON.stringify({
      sourceAccountId: dup.srcAccountId,
      destinationAccountId: dup.dstAccountId,
      money: { amount: '25.00', currency: 'USD', description: 'perf-dup' },
    });
    res = http.post(`${BASE_URL}/api/v1/transfers`, body, {
      headers: authHeaders(dup.srcJwt, SHARED_KEY),
      timeout: '10s',
    });
  } else if (SCENARIO === 'mixed') {
    const pick = (vuIdx + iter) % 10;
    if (pick < 6) {
      const pair = fixture.independentPairs[vuIdx % fixture.independentPairs.length];
      res = http.get(`${BASE_URL}/api/v1/accounts/${pair.srcAccountId}/balance`, {
        headers: authHeaders(pair.srcJwt),
        timeout: '10s',
      });
    } else if (pick < 8) {
      const h = fixture.historyAccount;
      res = http.get(`${BASE_URL}/api/v1/accounts/${h.accountId}/transactions?limit=20&offset=0`, {
        headers: authHeaders(h.jwt),
        timeout: '10s',
      });
    } else {
      isWrite = true;
      const pair = fixture.independentPairs[vuIdx % fixture.independentPairs.length];
      const key = `${RUN_ID}-${isMeasure ? 'M' : 'W'}-${__VU}-${iter}`;
      const body = JSON.stringify({
        sourceAccountId: pair.srcAccountId,
        destinationAccountId: pair.dstAccountId,
        money: { amount: '1.00', currency: 'USD', description: 'perf-mixed' },
      });
      res = http.post(`${BASE_URL}/api/v1/transfers`, body, {
        headers: authHeaders(pair.srcJwt, key),
        timeout: '10s',
      });
    }
  }

  if (isMeasure && res) {
    measuredRequests.add(1);
    measuredLatency.add(res.timings.duration);
    if (res.status === 201) {
      measuredTx201.add(1);
    } else if (res.status === 422 && SCENARIO === 'competing_balance') {
      measuredBusiness422.add(1);
    } else if (res.status !== 200) {
      measuredSystemErrors.add(1);
    }
  }
}

export function warmupPhase() {
  executeOnce(false);
}

export function measurePhase() {
  executeOnce(true);
}

export function handleSummary(data) {
  const m = data.metrics;
  const reqCount = m.measured_requests ? m.measured_requests.values.count : 0;
  const tx201 = m.measured_tx_201 ? m.measured_tx_201.values.count : 0;
  const biz422 = m.measured_business_422 ? m.measured_business_422.values.count : 0;
  const sysErr = m.measured_system_errors ? m.measured_system_errors.values.count : 0;
  const lat = m.measured_latency ? m.measured_latency.values : {};

  const summary = {
    runId: RUN_ID,
    scenario: SCENARIO,
    vus: VUS,
    warmupSeconds: WARMUP_S,
    measureSeconds: MEASURE_S,
    requests: reqCount,
    rps: Number((reqCount / MEASURE_S).toFixed(2)),
    tx201Count: tx201,
    tx201PerSec: Number((tx201 / MEASURE_S).toFixed(2)),
    businessRejections422: biz422,
    systemErrors: sysErr,
    errorRatePct: reqCount > 0 ? Number(((sysErr / reqCount) * 100).toFixed(3)) : 0,
    businessRejectionPct: reqCount > 0 ? Number(((biz422 / reqCount) * 100).toFixed(2)) : 0,
    latencyMs: {
      avg: Number((lat.avg || 0).toFixed(2)),
      p50: Number((lat['p(50)'] || lat.med || 0).toFixed(2)),
      p95: Number((lat['p(95)'] || 0).toFixed(2)),
      p99: Number((lat['p(99)'] || 0).toFixed(2)),
      max: Number((lat.max || 0).toFixed(2)),
    },
  };

  return {
    [`/results/${RUN_ID}.json`]: JSON.stringify(summary, null, 2),
    stdout: `SUMMARY ${RUN_ID}: rps=${summary.rps} tx201=${tx201} biz422=${biz422} sysErr=${sysErr} p50=${summary.latencyMs.p50}ms p95=${summary.latencyMs.p95}ms p99=${summary.latencyMs.p99}ms\n`,
  };
}
