import { check, sleep } from 'k6';
import exec from 'k6/execution';
import http from 'k6/http';
import { baseUrl, jsonBody, requestParams } from './config.js';

export { options } from './config.js';

const url = baseUrl(8088);
const conflictExpected = http.expectedStatuses(409);
const notFoundExpected = http.expectedStatuses(404);

export function setup() {
  return `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

export default function (runId) {
  const key = `k6:${runId}:${exec.scenario.iterationInTest}`;
  const value = `value-${exec.scenario.iterationInTest}`;

  const set = http.put(`${url}/cache/${key}?ttl=60`, value, requestParams('PUT /cache/:key'));
  check(set, { 'SET returns 204': (res) => res.status === 204 });

  const get = http.get(`${url}/cache/${key}`, requestParams('GET /cache/:key'));
  check(get, { 'GET returns the value': (res) => res.status === 200 && res.body === value });

  const nx = http.put(`${url}/cache/${key}?mode=nx`, 'other', { ...requestParams('PUT /cache/:key?mode=nx'), responseCallback: conflictExpected });
  check(nx, { 'SET NX on existing key returns 409': (res) => res.status === 409 });

  const incr = http.post(`${url}/cache/k6:${runId}:counter/incr`, null, requestParams('POST /cache/:key/incr'));
  check(incr, { 'INCR returns a number': (res) => res.status === 200 && Number.isInteger(jsonBody(res)?.value) });

  const product = http.get(`${url}/products/${(exec.scenario.iterationInTest % 20) + 1}`, requestParams('GET /products/:id'));
  check(product, { 'product read returns 200': (res) => res.status === 200 && jsonBody(res)?.id !== undefined });

  const del = http.del(`${url}/cache/${key}`, null, requestParams('DELETE /cache/:key'));
  check(del, { 'DEL returns 204': (res) => res.status === 204 });

  const missing = http.get(`${url}/cache/${key}`, { ...requestParams('GET /cache/:key (deleted)'), responseCallback: notFoundExpected });
  check(missing, { 'deleted key returns 404': (res) => res.status === 404 });

  sleep(0.2);
}
