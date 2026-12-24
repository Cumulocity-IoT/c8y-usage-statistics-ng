// Opens the built web app (dist/) in Chrome against a stubbed Cumulocity API and
// visits every page. Fails on script errors, missing menu entries or pages that do
// not show their data. Unit tests do not load the real bundle, so they cannot see
// a dependency update that breaks the app at start-up.
//
// Usage, in usage-statistics-app/ after `ng build`:
//   npm install --no-save --no-package-lock playwright-core@1.57.0
//   node smoke-test/smoke-test.mjs
// playwright-core is not a devDependency on purpose, so it adds no Dependabot alerts.

import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { extname, join, normalize } from 'node:path';
import { chromium } from 'playwright-core';

const dist = join(import.meta.dirname, '../dist/usage-statistics-app');
const context = '/apps/sag-pkg-usage-statistics';
const types = { '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html', '.json': 'application/json', '.svg': 'image/svg+xml' };

const roles = ['ROLE_TENANT_STATISTICS_READ', 'ROLE_TENANT_MANAGEMENT_READ'].map((id) => ({ id, name: id }));
const user = { id: 'smoke', userName: 'smoke', firstName: 'Smoke', lastName: 'Test', effectiveRoles: roles };
const tenant = { name: 't100', domainName: 'smoke.example.com', allowCreateTenants: true, customProperties: {}, applications: { references: [] } };
const usedBy = [{ name: 'smoke-service', cpu: 1500, memory: 2048, cause: 'Owner' }];
const summary = {
  day: '2026-01-01', deviceCount: 4321, deviceEndpointCount: 4321, deviceWithChildrenCount: 4321, requestCount: 10, deviceRequestCount: 5,
  eventsCreatedCount: 1, eventsUpdatedCount: 1, alarmsCreatedCount: 1, alarmsUpdatedCount: 1, inventoriesCreatedCount: 1,
  inventoriesUpdatedCount: 1, measurementsCreatedCount: 1, totalResourceCreateAndUpdateCount: 7, storageSize: 1073741824,
  subscribedApplications: ['smoke-service'], resources: { cpu: 1500, memory: 2048, usedBy }
};
const app = { id: '1', name: 'Usage Statistics', key: 'sag-pkg-usage-statistics-application-key', contextPath: 'sag-pkg-usage-statistics', type: 'HOSTED', owner: { tenant: { id: 't100' } }, manifest: {}, config: {} };
const deviceClasses = [{ className: 'Smoke class', count: 77, avgMinMea: 0, avgMaxMea: 10 }];
const devices = { totalMeas: 987654, totalDeviceCount: 4321, totalDeviceClasses: deviceClasses, tenantAggregation: {} };
const usage = { cpu: 1500, memory: 2048, avgCPU: 1.5, avgMemory: 2048, avgMemoryGiB: 2, ccus: 1, usedBy: [{ name: 'smoke-service', avgCPU: 1.5, avgMemory: 2048, avgMemoryGiB: 2, cpu: 1500, memory: 2048 }] };
const api = {
  '/tenant/currentTenant': tenant,
  '/user/currentUser': user,
  '/tenant/loginOptions': { loginOptions: [{ type: 'BASIC', authenticationRestrictions: {} }] },
  '/tenant/statistics/summary': summary,
  '/tenant/tenants': { tenants: [{ id: 't101', domain: 'sub.example.com', company: 'Smoke Sub', status: 'ACTIVE' }], next: null },
  '/service/metrics-aggregator/devices/dailystatistics': devices,
  '/service/metrics-aggregator/microservices/': { totalUsage: usage, subTenantStat: {} },
  '/service/metrics-aggregator/tenants/': { totalTenantStat: { ...summary, meas: 987654, storageHumanReadable: '1.00' }, subTenantStat: {} },
  '/service/metrics-aggregator/health': { status: 'UP' },
  '/application/applications/sag-pkg-usage-statistics/manifest': { ...app, application: app, manifest: app },
  '/application/applications/1': app,
  '/apps/public/public-options@app-sag-pkg-usage-statistics/options.json': {},
  '/inventory/managedObjects': { managedObjects: [], statistics: { currentPage: 1, pageSize: 100 } },
  '/application/applications': { applications: [] },
  '/application/applicationsByUser/smoke': { applications: [] },
  '/application/currentApplication': app,
};
const missing = new Set();

const server = createServer(async (req, res) => {
  const path = decodeURIComponent(new URL(req.url, 'http://x').pathname);
  const json = (status, body) => res.writeHead(status, { 'Content-Type': 'application/json' }).end(JSON.stringify(body));
  if (path.startsWith(`${context}/`)) {
    const file = path.slice(context.length + 1) || 'index.html';
    try {
      const body = await readFile(join(dist, normalize(`/${file}`)));
      return res.writeHead(200, { 'Content-Type': types[extname(file)] || 'application/octet-stream' }).end(body);
    } catch { return json(404, {}); }
  }
  if (path.startsWith('/service/metrics-aggregator/devices/monthly/')) return json(200, devices);
  if (path.startsWith('/tenant/statistics/device/t100/monthly/')) return json(200, { statistics: [{ deviceId: 'smoke-device', deviceType: 'smoke-type', count: 600 }], next: null });
  if (api[path]) return json(200, api[path]);
  missing.add(`${req.method} ${req.url}`);
  return json(404, { error: 'general/Not Found', message: path });
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${server.address().port}${context}/index.html`;

const browser = await chromium.launch({ channel: 'chrome' });
const page = await browser.newPage({ viewport: { width: 1600, height: 1000 } });
const errors = [];
page.on('pageerror', (e) => errors.push(`script error: ${e.message}`));
page.on('console', (m) => m.type() === 'error' && !/Failed to load resource/.test(m.text()) && errors.push(`console: ${m.text()}`)); 
await page.addInitScript(() => sessionStorage.setItem('_tcy8', btoa('t100/smoke:smoke')));

// Page -> texts that only show once the page has loaded and rendered its data.
const pages = {
  'monthly-snapshot': ['987,654', '4,321', 'Smoke class'],
  'device-statistics/overview': ['Total', 'Class A', 'Devices'],
  'device-statistics/device-data': ['smoke-device', 'smoke-type', 'Class A'],
  'device-statistics/aggregation': ['987,654', '4,321', 'Smoke class'],
  'microservice-statistics/microservice-data': ['smoke-service'],
  'microservice-statistics/microservice-aggregation': ['smoke-service', '2048.00'],
  'tenant-statistics/tenant-data': ['4321', 'Total Requests'],
  'tenant-statistics/tenant-aggregation': ['987,654', '4,321']
};
const menu = ['Monthly Snapshot', 'Device Statistics', 'Microservice Statistics', 'Tenant Statistics'];

for (const [route, texts] of Object.entries(pages)) {
  await page.goto(`${base}#/${route}`);
  const wanted = [...menu, ...texts];
  await page.waitForFunction((all) => all.every((t) => document.body.innerText.includes(t)), wanted, { timeout: 30_000 }).catch(() => {});
  const text = await page.locator('body').innerText();
  const absent = wanted.filter((t) => !text.includes(t));
  if (absent.length) errors.push(`${route}: not shown: ${absent.join(', ')}`);
  console.log(`${absent.length ? 'FAIL' : 'ok  '} ${route}`);
}

await browser.close();
server.close();
if (errors.length) {
  console.error(`\n${[...new Set(errors)].join('\n')}\n\nNot stubbed (404):\n${[...missing].join('\n')}`);
  process.exit(1);
}
console.log('Smoke test passed.');
