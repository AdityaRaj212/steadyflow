// M6 load baseline (F-13-i): sustained ingest at RATE events/s, each event delivered to 2 endpoints.
// Run it through loadtest/run.sh, which starts a throwaway stack, measures delivery latency in the
// database afterwards and records the machine and configuration. Running it alone needs that stack.
//
// Phases, as two k6 scenarios at the same constant arrival rate:
//   warmup   WARMUP long, event type load.warmup, not reported (the JVMs compile the hot paths)
//   measure  DURATION long, event type load.measure, the only events and requests reported
// A constant-arrival-rate executor starts RATE iterations per second whatever the response times, so a
// slow server shows up as latency (and, past maxVUs, as dropped iterations), not as a lower request rate.
//
// Environment (run.sh sets all of these): API, RECEIVER, RECEIVER_FROM_WORKERS, OPERATOR_KEY, RATE,
// DURATION, WARMUP, TENANTS, SUMMARY_FILE. OPERATOR_KEY comes from the environment, never the command line.
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';

const API = __ENV.API || 'http://127.0.0.1:18080';
const RECEIVER = __ENV.RECEIVER || 'http://127.0.0.1:19000';
const RECEIVER_FROM_WORKERS = __ENV.RECEIVER_FROM_WORKERS || 'http://receiver:9000';
const OPERATOR_KEY = __ENV.OPERATOR_KEY;
const RATE = Number(__ENV.RATE || 200);
const DURATION = __ENV.DURATION || '10m';
const WARMUP = __ENV.WARMUP || '30s';
// Requirements: 10 to 50 tenants. Events go round robin, so each tenant sends RATE / TENANTS per second,
// below the default per-tenant ingest limit (100/s), which this test is not about.
const TENANTS = Number(__ENV.TENANTS || 10);
const ENDPOINTS_PER_TENANT = 2; // every event is delivered to both of its tenant's endpoints
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'k6-summary.json';
const EVENT_TYPES = ['load.warmup', 'load.measure'];
// Requirements: load tests use payloads of about 1 KB.
const PADDING = 'x'.repeat(960);
// Enough VUs for every request to take up to 1.5 s at the target rate before iterations are dropped.
const MAX_VUS = Math.max(50, Math.ceil(RATE * 1.5));

if (!OPERATOR_KEY) {
  throw new Error('OPERATOR_KEY is not set (loadtest/run.sh generates one for its stack)');
}

const arrival = {
  executor: 'constant-arrival-rate',
  rate: RATE,
  timeUnit: '1s',
  preAllocatedVUs: Math.min(MAX_VUS, 50),
  maxVUs: MAX_VUS,
};

export const options = {
  setupTimeout: '2m',
  // Responses aren't read during the test; setup asks for its bodies explicitly.
  discardResponseBodies: true,
  summaryTrendStats: ['min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    warmup: { ...arrival, duration: WARMUP, exec: 'warmup' },
    measure: { ...arrival, startTime: WARMUP, duration: DURATION, exec: 'measure' },
  },
  // The requirement targets for ingest, checked over the measured phase only. A crossed threshold makes
  // k6 exit 99; run.sh records that and still measures delivery latency.
  thresholds: {
    'http_req_duration{scenario:measure}': ['p(99)<100'],
    'http_req_failed{scenario:measure}': ['rate==0'],
    'dropped_iterations{scenario:measure}': ['count==0'],
    'http_reqs{scenario:measure}': ['count>0'],
  },
};

function json(method, url, key, body) {
  const res = http.request(method, url, body === undefined ? null : JSON.stringify(body), {
    headers: { Authorization: `Bearer ${key}`, 'Content-Type': 'application/json' },
    responseType: 'text',
  });
  if (res.status < 200 || res.status > 299) {
    // The status only: bodies of these calls carry API keys and signing secrets.
    throw new Error(`${method} ${url} answered ${res.status}`);
  }
  return res.json();
}

// Creates the tenants and their endpoints, and gives the receiver each endpoint's signing secret.
export function setup() {
  const tenants = [];
  for (let t = 0; t < TENANTS; t++) {
    const created = json('POST', `${API}/admin/v1/tenants`, OPERATOR_KEY, { name: `load-${t}` });
    for (let e = 0; e < ENDPOINTS_PER_TENANT; e++) {
      const name = `t${t}-e${e}`;
      const endpoint = json('POST', `${API}/v1/endpoints`, created.api_key, {
        url: `${RECEIVER_FROM_WORKERS}/hooks/${name}`,
        event_types: EVENT_TYPES,
      });
      const put = http.put(`${RECEIVER}/_control/endpoints/${name}/secret`, endpoint.secret);
      if (put.status !== 204) {
        throw new Error(`the receiver answered ${put.status} to the secret for ${name}`);
      }
    }
    tenants.push(created.api_key);
  }
  return { tenants };
}

function send(data, phase) {
  // iterationInTest is unique within a scenario across all VUs, so with the phase it makes a unique key.
  const n = exec.scenario.iterationInTest;
  const res = http.post(`${API}/v1/events`, JSON.stringify({ seq: n, phase, padding: PADDING }), {
    headers: {
      Authorization: `Bearer ${data.tenants[n % data.tenants.length]}`,
      'Content-Type': 'application/json',
      'Idempotency-Key': `${phase}-${n}`,
      'Event-Type': `load.${phase}`,
    },
    tags: { name: 'POST /v1/events' },
  });
  check(res, { 'accepted (202)': (r) => r.status === 202 });
}

export function warmup(data) {
  send(data, 'warmup');
}

export function measure(data) {
  send(data, 'measure');
}

// Writes only the measured phase's numbers, and never setup's data, which holds the tenants' API keys.
export function handleSummary(data) {
  const values = (name) => (data.metrics[name] ? data.metrics[name].values : null);
  const thresholds = {};
  for (const [name, metric] of Object.entries(data.metrics)) {
    for (const [rule, result] of Object.entries(metric.thresholds || {})) {
      thresholds[`${name} ${rule}`] = result.ok;
    }
  }
  const latency = values('http_req_duration{scenario:measure}');
  const requests = values('http_reqs{scenario:measure}');
  const failed = values('http_req_failed{scenario:measure}');
  const dropped = values('dropped_iterations{scenario:measure}');
  const summary = {
    config: { rate: RATE, duration: DURATION, warmup: WARMUP, tenants: TENANTS, endpoints_per_event: ENDPOINTS_PER_TENANT, max_vus: MAX_VUS },
    ingest_ms: latency,
    requests: requests ? requests.count : 0,
    failed_rate: failed ? failed.rate : null,
    dropped_iterations: dropped ? dropped.count : 0,
    vus_max: values('vus_max') ? values('vus_max').max : null,
    thresholds,
  };
  const line = latency
    ? `measure: ${summary.requests} requests, p50 ${latency.med.toFixed(1)} ms, p95 ${latency['p(95)'].toFixed(1)} ms, ` +
      `p99 ${latency['p(99)'].toFixed(1)} ms, failed rate ${summary.failed_rate}, dropped ${summary.dropped_iterations}\n`
    : 'measure: no requests were made\n';
  return { [SUMMARY_FILE]: JSON.stringify(summary, null, 2) + '\n', stdout: line };
}
