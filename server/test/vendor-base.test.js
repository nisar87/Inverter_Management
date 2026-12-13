'use strict';
const test = require('node:test');
const assert = require('node:assert');
const { vendorBase } = require('../poller');

const REAL = 'https://smartsolar.net.pk/api/inverter/';
test('production always talks to the real vendor', () => {
  assert.strictEqual(vendorBase({}), REAL);
  assert.strictEqual(vendorBase({ VENDOR_BASE_URL: 'http://127.0.0.1:18080/api/inverter/' }), REAL, 'the override needs the test switch');
});
test('the release gate may use a fake vendor on this machine only', () => {
  const on = { E2E_TEST_MODE: '1' };
  assert.strictEqual(vendorBase({ ...on, VENDOR_BASE_URL: 'http://127.0.0.1:18080/api/inverter/' }), 'http://127.0.0.1:18080/api/inverter/');
  assert.strictEqual(vendorBase({ ...on, VENDOR_BASE_URL: 'http://localhost:18080/api/inverter/' }), 'http://localhost:18080/api/inverter/');
  for (const bad of ['http://evil.example.com/api/inverter/', 'https://127.0.0.1:18080/api/inverter/', 'http://127.0.0.1.evil.com:80/api/inverter/', 'http://127.0.0.1:18080/other/', '']) {
    assert.strictEqual(vendorBase({ ...on, VENDOR_BASE_URL: bad }), REAL, bad);
  }
});
