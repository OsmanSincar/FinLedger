import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://finledger-perf-app:8080';
const SCENARIO = __ENV.SCENARIO || 'balance';
const VUS = parseInt(__ENV.VUS || '10', 10);
const WARMUP_S = parseInt(__ENV.WARMUP_SECONDS || '5', 10);
const MEASURE_S = parseInt(__ENV.MEASURE_SECONDS || '12', 10);
const RUN_ID = __ENV.RUN_ID || `${SCENARIO}_vu${VUS}`;
const SHARED_KEY = __ENV.SHARED_KEY || `K-DUP-${RUN_ID}`;
const PHASE = __ENV.PHASE;
const NONCE = __ENV.RESULT_NONCE;
if (!NONCE || !['warmup', 'measure'].includes(PHASE)) throw new Error('Missing phase or result nonce');

const fixture = JSON.parse(open('/fixtures/fixture.json'));

const measuredRequests = new Counter('measured_requests');
const measuredTx201 = new Counter('measured_tx_201');
const measuredReads = new Counter('measured_reads_200');
const measuredBusiness422 = new Counter('measured_business_422');
const measuredSystemErrors = new Counter('measured_system_errors');
const measuredLatency = new Trend('measured_latency', true);

export const options = {
  scenarios: {
    phase: {
      executor: 'constant-vus',
      vus: VUS,
      duration: `${PHASE === 'warmup' ? WARMUP_S : MEASURE_S}s`,
      gracefulStop: '12s',
    },
  },
  thresholds: {
    measured_system_errors: ['count==0'],
    measured_requests: ['count>0'],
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

  if (SCENARIO === 'balance' || (!isMeasure && ['competing_balance', 'duplicate_idempotent'].includes(SCENARIO))) {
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
    const c = fixture.competing[RUN_ID.replace(/-measure$/, '')];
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
    const dup = fixture.duplicate[RUN_ID.replace(/-measure$/, '')];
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

  measuredRequests.add(1);
  if (res) measuredLatency.add(res.timings.duration);
  let category = 'failure';
  if (res && !isWrite && res.status === 200) {
    category = 'read';
  } else if (res && isWrite && res.status === 201) {
    category = 'posting';
  } else if (res && isWrite && res.status === 422 && SCENARIO === 'competing_balance') {
    try {
      if (res.json('code') === 'INSUFFICIENT_FUNDS') category = 'insufficient';
    } catch (_) {
      // A malformed body is an unexpected result.
    }
  }
  measuredReads.add(category === 'read' ? 1 : 0);
  measuredTx201.add(category === 'posting' ? 1 : 0);
  measuredBusiness422.add(category === 'insufficient' ? 1 : 0);
  measuredSystemErrors.add(category === 'failure' ? 1 : 0);
  if (category === 'failure') console.error(`Unexpected ${isWrite ? 'write' : 'read'} HTTP status ${res ? res.status : 0}`);
}

export default function () {
  executeOnce(PHASE === 'measure');
}

export function handleSummary(data) {
  const m = data.metrics;
  const reqCount = m.measured_requests ? m.measured_requests.values.count : 0;
  const tx201 = m.measured_tx_201 ? m.measured_tx_201.values.count : 0;
  const biz422 = m.measured_business_422 ? m.measured_business_422.values.count : 0;
  const sysErr = m.measured_system_errors ? m.measured_system_errors.values.count : 0;
  const lat = m.measured_latency ? m.measured_latency.values : {};
  const seconds = PHASE === 'warmup' ? WARMUP_S : MEASURE_S;

  const summary = {
    runId: RUN_ID,
    nonce: NONCE,
    phase: PHASE,
    scenario: SCENARIO,
    vus: VUS,
    warmupSeconds: WARMUP_S,
    measureSeconds: MEASURE_S,
    requests: reqCount,
    rps: Number((reqCount / seconds).toFixed(2)),
    read200Count: m.measured_reads_200.values.count,
    tx201Count: tx201,
    tx201PerSec: Number((tx201 / seconds).toFixed(2)),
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
