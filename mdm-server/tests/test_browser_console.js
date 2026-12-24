const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const { webcrypto } = require('node:crypto');

const source = fs.readFileSync(path.join(__dirname, '..', 'styly_mdm', 'static', 'index.html'), 'utf8');
new vm.Script(source.match(/<script>\s*([\s\S]*?)<\/script>/)[1]);

function functionSource(name) {
  const start = source.indexOf('function ' + name + '(');
  const end = source.indexOf('\n      }', start);
  assert.ok(start >= 0 && end > start);
  return source.slice(start, end + '\n      }'.length);
}

function harness() {
  const context = vm.createContext({
    URL, Uint8Array, window: { crypto: webcrypto },
    targetTab: 'devices', selectedIds: new Set(['device']), browserPending: null,
    devices: [{ device_id: 'device', label: 'Headset A', status: 'online', open_url_supported: true }],
    browserUrl: { value: 'https://example.com/a?q=one%26two&token=secret#part' },
    browserStatus: { textContent: '', dataset: {} }, browserResults: { innerHTML: '' },
    messages: [], logs: [], timers: [], delays: [], updateButtons() {}, clearTimeout() {},
    esc(text) { return String(text).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;'); },
  });
  context.deviceById = (id) => context.devices.find(d => d.device_id === id);
  context.labelFor = (id) => (context.deviceById(id) || {}).label || id;
  context.wsSend = (message) => { context.messages.push(message); return true; };
  context.addLog = (text) => context.logs.push(text);
  context.setTimeout = (callback, delay) => { context.timers.push(callback); context.delays.push(delay); return context.timers.length; };
  for (const name of ['selectedBrowserTargets', 'renderBrowserProgress', 'browserRequestSent',
    'sendOpenUrl', 'sendCloseBrowserTabs', 'sendBrowserOperation', 'finishBrowserRequest', 'failPendingBrowserRequests']) {
    vm.runInContext(functionSource(name), context);
  }
  return context;
}

function addDevice(c, id, changes = {}) {
  c.devices.push({ device_id: id, label: id, status: 'online', open_url_supported: true, ...changes });
  c.selectedIds.add(id);
}

function finish(c, id, ok = true, message = ok ? 'Browser launch requested.' : 'No browser.') {
  c.finishBrowserRequest(c.messages.at(-1).request_id, id, message, ok);
}

test('single-target compatibility preserves URL and requires exact result correlation', () => {
  const c = harness(); c.sendOpenUrl(); c.sendOpenUrl();
  assert.equal(c.messages.length, 1);
  assert.equal(c.messages[0].url, c.browserUrl.value);
  assert.equal(c.messages[0].type, 'OPEN_URL');
  assert.deepEqual([...c.messages[0].target_devices], ['device']);
  c.finishBrowserRequest('unrelated', 'device', 'Ignored', true);
  c.finishBrowserRequest(null, 'device', 'Ignored', true);
  assert.ok(c.browserPending);
  finish(c, 'device');
  assert.equal(c.browserPending, null);
  assert.equal(c.logs.length, 1);
  assert.ok(!c.logs[0].includes('secret'));
  assert.match(c.browserStatus.textContent, /1\/1 completed.*1 requested.*0 failed/);
});

test('Quick Install sends the grant choice and turns it back on for the next distribution', async () => {
  assert.match(source, /id="grantApkPermissions" checked/);
  // The choice is read after the upload, so it must not change during it.
  assert.match(functionSource('updateButtons'), /grantApkPermissions\.disabled = uploadInProgress;/);
  const sent = [];
  const c = vm.createContext({
    uploadInProgress: false, selectedIds: new Set(['a', 'b']), onlineTargets: ids => ids,
    deviceTaskState: {}, grantApkPermissions: { checked: false }, apkFile: {}, apkName: {},
    ensureUploaded: async () => ({ apk_url: '/app.apk', apk_filename: 'app.apk' }),
    wsSend(msg) { sent.push(msg); return true; },
    updateTaskCell() {}, updateButtons() {}, addLog() {},
  });
  vm.runInContext(functionSource('sendInstall'), c);
  for (const expected of [false, true]) {
    c.sendInstall();
    await new Promise(setImmediate);
    assert.equal(sent.at(-1).grant_permissions, expected);
  }
});

function installHarness(ids) {
  const c = vm.createContext({
    deviceTaskState: {}, awaitingPermissions: new Set(), devices: [], selectedIds: new Set(), timers: [], logs: [], painted: [],
    deviceSelectionAnchorId: null, powerConfirm: {}, window: {}, updateTaskCell(id) { c.painted.push(id); }, render() {},
    syncActiveGroupSelection() {}, labelFor: id => id, addLog(text, tone) { c.logs.push([text, tone]); },
    knownIds: () => new Set(ids), getDeviceId: d => d.device_id, isOnline: d => d.status === 'online',
    setTimeout(callback, delay) { assert.equal(delay, 180000); c.timers.push(callback); }, esc: text => String(text).replaceAll('<', '&lt;'),
  });
  for (const name of ['handleMessage', 'permissionText', 'taskCellHtml']) vm.runInContext(functionSource(name), c);
  c.install = (id, filename, permission_status = 'pending') => c.handleMessage({
    type: 'INSTALL_RESULT', status: 'success', device_id: id, apk_filename: filename, permission_status });
  c.report = (id, filename, status, detail = '') => c.handleMessage({
    type: 'INSTALL_PERMISSION_RESULT', device_id: id, apk_filename: filename, status, detail });
  c.list = status => c.handleMessage({ type: 'DEVICE_LIST', devices: ids.map(id => ({ device_id: id, status })) });
  return c;
}

test('a permission report updates only its own install', () => {
  const c = installHarness(['one']);
  c.install('one', 'a.apk');
  assert.match(c.taskCellHtml('one'), /installed.*checking permissions/);
  c.install('one', 'b.apk');
  c.report('one', 'a.apk', 'incomplete', 'ADB off');
  assert.equal(c.deviceTaskState.one.permissionStatus, 'pending');
  c.painted.length = 0;
  c.report('one', 'b.apk', 'incomplete', '<script>');
  assert.deepEqual(c.painted, ['one']);
  assert.deepEqual(c.logs.at(-1), ['[WARN] permissions incomplete for b.apk on one - <script>', 'warn']);
  assert.match(c.taskCellHtml('one'), /ins-warning" title="&lt;script>">permissions incomplete/);
  c.timers.forEach(expire => expire());
  assert.equal(c.deviceTaskState.one.permissionStatus, 'incomplete');
  c.install('one', 'c.apk', 'skipped');
  assert.match(c.taskCellHtml('one'), /permissions skipped/);
  c.install('one', 'd.apk', null);
  assert.match(c.taskCellHtml('one'), /ins-warning.*permissions unverified/);
});

test('a lost permission report always ends in a warning', () => {
  const c = installHarness(['one', 'two', 'three']);
  ['one', 'three', 'two'].forEach(id => c.install(id, 'app.apk'));
  c.report('three', 'app.apk', 'verified');
  c.deviceTaskState.two = { task: 'verify', status: 'verifying' };
  c.logs.length = c.painted.length = 0;

  c.list('offline');
  assert.deepEqual(Object.keys(c.deviceTaskState), ['one']);
  c.timers.forEach(expire => expire());
  assert.deepEqual(c.logs, ['one', 'two'].map(id =>
    ['[WARN] permissions unverified for app.apk on ' + id + ' - no report received', 'warn']));
  assert.deepEqual(c.painted, ['one', 'two']);
  c.list('offline');
  c.list('online');
  assert.match(c.taskCellHtml('one'), /permissions unverified/);

  c.install('one', 'app.apk');
  c.report('one', 'app.apk', 'verified');
  assert.match(c.taskCellHtml('one'), /permissions verified/);
});

test('the last report wins when a file is installed again before the first report', () => {
  const c = installHarness(['one']);
  c.install('one', 'app.apk');
  c.install('one', 'app.apk');
  c.report('one', 'app.apk', 'incomplete', 'App replaced during grants');
  c.report('one', 'app.apk', 'verified');
  assert.match(c.taskCellHtml('one'), /permissions verified/);
  c.logs.length = 0;
  c.timers.forEach(expire => expire());
  assert.deepEqual(c.logs, []);

  c.install('one', 'app.apk');
  c.install('one', 'app.apk', 'skipped');
  c.report('one', 'app.apk', 'verified');
  assert.match(c.taskCellHtml('one'), /permissions skipped/);
});

test('multi/group request snapshots all targets and handles mixed out-of-order results', () => {
  const c = harness();
  c.targetTab = 'groups';
  addDevice(c, 'second', { label: '<Headset B>' });
  addDevice(c, 'old', { open_url_supported: false });
  addDevice(c, 'offline', { status: 'offline' });
  c.sendOpenUrl();
  assert.deepEqual([...c.messages[0].target_devices], ['device', 'second', 'old', 'offline']);
  assert.equal(c.browserPending.targets.size, 4);
  const requestId = c.messages[0].request_id;
  c.selectedIds = new Set(['other']);
  c.devices[1].label = 'Renamed after dispatch';
  finish(c, 'second');
  assert.match(c.browserStatus.textContent, /1\/4 completed.*3 pending/);
  assert.match(c.browserResults.innerHTML, /&lt;Headset B&gt;/);
  assert.ok(!c.browserResults.innerHTML.includes('Renamed'));
  c.browserRequestSent({ request_id: requestId, device_id: 'second' });
  c.finishBrowserRequest(requestId, 'unknown', 'Ignore', false);
  finish(c, 'second', false, 'Duplicate result');
  assert.equal(c.logs.length, 1);
  assert.equal(c.browserPending.targets.get('second').status, 'requested');
  finish(c, 'offline', false, 'Headset offline.');
  finish(c, 'old', false, 'Update the MDM client.');
  assert.ok(c.browserPending);
  finish(c, 'device');
  assert.equal(c.browserPending, null);
  assert.match(c.browserStatus.textContent, /4\/4 completed.*2 requested.*2 failed/);
  assert.equal(c.logs.length, 4);
  assert.match(c.browserResults.innerHTML, /Headset offline/);
  assert.match(c.browserResults.innerHTML, /Update the MDM client/);
});

test('requires an eligible selected headset outside attention mode; unavailable peers are retained', () => {
  const cases = [c => c.selectedIds.clear(), c => c.devices[0].status = 'offline',
    c => c.devices[0].open_url_supported = false, c => c.targetTab = 'attention'];
  for (const change of cases) {
    const c = harness(); change(c); c.sendOpenUrl(); assert.equal(c.messages.length, 0);
  }
  const c = harness(); c.selectedIds.add('missing'); c.sendOpenUrl();
  assert.deepEqual([...c.messages[0].target_devices], ['device', 'missing']);
});

test('invalid web URLs do not dispatch', () => {
  for (const url of ['file:///sdcard/x', 'https://user:pass@example.com', 'https://@example.com',
    'https://example.com\\@evil.com', ' https://example.com', 'https://example.com/\n', 'example.com']) {
    const c = harness(); addDevice(c, 'second'); c.browserUrl.value = url; c.sendOpenUrl();
    assert.equal(c.messages.length, 0, url);
  }
});

test('timeout preserves completed peers, ignores late results and never resends', () => {
  const c = harness(); addDevice(c, 'second'); c.sendOpenUrl();
  const oldRequestId = c.messages[0].request_id;
  finish(c, 'second'); c.timers[0]();
  assert.equal(c.browserPending, null); assert.equal(c.messages.length, 1);
  assert.match(c.browserStatus.textContent, /2\/2 completed.*1 requested.*1 failed/);
  assert.match(c.browserResults.innerHTML, /not confirmed/);
  c.sendOpenUrl();
  c.finishBrowserRequest(oldRequestId, 'device', 'Late old result', true);
  assert.equal(c.browserPending.targets.get('device').status, 'pending');
  c.timers[0]();
  assert.equal(c.browserPending.targets.get('device').status, 'pending');
  assert.equal(c.messages.length, 2);
});

test('disconnect settles only unfinished peers and explicit retry gets a new request ID', () => {
  const c = harness(); addDevice(c, 'second'); c.sendOpenUrl(); finish(c, 'device');
  c.failPendingBrowserRequests('Connection lost.');
  assert.equal(c.browserPending, null);
  assert.equal(c.messages.length, 1);
  assert.match(c.browserStatus.textContent, /1 requested.*1 failed/);
  assert.match(c.browserResults.innerHTML, /Headset A<\/strong>: Browser launch requested/);
  c.sendOpenUrl(); assert.equal(c.messages.length, 2);
  assert.notEqual(c.messages[0].request_id, c.messages[1].request_id);
});

test('request-wide validation errors settle every pending target and failed send never waits', () => {
  const c = harness(); addDevice(c, 'second'); c.sendOpenUrl();
  finish(c, null, false, 'Invalid URL.');
  assert.equal(c.browserPending, null);
  assert.match(c.browserStatus.textContent, /0 requested.*2 failed/);
  c.wsSend = () => false;
  c.sendOpenUrl();
  assert.equal(c.browserPending, null);
  assert.match(c.browserResults.innerHTML, /not sent/);
  assert.equal(c.timers.length, 1);
});

test('Close All Tabs supports multiple old clients without a URL and shows partial outcomes', () => {
  const c = harness();
  c.devices[0].open_url_supported = false;
  c.devices[0].close_browser_tabs_supported = true;
  addDevice(c, 'second', { open_url_supported: false, close_browser_tabs_supported: true });
  c.browserUrl.value = '';
  c.sendCloseBrowserTabs();
  assert.equal(c.messages[0].type, 'CLOSE_BROWSER_TABS');
  assert.equal('url' in c.messages[0], false);
  assert.deepEqual([...c.messages[0].target_devices], ['device', 'second']);
  assert.equal(c.delays[0], 95000);
  const requestId = c.messages[0].request_id;
  c.finishBrowserRequest(requestId, 'second', 'Closed 2 tabs; 1 remains.', 'partial');
  assert.match(c.browserStatus.textContent, /0 confirmed.*1 partial.*0 failed/);
  c.finishBrowserRequest(requestId, 'device', 'Closed 3 tabs; 0 remain.', 'confirmed');
  assert.equal(c.browserPending, null);
  assert.match(c.browserStatus.textContent, /1 confirmed.*1 partial.*0 failed/);
  assert.match(c.browserResults.innerHTML, /Closed 2 tabs; 1 remains/);
  assert.ok(c.logs.every(line => line.startsWith('Close All Tabs on')));
});

test('Close All Tabs and Open URL cannot overlap in the console', () => {
  const c = harness(); c.devices[0].close_browser_tabs_supported = true;
  c.sendOpenUrl(); c.sendCloseBrowserTabs(); assert.equal(c.messages.length, 1);
  finish(c, 'device'); c.sendCloseBrowserTabs(); c.sendOpenUrl();
  assert.equal(c.messages.length, 2);
  c.browserRequestSent({ type: 'OPEN_URL_SENT', request_id: c.messages[1].request_id, device_id: 'device' });
  assert.equal(c.browserPending.targets.get('device').message, 'Sending browser request...');
  c.timers[1](); assert.equal(c.browserPending, null);
  assert.match(c.browserResults.innerHTML, /Some tabs may already be closed/);
});

test('Close All Tabs requires its own availability and preserves completed rows on disconnect', () => {
  const c = harness(); c.sendCloseBrowserTabs(); assert.equal(c.messages.length, 0);
  c.devices[0].close_browser_tabs_supported = true;
  addDevice(c, 'second', { close_browser_tabs_supported: true });
  c.sendCloseBrowserTabs();
  c.finishBrowserRequest(c.messages[0].request_id, 'device', 'No tabs remain.', 'confirmed');
  c.failPendingBrowserRequests('Connection lost. Check the headset.');
  assert.match(c.browserStatus.textContent, /1 confirmed.*0 partial.*1 failed/);
  assert.match(c.browserResults.innerHTML, /No tabs remain/);
  assert.equal(c.messages.length, 1);
});
