// M7 advanced load scenarios (F-13-ii, S-9). Run them through loadtest/run.sh <scenario>, which starts a
// throwaway stack, measures delivery latency in the database afterwards (loadtest/scenarios.sql) and records
// the machine and configuration. Running this alone needs that stack.
//
// Every scenario has the same four phases, back to back:
//   warmup   WARMUP long, not reported (the JVMs compile the hot paths)
//   control  CONTROL long: the main traffic only
//   test     TEST long: the main traffic, plus the condition under test
//   after    AFTER long: the main traffic only again. It shows recovery, and any drift over the run,
//            which a comparison of test with control alone would mistake for an effect.
// Control, test and after run in the same stack, one after the other, so they are compared with each other
// rather than with another run.
//
// Events carry their phase in their type (load.control, ...). Endpoints carry their group at the start of
// their name (quiet-t3-e0). So scenarios.sql can split delivery latency by phase and group from the database
// alone. Every tenant has 2 endpoints, both subscribed to every phase's type, as in the baseline.
//
// SCENARIO:
//   noisy-tenant   TENANTS "quiet" tenants share RATE events/s in every phase. In the test phase one more
//                  tenant, "noisy", also sends NOISY_MULTIPLE times one quiet tenant's rate. Its ingest limit
//                  is raised for that through the operator API, as an operator would for a large customer;
//                  the default (100/s) would refuse most of it with 429.
//   slow-endpoint  TENANTS tenants share RATE events/s in every phase. Their endpoints are "healthy", except
//                  tenant 0's second one, "slow". In the test phase the receiver hangs on every request to
//                  it, for longer than the sender's request timeout. From the after phase on it answers again.
//   many-tenants   TENANTS "busy" tenants and IDLE_TENANTS "idle" ones exist from the start. Control and
//                  after: the busy tenants send RATE events/s. Test: the same total, but IDLE_RATE of it comes
//                  from the idle tenants in turn, so each sends about once every IDLE_TENANTS / IDLE_RATE s.
//
// A constant-arrival-rate executor starts its rate of iterations per second whatever the response times, so a
// slow server shows up as latency (and, past maxVUs, as dropped iterations), not as a lower request rate.
//
// Environment (run.sh sets all of these): SCENARIO, API, RECEIVER, RECEIVER_FROM_WORKERS, OPERATOR_KEY, RATE,
// TENANTS, WARMUP, CONTROL, TEST, AFTER, NOISY_MULTIPLE, IDLE_TENANTS, IDLE_RATE, SUMMARY_FILE.
// OPERATOR_KEY comes from the environment, never the command line.
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';

const SCENARIO = __ENV.SCENARIO;
const API = __ENV.API || 'http://127.0.0.1:18080';
const RECEIVER = __ENV.RECEIVER || 'http://127.0.0.1:19000';
const RECEIVER_FROM_WORKERS = __ENV.RECEIVER_FROM_WORKERS || 'http://receiver:9000';
const OPERATOR_KEY = __ENV.OPERATOR_KEY;
const RATE = Number(__ENV.RATE || 200);
const TENANTS = Number(__ENV.TENANTS || 10);
const NOISY_MULTIPLE = Number(__ENV.NOISY_MULTIPLE || 10);
const IDLE_TENANTS = Number(__ENV.IDLE_TENANTS || 990);
const IDLE_RATE = Number(__ENV.IDLE_RATE || 10);
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'k6-summary.json';
const PHASES = ['warmup', 'control', 'test', 'after'];
const DURATIONS = {
  warmup: __ENV.WARMUP || '30s',
  control: __ENV.CONTROL || '2m',
  test: __ENV.TEST || '2m',
  after: __ENV.AFTER || '2m',
};
const ENDPOINTS_PER_TENANT = 2;
// Requirements: load tests use payloads of about 1 KB.
const PADDING = 'x'.repeat(960);
// Setup creates tenants, endpoints and receiver secrets this many requests at a time.
const SETUP_BATCH = 50;

if (!OPERATOR_KEY) {
  throw new Error('OPERATOR_KEY is not set (loadtest/run.sh generates one for its stack)');
}

/** Seconds in a k6 duration such as 30s, 2m or 1m30s. */
function seconds(duration) {
  const units = { ms: 0.001, s: 1, m: 60, h: 3600 };
  let total = 0;
  let matched = '';
  for (const [part, value, unit] of duration.matchAll(/(\d+(?:\.\d+)?)(ms|s|m|h)/g)) {
    total += Number(value) * units[unit];
    matched += part;
  }
  if (matched !== duration || total <= 0) {
    throw new Error(`not a duration: ${duration}`);
  }
  return total;
}

const STARTS = {};
{
  let at = 0;
  for (const phase of PHASES) {
    STARTS[phase] = at;
    at += seconds(DURATIONS[phase]);
  }
}

function range(from, to) {
  return Array.from({ length: to - from }, (_, i) => from + i);
}

/**
 * Who exists and who sends what, decided here at init, so every VU computes the same layout.
 * tenants[i].endpoints are the endpoint groups. A stream is one k6 scenario: a rate, in one phase, over some
 * tenants in turn. role is "main" for the traffic every phase has, else the condition under test.
 */
function layout() {
  const tenants = [];
  const streams = [];
  const actions = [];
  const main = (group) => range(0, TENANTS).map(() => {
    tenants.push({ group, endpoints: [group, group] });
    return tenants.length - 1;
  });
  const everyPhase = (who, rateIn) => {
    for (const phase of PHASES) {
      streams.push({ phase, role: 'main', rate: rateIn(phase), tenants: who });
    }
  };
  if (SCENARIO === 'noisy-tenant') {
    const quiet = main('quiet');
    tenants.push({ group: 'noisy', endpoints: ['noisy', 'noisy'], noisy: true });
    everyPhase(quiet, () => RATE);
    streams.push({ phase: 'test', role: 'noisy', rate: NOISY_MULTIPLE * RATE / TENANTS, tenants: [tenants.length - 1] });
  } else if (SCENARIO === 'slow-endpoint') {
    const all = main('healthy');
    tenants[0].endpoints = ['healthy', 'slow'];
    everyPhase(all, () => RATE);
    actions.push({ phase: 'test', mode: 'hang' }, { phase: 'after', mode: 'ok' });
  } else if (SCENARIO === 'many-tenants') {
    const busy = main('busy');
    const idle = range(0, IDLE_TENANTS).map(() => {
      tenants.push({ group: 'idle', endpoints: ['idle', 'idle'] });
      return tenants.length - 1;
    });
    if (IDLE_RATE >= RATE) {
      throw new Error('IDLE_RATE must be below RATE: the test phase keeps the total rate');
    }
    everyPhase(busy, (phase) => (phase === 'test' ? RATE - IDLE_RATE : RATE));
    streams.push({ phase: 'test', role: 'idle', rate: IDLE_RATE, tenants: idle });
  } else {
    throw new Error(`SCENARIO must be noisy-tenant, slow-endpoint or many-tenants, not ${SCENARIO}`);
  }
  for (const stream of streams) {
    stream.name = `${stream.phase}_${stream.role}`;
  }
  return { tenants, streams, actions };
}

const LAYOUT = layout();
const STREAMS = Object.fromEntries(LAYOUT.streams.map((s) => [s.name, s]));

function endpointName(tenant, e) {
  return `${LAYOUT.tenants[tenant].endpoints[e]}-t${tenant}-e${e}`;
}

const scenarios = {};
const thresholds = {};
for (const s of LAYOUT.streams) {
  // Enough VUs for every request to take up to 1.5 s at this rate before iterations are dropped. 50 are
  // ready from the start, as in the baseline: a VU created mid-run takes long enough that k6 drops the
  // iterations that came due meanwhile, and each phase is its own scenario with its own VUs.
  const maxVUs = Math.max(50, Math.ceil(s.rate * 1.5));
  scenarios[s.name] = {
    executor: 'constant-arrival-rate',
    rate: s.rate,
    timeUnit: '1s',
    preAllocatedVUs: Math.min(maxVUs, 50),
    maxVUs,
    startTime: `${STARTS[s.phase]}s`,
    duration: DURATIONS[s.phase],
    exec: 'send',
  };
  if (s.phase !== 'warmup') {
    // Every stream's numbers must be referenced here to appear in the summary. The ingest target (p99 under
    // 100 ms) is checked on the main traffic, at the target rate; the noisy tenant's is recorded only.
    thresholds[`http_req_duration{scenario:${s.name}}`] = [s.role === 'main' ? 'p(99)<100' : 'max>=0'];
    thresholds[`http_req_failed{scenario:${s.name}}`] = ['rate==0'];
    thresholds[`dropped_iterations{scenario:${s.name}}`] = ['count==0'];
    thresholds[`http_reqs{scenario:${s.name}}`] = ['count>0'];
  }
}
for (const a of LAYOUT.actions) {
  scenarios[`${a.phase}_mode_${a.mode}`] = {
    executor: 'shared-iterations',
    vus: 1,
    iterations: 1,
    startTime: `${STARTS[a.phase]}s`,
    exec: 'setMode',
    env: { MODE: a.mode },
  };
}

export const options = {
  setupTimeout: '10m',
  teardownTimeout: '1m',
  // Responses aren't read during the test; setup asks for its bodies explicitly.
  discardResponseBodies: true,
  summaryTrendStats: ['min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  scenarios,
  // A crossed threshold makes k6 exit 99; run.sh records that and still measures delivery latency.
  thresholds,
};

function params(key, extra = {}) {
  return {
    headers: { Authorization: `Bearer ${key}`, 'Content-Type': 'application/json' },
    responseType: 'text',
    ...extra,
  };
}

/** Sends requests SETUP_BATCH at a time and returns the parsed bodies, failing on any non-2xx answer. */
function batch(requests, what) {
  const bodies = [];
  for (let i = 0; i < requests.length; i += SETUP_BATCH) {
    for (const res of http.batch(requests.slice(i, i + SETUP_BATCH))) {
      if (res.status < 200 || res.status > 299) {
        // The status only: bodies of these calls carry API keys and signing secrets.
        throw new Error(`${what} answered ${res.status}`);
      }
      bodies.push(res.body ? JSON.parse(res.body) : null);
    }
  }
  return bodies;
}

// Creates the tenants and their endpoints, raises the noisy tenant's ingest limit, and gives the receiver
// each endpoint's signing secret.
export function setup() {
  const types = PHASES.map((p) => `load.${p}`);
  const created = batch(LAYOUT.tenants.map((_, t) => ['POST', `${API}/admin/v1/tenants`,
    JSON.stringify({ name: `load-${t}` }), params(OPERATOR_KEY)]), 'creating a tenant');
  const keys = created.map((c) => c.api_key);

  const noisy = LAYOUT.tenants.findIndex((t) => t.noisy);
  if (noisy >= 0) {
    const rate = STREAMS.test_noisy.rate;
    // 20% above its sending rate, and a burst of one second's worth, so k6's timing jitter isn't refused.
    batch([['PUT', `${API}/admin/v1/tenants/${created[noisy].tenant.id}/rate-limits/ingest`,
      JSON.stringify({ rate: rate * 1.2, burst: Math.max(200, Math.ceil(rate)) }), params(OPERATOR_KEY)]],
    'raising the noisy tenant\'s ingest limit');
  }

  const names = [];
  const requests = [];
  LAYOUT.tenants.forEach((_, t) => {
    for (let e = 0; e < ENDPOINTS_PER_TENANT; e++) {
      names.push(endpointName(t, e));
      requests.push(['POST', `${API}/v1/endpoints`, JSON.stringify({
        url: `${RECEIVER_FROM_WORKERS}/hooks/${endpointName(t, e)}`,
        event_types: types,
      }), params(keys[t])]);
    }
  });
  const endpoints = batch(requests, 'creating an endpoint');
  batch(endpoints.map((ep, i) => ['PUT', `${RECEIVER}/_control/endpoints/${names[i]}/secret`, ep.secret,
    { responseType: 'none' }]), 'the receiver, given a secret,');
  return { keys };
}

export function send(data) {
  const stream = STREAMS[exec.scenario.name];
  // iterationInTest is unique within a scenario across all VUs, so with the stream name it makes a unique key.
  const n = exec.scenario.iterationInTest;
  const tenant = stream.tenants[n % stream.tenants.length];
  const res = http.post(`${API}/v1/events`, JSON.stringify({ seq: n, stream: stream.name, padding: PADDING }), {
    headers: {
      Authorization: `Bearer ${data.keys[tenant]}`,
      'Content-Type': 'application/json',
      'Idempotency-Key': `${stream.name}-${n}`,
      'Event-Type': `load.${stream.phase}`,
    },
    tags: { name: 'POST /v1/events' },
  });
  check(res, { 'accepted (202)': (r) => r.status === 202 });
}

/** Sets every "slow" endpoint to mode in the receiver (slow-endpoint scenario). */
function applyMode(mode) {
  LAYOUT.tenants.forEach((_, t) => {
    for (let e = 0; e < ENDPOINTS_PER_TENANT; e++) {
      if (LAYOUT.tenants[t].endpoints[e] !== 'slow') continue;
      const res = http.put(`${RECEIVER}/_control/endpoints/${endpointName(t, e)}/mode`, mode);
      if (res.status !== 204) {
        throw new Error(`the receiver answered ${res.status} to mode ${mode} for ${endpointName(t, e)}`);
      }
    }
  });
}

export function setMode() {
  applyMode(__ENV.MODE);
}

// Whatever happened, leave the receiver answering, so run.sh can wait for the deliveries to finish.
export function teardown() {
  if (LAYOUT.actions.length > 0) {
    applyMode('ok');
  }
}

// Writes each stream's numbers, and never setup's data, which holds the tenants' API keys.
export function handleSummary(data) {
  const values = (name) => (data.metrics[name] ? data.metrics[name].values : null);
  const thresholdResults = {};
  for (const [name, metric] of Object.entries(data.metrics)) {
    for (const [rule, result] of Object.entries(metric.thresholds || {})) {
      thresholdResults[`${name} ${rule}`] = result.ok;
    }
  }
  const streams = LAYOUT.streams.filter((s) => s.phase !== 'warmup').map((s) => {
    const tag = `{scenario:${s.name}}`;
    const requests = values(`http_reqs${tag}`);
    const failed = values(`http_req_failed${tag}`);
    const dropped = values(`dropped_iterations${tag}`);
    return {
      name: s.name,
      phase: s.phase,
      role: s.role,
      rate: s.rate,
      tenants: s.tenants.length,
      requests: requests ? requests.count : 0,
      failed_rate: failed ? failed.rate : null,
      dropped_iterations: dropped ? dropped.count : 0,
      ingest_ms: values(`http_req_duration${tag}`),
    };
  });
  const summary = {
    config: {
      scenario: SCENARIO, rate: RATE, tenants: TENANTS, durations: DURATIONS,
      noisy_multiple: SCENARIO === 'noisy-tenant' ? NOISY_MULTIPLE : null,
      idle_tenants: SCENARIO === 'many-tenants' ? IDLE_TENANTS : null,
      idle_rate: SCENARIO === 'many-tenants' ? IDLE_RATE : null,
      endpoints_per_tenant: ENDPOINTS_PER_TENANT,
    },
    streams,
    vus_max: values('vus_max') ? values('vus_max').max : null,
    thresholds: thresholdResults,
  };
  const lines = streams.map((s) => (s.ingest_ms
    ? `${s.name}: ${s.requests} requests at ${s.rate}/s, p50 ${s.ingest_ms.med.toFixed(1)} ms, p99 ${s.ingest_ms['p(99)'].toFixed(1)} ms, failed rate ${s.failed_rate}, dropped ${s.dropped_iterations}`
    : `${s.name}: no requests were made`));
  return { [SUMMARY_FILE]: JSON.stringify(summary, null, 2) + '\n', stdout: lines.join('\n') + '\n' };
}
