const assert = require('node:assert/strict');
const { File } = require('node:buffer');
const test = require('node:test');
const {
  createController, loadDraft, buildPayload, deviceOutcome, retryEligible,
} = require('../styly_mdm/static/configuration-packages-v1.js');
const {
  membershipGroups, selectedMembers, toggleMember, reconcileMembers, buildMembershipEdit,
  reviewMembershipDeployment,
} = require('../styly_mdm/static/group-membership.js');

const sections = [
  { id: 'basic', title: 'Basic settings', description: 'Display and power', items: [
    { id: 'brightness', label: 'Screen brightness', kind: 'range', min: 1, max: 100, default: 50 },
    { id: 'autoSleep', label: 'Auto sleep', kind: 'bool', default: false },
    { id: 'sleepDelay', label: 'Sleep delay', kind: 'delay', default: 10, options: [
      { value: 10, label: '10 minutes' }, { value: 20, label: '20 minutes' },
    ] },
    { id: 'screenOff', label: 'Screen off delay', kind: 'delay', default: -1, options: [
      { value: -1, label: 'Never' }, { value: 5, label: '5 minutes' }, { value: 20, label: '20 minutes' },
    ] },
    { id: 'shutdown', label: 'Scheduled shutdown', kind: 'schedule', default: { enabled: false, hour: 0, minute: 0, repeat: 127 } },
    { id: 'startupApp', label: 'PICO home app', kind: 'package', default: '' },
  ] },
  { id: 'network', title: 'Network & connectivity', items: [
    { id: 'wifi', label: 'Wi-Fi networks', kind: 'wifi', default: { networks: [], auto_return: false, prioritize_networks: true } },
  ] },
  { id: 'advanced', title: 'USB & advanced', items: [
    { id: 'developerMenu', label: 'Developer options menu', kind: 'bool', default: false },
  ] },
];
const lbeSections = [
  { ...sections[0], items: [...sections[0].items,
    { id: 'ipd', label: 'IPD', kind: 'range', min: 62, max: 72, step: 0.5, unit: 'mm', default: 63 }],
  },
  { id: 'safety', title: 'Safety & sensors', description: 'Safety boundaries', items: [
    { id: 'securityZone', label: 'Safety zone', kind: 'bool', default: false },
  ] },
  { id: 'lbe', title: 'LBE', description: 'Location-based experience', items: [
    { id: 'lbeMode', label: 'LBE mode', kind: 'bool', default: false },
    { id: 'lbeMap', label: 'LBE map', kind: 'lbe-map', default: null },
  ] },
];
const boundarySections = [
  ...lbeSections.filter(section => section.id !== 'safety'),
  { id: 'safety', title: 'Safety & sensors', description: 'Safety boundaries', items: [
    { id: 'securityZone', label: 'Safety zone', kind: 'bool', default: false },
    { id: 'temporaryPlayBoundary', label: 'Temporary play boundary', kind: 'bool', default: false,
      description: 'Requires LBE mode On and a managed, uploaded map ZIP.' },
  ] },
  lbeSections.find(section => section.id === 'lbe'),
];
const mapReference = { sha256: 'a'.repeat(64), name: 'Venue.zip', size: 1024 };
test('managed LBE On requires explicit Safety zone Manage and On without changing retained values', () => {
  const legacy = loadDraft(lbeSections, {
    securityZone: { managed: false, value: false },
    lbeMode: { managed: true, value: true },
    lbeMap: { managed: true, value: mapReference },
  });
  const draft = structuredClone(legacy);
  assert.throws(() => buildPayload(lbeSections, draft, legacy), /Select Manage and On for Safety zone/);
  assert.deepEqual(draft.lbeMap, legacy.lbeMap, 'the selected map remains in the draft while blocked');

  draft.securityZone = { managed: true, value: true };
  assert.deepEqual(buildPayload(lbeSections, draft, legacy).securityZone,
    { managed: true, value: true });
  draft.securityZone.value = false;
  assert.throws(() => buildPayload(lbeSections, draft, legacy), /Select Manage and On for Safety zone/);

  draft.lbeMode.value = false;
  assert.deepEqual(buildPayload(lbeSections, draft, legacy).securityZone,
    { managed: true, value: false }, 'Safety zone Off remains selectable when LBE is Off');
  assert.deepEqual(buildPayload(lbeSections, draft, legacy).lbeMap,
    { managed: false, value: mapReference }, 'LBE Off retains the selected ZIP without managing it');
});
test('metadata defaults are visible in the draft and unmanaged', () => {
  const saved = loadDraft(sections, {});
  const draft = structuredClone(saved);
  assert.deepEqual(saved.brightness, { managed: false, value: 50 });
  assert.deepEqual(saved.wifi, { managed: false, value: { networks: [], auto_return: false, prioritize_networks: true } });
  assert.deepEqual(saved.developerMenu, { managed: false, value: false });
  draft.brightness.value = 64;
  draft.shutdown.value = { enabled: true, hour: 23, minute: 10, repeat: 65 };
  const payload = buildPayload(sections, draft, saved);
  assert.deepEqual(payload.brightness, { managed: false, value: 64 });
  assert.deepEqual(payload.shutdown, { managed: false, value: { enabled: true, hour: 23, minute: 10, repeat: 65 } });
  assert.deepEqual(payload.developerMenu, { managed: false, value: false });
  assert.deepEqual(payload.wifi.value, { networks: [], auto_return: false });
  assert.equal(Object.hasOwn(payload, 'startupApp'), false,
    'unmanaged default values are not added to packages that predate the setting');
  assert.equal(saved.shutdown.value.repeat, 127);
  assert.equal(sections[0].items.find(item => item.id === 'shutdown').default.repeat, 127);
});

test('inactive schedules fill only cleared time parts from saved time or catalog defaults', () => {
  const saved = loadDraft(sections, { shutdown: { managed: true, value: {
    enabled: true, hour: 21, minute: 45, repeat: 127,
  } } });
  const draft = structuredClone(saved);
  draft.shutdown.value = { enabled: false, hour: null, minute: 30, repeat: 65 };
  assert.deepEqual(buildPayload(sections, draft, saved).shutdown.value,
    { enabled: false, hour: 21, minute: 30, repeat: 65 });

  draft.shutdown.managed = false;
  draft.shutdown.value = { enabled: true, hour: 8, minute: null, repeat: 0 };
  assert.deepEqual(buildPayload(sections, draft, saved).shutdown,
    { managed: false, value: { enabled: true, hour: 8, minute: 45, repeat: 127 } });

  const defaults = loadDraft(sections, {});
  const defaultDraft = structuredClone(defaults);
  defaultDraft.shutdown.value = { enabled: false, hour: null, minute: null, repeat: 127 };
  assert.deepEqual(buildPayload(sections, defaultDraft, defaults).shutdown.value,
    { enabled: false, hour: 0, minute: 0, repeat: 127 });

  draft.shutdown.managed = true;
  draft.shutdown.value = { enabled: true, hour: null, minute: 30, repeat: 127 };
  assert.throws(() => buildPayload(sections, draft, saved), /Enter a time for Scheduled shutdown/);
});

test('managed writes reject values outside the catalog', () => {
  for (const [id, value] of [['brightness', 0], ['sleepDelay', 15], ['screenOff', 10]]) {
    const saved = loadDraft(sections, {});
    const draft = structuredClone(saved);
    draft[id] = { managed: true, value };
    assert.throws(() => buildPayload(sections, draft, saved), /Select a supported value/);
  }
  const saved = loadDraft(sections, {});
  const draft = structuredClone(saved);
  draft.startupApp = { managed: true, value: 'bad package' };
  assert.throws(() => buildPayload(sections, draft, saved), /Select a supported value for PICO home app/);
  draft.startupApp.value = '';
  assert.equal(buildPayload(sections, draft, saved).startupApp.value, '',
    'an empty managed value restores the PICO launcher');
  const legacy = loadDraft(sections, { startupApp: { managed: false, value: 'com.legacy.home' } });
  assert.deepEqual(buildPayload(sections, legacy, legacy).startupApp,
    { managed: false, value: 'com.legacy.home' }, 'saved unmanaged package IDs remain available');
});

test('unmanaged IPD keeps its saved value and Home app handles a cleared input', () => {
  const saved = loadDraft(lbeSections, {
    ipd: { managed: true, value: 63.5 },
    startupApp: { managed: true, value: 'com.example.viewer' },
  });
  const draft = structuredClone(saved);
  draft.ipd.managed = false;
  draft.startupApp = { managed: false, value: '' };
  const payload = buildPayload(lbeSections, draft, saved);
  assert.deepEqual(payload.ipd, { managed: false, value: 63.5 });
  assert.deepEqual(payload.startupApp, { managed: false, value: '' },
    'clearing a managed Home app explicitly restores the PICO launcher');

  draft.startupApp.value = 'not a package name';
  assert.deepEqual(buildPayload(lbeSections, draft, saved).startupApp,
    { managed: false, value: 'com.example.viewer' }, 'invalid unmanaged input falls back to the saved value');
});

test('IPD enforces the 62–72 mm range and half-millimeter step', () => {
  const saved = loadDraft(lbeSections, {});
  const draft = structuredClone(saved);
  draft.ipd.managed = true;
  for (const value of [62, 62.5, 72]) {
    draft.ipd.value = value;
    assert.equal(buildPayload(lbeSections, draft, saved).ipd.value, value);
  }
  for (const value of [61.9, 72.5, 64.1, NaN]) {
    draft.ipd.value = value;
    assert.throws(() => buildPayload(lbeSections, draft, saved), /Select a supported value for IPD/);
  }
});

test('IPD renders as a slider and updates the displayed millimeters before saving', async () => {
  const latest = profile({ itemSections: lbeSections, settings: { ipd: { managed: true, value: 63 } } });
  const fixture = createHarness(({ method, url, body }) => {
    if (method === 'GET') return response(latest);
    assert.equal(url, '/api/packages/pkg/save-and-deploy');
    assert.deepEqual(body.settings.ipd, { managed: true, value: 62.5 });
    return response({ ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' });
  });
  await fixture.controller.showPackages('pkg');
  assert.match(fixture.packagePanel.innerHTML,
    /type="range" min="62" max="72" step="0.5" data-setting="ipd" value="63"><output>63.0 mm<\/output>/);
  const target = {
    dataset: { setting: 'ipd' }, type: 'range', value: '62.5', nextElementSibling: {},
    matches: () => false,
    setAttribute: (name, value) => assert.deepEqual([name, value], ['aria-valuetext', '62.5 mm']),
  };
  fixture.packagePanel.handlers.get('input')({ target });
  assert.equal(target.nextElementSibling.value, '62.5 mm');
  await fixture.editClick('deploy');
  assert.equal(fixture.requests.at(-1).url, '/api/packages/pkg/save-and-deploy');
});

test('LBE mode alone manages its map and retains the selected ZIP while Off or unmanaged', () => {
  const saved = loadDraft(lbeSections, {
    securityZone: { managed: true, value: true },
    lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference },
  });
  const draft = structuredClone(saved);
  draft.lbeMode = { managed: true, value: false };
  assert.deepEqual(buildPayload(lbeSections, draft, saved).lbeMap,
    { managed: false, value: mapReference }, 'turning LBE off retains the ZIP but stops managing it');
  draft.lbeMode.managed = false;
  assert.deepEqual(buildPayload(lbeSections, draft, saved).lbeMap,
    { managed: false, value: mapReference }, 'unmanaged LBE mode retains the ZIP without sending it');

  draft.lbeMode = { managed: true, value: true };
  assert.deepEqual(buildPayload(lbeSections, draft, saved).lbeMap, { managed: true, value: mapReference },
    'managed On sends the selected ZIP');

  draft.lbeMap.value = null;
  assert.throws(() => buildPayload(lbeSections, draft, saved), /Select a map ZIP/,
    'managed On cannot be deployed without a ZIP');
  for (const invalid of [
    { ...mapReference, sha256: mapReference.sha256.toUpperCase() },
    { ...mapReference, name: 'Venue.zip', extra: true },
    { ...mapReference, size: 0 },
  ]) {
    draft.lbeMap = { managed: true, value: invalid };
    assert.throws(() => buildPayload(lbeSections, draft, saved), /Select a map ZIP/);
  }
});

test('managed temporary play boundary requires LBE On and its managed uploaded map', () => {
  const saved = loadDraft(boundarySections, {
    securityZone: { managed: true, value: true },
    lbeMode: { managed: true, value: true },
    lbeMap: { managed: true, value: mapReference },
    temporaryPlayBoundary: { managed: true, value: false },
  });
  const draft = structuredClone(saved);
  const payload = buildPayload(boundarySections, draft, saved);
  assert.deepEqual(payload.temporaryPlayBoundary, { managed: true, value: false });
  assert.deepEqual(payload.lbeMap, { managed: true, value: mapReference });
  assert.equal(Object.hasOwn(payload, 'allowResetBoundary'), false);

  draft.lbeMode.value = false;
  assert.throws(() => buildPayload(boundarySections, draft, saved), /Temporary play boundary requires managed LBE mode On/);
  draft.lbeMode.value = true;
  draft.lbeMap.value = null;
  assert.throws(() => buildPayload(boundarySections, draft, saved), /Select a map ZIP/);

  const unmanaged = loadDraft(boundarySections, {
    lbeMode: { managed: false, value: false },
    lbeMap: { managed: false, value: mapReference },
    temporaryPlayBoundary: { managed: false, value: true },
  });
  assert.deepEqual(buildPayload(boundarySections, unmanaged, unmanaged).temporaryPlayBoundary,
    { managed: false, value: true }, 'unmanaged legacy values are retained without being sent');
});

test('package editor explains boundary prerequisites and restart behavior for managed Off', async () => {
  let latest = profile({ itemSections: boundarySections, settings: {
    securityZone: { managed: true, value: true },
    lbeMode: { managed: true, value: true },
    lbeMap: { managed: true, value: mapReference },
    temporaryPlayBoundary: { managed: true, value: false },
  } });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages' && method === 'GET') return response({ packages: [pkg], sections: boundarySections });
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/packages/pkg/save-and-deploy') {
      assert.deepEqual(body.settings.temporaryPlayBoundary, { managed: true, value: false });
      latest = { ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  assert.match(fixture.packagePanel.innerHTML,
    /Temporary play boundary[\s\S]*Requires LBE mode On and a managed, uploaded map ZIP/);
  assert.match(fixture.packagePanel.innerHTML,
    /headset restarts once only if this value changes[\s\S]*PICO verifies the value afterward/);

  await fixture.editClick('deploy');
  assert.match(fixture.confirmations[0], /Temporary play boundary requires LBE mode On and a managed, uploaded map ZIP/);
  assert.match(fixture.confirmations[0], /restarts once only if the value changes; if it already matches, no restart is needed/);
  assert.match(fixture.confirmations[0], /verifies the value after restart/);
  assert.equal(fixture.confirmations.length, 1, 'the existing Save & deploy confirmation carries the warning');
});

test('temporary boundary controls unlock with prerequisites and can still be released if they become invalid', async () => {
  const latest = profile({ itemSections: boundarySections, settings: {
    securityZone: { managed: true, value: true },
    lbeMode: { managed: true, value: true },
    lbeMap: { managed: true, value: null },
    temporaryPlayBoundary: { managed: false, value: false },
  } });
  const fixture = createHarness(({ method, url }) => {
    if (url === '/api/packages' && method === 'GET') return response({ packages: [pkg], sections: boundarySections });
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/lbe-maps' && method === 'GET') return response({ maps: [mapReference] });
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  assert.equal(fixture.boundaryManageControl.disabled, true,
    'Manage stays disabled until managed LBE On has a selected map');
  assert.equal(fixture.boundaryFieldset.disabled, true);
  assert.ok(fixture.boundaryRadios.every(radio => radio.disabled), 'value radios start disabled');
  assert.match(fixture.packagePanel.innerHTML,
    /<fieldset class="settings-value" aria-label="Temporary play boundary"[^>]*disabled>/);

  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  fixture.changeMap(mapReference.sha256);
  assert.equal(fixture.boundaryManageControl.disabled, false,
    'selecting an uploaded map immediately enables the new Manage checkbox');
  assert.equal(fixture.boundaryFieldset.disabled, true, 'unmanaged values remain disabled');
  assert.ok(fixture.boundaryRadios.every(radio => radio.disabled));

  fixture.edit({ dataset: { manage: 'temporaryPlayBoundary' }, checked: true, type: 'checkbox' });
  assert.equal(fixture.boundaryFieldset.disabled, false);
  assert.ok(fixture.boundaryRadios.every(radio => !radio.disabled), 'values enable after Manage is checked');

  fixture.edit({ dataset: { setting: 'lbeMode' }, value: 'false', type: 'radio' });
  assert.equal(fixture.boundaryManageControl.disabled, false,
    'an existing managed setting can still be unchecked after its prerequisites are lost');
  assert.equal(fixture.boundaryFieldset.disabled, true);
  assert.ok(fixture.boundaryRadios.every(radio => radio.disabled));
  assert.equal(fixture.editorButtons.deploy.disabled, true, 'invalid managed settings remain undeployable');

  fixture.edit({ dataset: { manage: 'temporaryPlayBoundary' }, checked: false, type: 'checkbox' });
  assert.equal(fixture.boundaryManageControl.disabled, true,
    'after release, new management stays disabled until the prerequisites are restored');
});

test('device result explains that IPD and active map cannot be read back', () => {
  const deployment = { package_id: 'pkg', revision: 'r1', keys: ['ipd', 'lbeMap'] };
  const device = { status: 'online', configuration_supported: true, configuration_state: {
    package_id: 'pkg', revision: 'r1', status: 'complete', results: {
      ipd: { status: 'applied', reason: 'ACCEPTED_UNVERIFIED' },
      lbeMap: { status: 'applied', reason: 'MAP_ACTIVE_UNVERIFIED' },
    },
  } };
  const [state, heading, detail] = deviceOutcome(device, 'pkg', deployment);
  assert.equal(state, 'success');
  assert.equal(heading, 'Accepted');
  assert.match(detail, /accepted the IPD setting, which cannot be read back/);
  assert.match(detail, /Map import succeeded, but the active map cannot be confirmed/);
  assert.equal(deviceOutcome(device, 'pkg', { ...deployment, keys: ['ipd'] })[1], 'Accepted');
  const modeFailure = deviceOutcome({
    ...online,
    configuration_state: { ...device.configuration_state, results: {
      lbeMode: { status: 'failed', reason: 'WRITE_FAILED' },
      lbeMap: { status: 'failed', reason: 'MAP_MODE_NOT_APPLIED' },
    } },
  }, 'pkg', { ...deployment, keys: ['lbeMode', 'lbeMap'] });
  assert.match(modeFailure[2], /accepted the map import, but did not apply the requested LBE mode/);
});

test('the detailed result label matches the accepted status for IPD', async () => {
  const deployment = { ...d1, keys: ['ipd'] };
  const device = { ...online, configuration_state: {
    ...deployment, status: 'complete',
    results: { ipd: { status: 'applied', value: 64, reason: 'ACCEPTED_UNVERIFIED' } },
  } };
  const fixture = createHarness(() => response(profile({ itemSections: lbeSections })), { devices: [device] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.groupControls['[data-settings-results]'].innerHTML,
    /aria-label="Accepted">✓<\/span>\s*<span>IPD<\/span>/);
});

test('verified LBE maps count as verified while legacy applied reports remain accepted but unverified', async () => {
  const deployment = { ...d1, keys: ['lbeMode', 'lbeMap', 'brightness'] };
  const verified = { ...deployment, status: 'complete', results: {
    lbeMode: { status: 'applied', value: true },
    lbeMap: { status: 'applied', value: mapReference, reason: 'MAP_ACTIVE_VERIFIED' },
    brightness: { status: 'failed', reason: 'WRITE_FAILED' },
  } };
  const partial = deviceOutcome({ ...online, configuration_state: verified }, 'pkg', deployment);
  assert.equal(partial[0], 'failed');
  assert.match(partial[2], /^2 of 3 managed settings were read back and verified\./);
  assert.match(partial[2], /PICO confirmed that the selected map is active/);

  const verifiedDeployment = { ...deployment, keys: ['lbeMode', 'lbeMap'] };
  const verifiedReport = { ...verified, ...verifiedDeployment, results: {
    lbeMode: { status: 'applied', value: true },
    lbeMap: { status: 'applied', value: mapReference, reason: 'MAP_ACTIVE_VERIFIED' },
  } };
  const verifiedDevice = { ...online, configuration_state: verifiedReport };
  const verifiedFixture = createHarness(() => response(profile({ itemSections: lbeSections })), {
    devices: [verifiedDevice],
  });
  verifiedFixture.broadcast({
    assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': verifiedDeployment },
  });
  verifiedFixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  assert.match(verifiedFixture.groupControls['[data-settings-results]'].innerHTML,
    /aria-label="Verified">✓<\/span>\s*<span>LBE map<\/span>[\s\S]*PICO confirmed that the selected map is active/);

  const legacyDeployment = { ...deployment, keys: ['lbeMode', 'lbeMap'] };
  for (const reason of ['MAP_ACTIVE_UNVERIFIED', undefined]) {
    const mapResult = { status: 'applied', value: mapReference };
    if (reason) mapResult.reason = reason;
    const report = { ...legacyDeployment, status: 'complete', results: {
      lbeMode: { status: 'applied', value: true }, lbeMap: mapResult,
    } };
    const accepted = deviceOutcome({ ...online, configuration_state: report }, 'pkg', legacyDeployment);
    assert.equal(accepted[0], 'success');
    assert.match(accepted[2], /active map cannot be confirmed|active map was not reported/);
    assert.doesNotMatch(accepted[2], /All managed settings were verified/);

    const device = { ...online, configuration_state: report };
    const fixture = createHarness(() => response(profile({ itemSections: lbeSections })), { devices: [device] });
    fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': legacyDeployment } });
    fixture.controller.renderGroup('The Lab');
    await new Promise(resolve => setImmediate(resolve));
    const legacyExplanation = reason === 'MAP_ACTIVE_UNVERIFIED'
      ? 'Map import succeeded, but the active map cannot be confirmed.'
      : 'PICO accepted the import without reporting which map is active.';
    assert.match(fixture.groupControls['[data-settings-results]'].innerHTML,
      new RegExp(`aria-label="Accepted">✓<\\/span>\\s*<span>LBE map<\\/span>[\\s\\S]*${legacyExplanation}`));
  }
});

test('LBE map mismatch and unavailable verification remain failed and explain different causes', async () => {
  const deployment = { ...d1, keys: ['lbeMode', 'lbeMap'] };
  for (const [reason, explanation] of [
    ['MAP_ACTIVE_MISMATCH', 'PICO reports a different active map than the selected ZIP'],
    ['MAP_VERIFICATION_UNAVAILABLE', 'PICO could not query which map is active'],
  ]) {
    const report = { ...deployment, status: 'complete', results: {
      lbeMode: { status: 'failed', value: true, reason },
      lbeMap: { status: 'failed', value: mapReference, reason },
    } };
    const device = { ...online, configuration_state: report };
    const outcome = deviceOutcome(device, 'pkg', deployment);
    assert.equal(outcome[0], 'failed');
    assert.equal(outcome[1], 'Apply failed');
    assert.match(outcome[2], /^0 of 2 managed settings were read back and verified\./);
    assert.match(outcome[2], new RegExp(explanation));

    const fixture = createHarness(() => response(profile({ itemSections: lbeSections })), { devices: [device] });
    fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
    fixture.controller.renderGroup('The Lab');
    await new Promise(resolve => setImmediate(resolve));
    const results = fixture.groupControls['[data-settings-results]'].innerHTML;
    assert.match(results, /aria-label="Failed">×<\/span>\s*<span>LBE mode<\/span>[\s\S]*>On · /);
    assert.match(results, new RegExp(explanation));
    assert.match(results, /Venue\.zip/);
  }
});

test('a timeout turning LBE off reports a mode timeout in the summary and the device result', async () => {
  const deployment = { ...d1, keys: ['lbeMode'] };
  const report = { ...deployment, status: 'complete', results: {
    lbeMode: { status: 'failed', reason: 'CALLBACK_TIMEOUT' },
  } };
  const device = { ...online, configuration_state: report };
  const fixture = createHarness(() => response(profile({ itemSections: lbeSections })), { devices: [device] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  for (const text of [deviceOutcome(device, 'pkg', deployment)[2],
    fixture.groupControls['[data-settings-results]'].innerHTML]) {
    assert.match(text, /PICO did not confirm the LBE mode in time/);
    assert.doesNotMatch(text, /import/i);
  }
});

test('mixed successful and partial summaries distinguish accepted settings from verified settings', () => {
  const deployment = { package_id: 'pkg', revision: 'r1', keys: ['startupApp', 'brightness', 'ipd', 'lbeMap'] };
  const report = { package_id: 'pkg', revision: 'r1', status: 'complete', results: {
    startupApp: { status: 'applied', value: 'com.example.viewer' },
    brightness: { status: 'applied', value: 60 },
    ipd: { status: 'applied', reason: 'ACCEPTED_UNVERIFIED' },
    lbeMap: { status: 'applied', reason: 'MAP_ACTIVE_UNVERIFIED' },
  } };
  const success = deviceOutcome({ ...online, configuration_state: report }, 'pkg', deployment);
  assert.match(success[2], /Home app setting was accepted and takes effect after reboot/);
  assert.match(success[2], /IPD setting, which cannot be read back/);
  assert.match(success[2], /active map cannot be confirmed/);
  assert.match(success[2], /Other managed settings were verified/);
  assert.doesNotMatch(success[2], /All managed settings were verified/);

  report.results.lbeMap = { status: 'failed', reason: 'IMPORT_FAILED' };
  const partial = deviceOutcome({ ...online, configuration_state: report }, 'pkg', deployment);
  assert.equal(partial[1], 'Partially applied');
  assert.match(partial[2], /^1 of 4 managed settings were read back and verified\./);
  assert.match(partial[2], /Home app setting was accepted and takes effect after reboot/);
  assert.match(partial[2], /IPD setting, which cannot be read back/);
  assert.doesNotMatch(partial[2], /3 of 4 managed settings verified/);

  delete report.results.ipd.reason;
  assert.equal(deviceOutcome({ ...online, configuration_state: report }, 'pkg', deployment)[2], partial[2]);
});

test('PICO home app saves the Android package name entered in Basic settings', async () => {
  const latest = profile({ settings: {} });
  const fixture = createHarness(({ method, url, body }) => {
    if (method === 'GET') return response(latest);
    assert.equal(url, '/api/packages/pkg/save-and-deploy');
    assert.deepEqual(body.settings.startupApp, { managed: true, value: 'com.example.viewer' });
    return response({ ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' });
  });
  await fixture.controller.showPackages('pkg');
  assert.match(fixture.packagePanel.innerHTML,
    /<label class="settings-field-label">Android package name<input[^>]*type="text"[^>]*data-setting="startupApp" value="" placeholder="com\.example\.app"/);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /type="file"/);
  fixture.edit({ dataset: { manage: 'startupApp' }, checked: true, type: 'checkbox' });
  fixture.edit({ dataset: { setting: 'startupApp' }, type: 'text', value: 'com.example.viewer' });
  await fixture.editClick('deploy');
  assert.equal(fixture.requests.at(-1).url, '/api/packages/pkg/save-and-deploy');
});

test('managed Wi-Fi shows saved passwords in plaintext and keeps them with reordered candidates', async () => {
  let latest = profile({ settings: { wifi: { managed: true, value: {
    auto_return: false,
    networks: [
      { ssid: 'Studio', security: 'WPA2_WPA3', hidden: false, password: 'stored-secret' },
      { ssid: 'Backup', security: 'WPA2_WPA3', hidden: false, password: 'backup-stored' },
    ],
  } } } });
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    latest = profile({ settings: body.settings,
      editRevision: 'edit2', publishedRevision: 'r1' });
    return response(latest);
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  const [studioPassword, backupPassword] = fixture.passwordInputs();
  assert.match(fixture.packagePanel.innerHTML, /type="text"[^>]*data-field="password"/);
  assert.deepEqual([studioPassword.value, backupPassword.value], ['stored-secret', 'backup-stored']);
  assert.match(fixture.packagePanel.innerHTML, /1–63 ASCII characters/);
  assert.match(fixture.packagePanel.innerHTML, /1–7 require WPA3/);
  assert.match(fixture.packagePanel.innerHTML, /aria-label="Move Wi-Fi 1 down"[^>]*><svg/);
  assert.match(fixture.packagePanel.innerHTML, /aria-label="Remove Wi-Fi 1 from package"[^>]*><svg/);

  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'ssid' }, type: 'text', value: 'Renamed' });
  assert.equal(studioPassword.value, '');
  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'ssid' }, type: 'text', value: 'Studio' });
  assert.equal(studioPassword.value, 'stored-secret');
  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'security' }, type: 'select-one', value: 'OPEN' });
  assert.equal(studioPassword.value, '');
  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'security' }, type: 'select-one', value: 'WPA2_WPA3' });
  assert.equal(studioPassword.value, 'stored-secret');

  fixture.edit({ dataset: { setting: 'wifi', network: '1', field: 'password' }, type: 'text', value: 'backup-secret' });
  fixture.policyClick({ policyAction: 'move-network', setting: 'wifi', network: '0', direction: 'down' });
  await fixture.editClick('reload');
  assert.deepEqual(fixture.passwordInputs().map(input => input.value), ['backup-secret', 'stored-secret']);
  await fixture.editClick('deploy');

  const posted = fixture.requests.at(-1).body.settings;
  assert.deepEqual(posted.wifi.value.networks.map(({ ssid, password }) => [ssid, password]), [
    ['Backup', 'backup-secret'], ['Studio', 'stored-secret'],
  ]);
  assert.equal(posted.wifi.value.auto_return, false);
  assert.equal(Object.hasOwn(posted, 'wifiPriority'), false);
  assert.deepEqual(latest.settings.wifi.value.networks.map(({ ssid, password }) => [ssid, password]), [
    ['Backup', 'backup-secret'], ['Studio', 'stored-secret'],
  ]);
  assert.deepEqual(fixture.passwordInputs().map(input => input.value), ['backup-secret', 'stored-secret']);
});

test('Wi-Fi accepts short WPA3-only ASCII passwords and rejects invalid values', () => {
  const saved = loadDraft(sections, { wifi: { managed: true, value: {
    auto_return: false,
    networks: [{ ssid: 'Short', security: 'WPA2_WPA3', hidden: false, password: '' }],
  } } });
  const draft = structuredClone(saved);
  draft.wifi.value.networks[0].password = '1234567';
  assert.deepEqual(buildPayload(sections, draft, saved).wifi.value.networks, [{
    ssid: 'Short', security: 'WPA2_WPA3', hidden: false, password: '1234567',
  }]);

  draft.wifi.value.networks[0].password = 'éclair';
  assert.throws(() => buildPayload(sections, draft, saved), /1 to 63 ASCII characters/);
  draft.wifi.value.networks[0].password = 'a'.repeat(64);
  assert.throws(() => buildPayload(sections, draft, saved), /1 to 63 ASCII characters/);
  draft.wifi.value.networks[0].password = '';
  assert.throws(() => buildPayload(sections, draft, saved), /Enter a 1 to 63 character ASCII password/);

  const savedPassword = loadDraft(sections, { wifi: { managed: true, value: {
    auto_return: false,
    networks: [{ ssid: 'Saved', security: 'WPA2_WPA3', hidden: false, password: 'saved-secret' }],
  } } });
  const omittedPassword = structuredClone(savedPassword);
  omittedPassword.wifi.value.networks[0].password = '';
  assert.throws(() => buildPayload(sections, omittedPassword, savedPassword),
    /Enter a 1 to 63 character ASCII password/, 'an empty draft never inherits a saved password');
});

test('unmanaging Wi-Fi discards an incomplete draft row and retains saved metadata and credentials', () => {
  const saved = loadDraft(sections, { wifi: { managed: true, value: {
    prioritize_networks: false,
    auto_return: false,
    networks: [{ ssid: '日本語', security: 'WPA2_WPA3', hidden: false, password: 'saved-secret' }],
  } } });
  const draft = structuredClone(saved);
  draft.wifi.value.networks.push({ ssid: '', security: 'OPEN', hidden: false, password: '' });
  draft.wifi.managed = false;

  const payload = buildPayload(sections, draft, saved).wifi;
  assert.deepEqual(payload, { managed: false, value: {
    networks: [{ ssid: '日本語', security: 'WPA2_WPA3', hidden: false, password: 'saved-secret' }],
    auto_return: false, prioritize_networks: false,
  } });
  assert.equal(payload.value.networks[0].password, 'saved-secret');
});

test('Wi-Fi edits stop counting as dirty after unmanaging an already unmanaged setting', async () => {
  const settings = { wifi: { managed: false, value: {
    auto_return: false,
    prioritize_networks: true,
    networks: [{ ssid: 'Office', security: 'OPEN', hidden: false }],
  } } };
  let latest = profile({ settings });
  let submitted;
  const fixture = createHarness(({ url, method, body }) => {
    if (url === '/api/packages') return response({ packages: [latest] });
    if (method === 'GET') return response(latest);
    submitted = body;
    latest = { ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' };
    return response(latest);
  });
  fixture.broadcast({ packages: [latest] });
  await fixture.controller.showPackages('pkg');

  fixture.edit({ dataset: { manage: 'wifi' }, checked: true });
  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'ssid' }, value: 'Temporary', type: 'text' });
  fixture.edit({ dataset: { manage: 'wifi' }, checked: false });

  assert.match(fixture.packagePanel.innerHTML, /value="Office"/);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /value="Temporary"/);
  assert.equal(fixture.footerStatus.textContent, '');
  assert.equal(fixture.editorButtons.discard.disabled, true);
  assert.equal(fixture.editorButtons.deploy.disabled, false,
    'manual redeploy stays available even when there are no saved changes');
  await fixture.editClick('deploy');
  assert.equal(submitted.settings.wifi.managed, false);
  assert.equal(submitted.settings.wifi.value.networks[0].ssid, 'Office');
});

test('Wi-Fi SSIDs follow the server UTF-8 byte and character rules', () => {
  const saved = loadDraft(sections, { wifi: { managed: true, value: {
    auto_return: false,
    networks: [{ ssid: '日本語', security: 'OPEN', hidden: false }],
  } } });
  const draft = structuredClone(saved);
  assert.doesNotThrow(() => buildPayload(sections, draft, saved), '3 Japanese characters fit within 32 UTF-8 bytes');

  draft.wifi.value.networks[0].ssid = '界'.repeat(10) + 'ab';
  assert.doesNotThrow(() => buildPayload(sections, draft, saved), '32 UTF-8 bytes are accepted');
  draft.wifi.value.networks[0].ssid = '界'.repeat(11);
  assert.throws(() => buildPayload(sections, draft, saved), /1 to 32 UTF-8 bytes/);
  for (const ssid of ['bad"ssid', 'bad\\ssid', 'line\nfeed', '\u0085control', '\ud800']) {
    draft.wifi.value.networks[0].ssid = ssid;
    assert.throws(() => buildPayload(sections, draft, saved), /SSID/);
  }
});

test('auto-return is stored inside the Wi-Fi setting and hidden networks are rejected', async () => {
  let latest = profile({ settings: { wifi: { managed: true, value: {
    auto_return: false,
    networks: [{ ssid: 'Studio', security: 'OPEN', hidden: false }],
  } } } });
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    latest = profile({ settings: body.settings, editRevision: 'edit2', publishedRevision: 'r1' });
    return response(latest);
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  assert.match(fixture.packagePanel.innerHTML, /data-manage="wifi"/);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /wifiPriority|priorityManage|Enable Wi-Fi priority/);
  assert.match(fixture.packagePanel.innerHTML, /data-setting="wifi" data-field="auto_return"/);
  assert.match(fixture.packagePanel.innerHTML, /data-field="prioritize_networks" checked/);
  assert.match(fixture.packagePanel.innerHTML,
    /within 30 seconds, then about every minute for 5 scans, then about every 5 minutes/);
  assert.match(fixture.packagePanel.innerHTML, /retries the previous network/);
  assert.match(fixture.packagePanel.innerHTML, /Android auto-connects only to the first network/);

  fixture.edit({ dataset: { setting: 'wifi', field: 'auto_return' }, checked: true, type: 'checkbox' });
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.at(-1).body.settings.wifi.value, {
    auto_return: true,
    networks: [{ ssid: 'Studio', security: 'OPEN', hidden: false }],
  });
  assert.equal(Object.hasOwn(fixture.requests.at(-1).body.settings, 'wifiPriority'), false);

  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'hidden' }, checked: true, type: 'checkbox' });
  assert.equal(fixture.wifiHiddenWarning.hidden, false);
  const requestCount = fixture.requests.length;
  await fixture.editClick('deploy');
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent,
    /Automatic return is not supported with hidden Wi-Fi networks/);
  assert.equal(fixture.requests.length, requestCount);

  const hiddenSaved = loadDraft(sections, { wifi: { managed: true, value: {
    auto_return: false,
    networks: [{ ssid: 'Hidden', security: 'OPEN', hidden: true }],
  } } });
  const hiddenDraft = structuredClone(hiddenSaved);
  hiddenDraft.wifi.value.auto_return = true;
  assert.throws(() => buildPayload(sections, hiddenDraft, hiddenSaved), /not supported with hidden Wi-Fi networks/);
  hiddenDraft.wifi.value.auto_return = false;
  assert.doesNotThrow(() => buildPayload(sections, hiddenDraft, hiddenSaved));
});

test('Wi-Fi Android selection disables ordering and auto-return, and saves explicit false', async () => {
  let latest = profile({ settings: { wifi: { managed: true, value: {
    prioritize_networks: true,
    auto_return: true,
    networks: [
      { ssid: 'Studio', security: 'OPEN', hidden: false },
      { ssid: 'Backup', security: 'OPEN', hidden: false },
    ],
  } } } });
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    latest = profile({ settings: body.settings, editRevision: 'edit2', publishedRevision: 'r1' });
    return response(latest);
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  assert.match(fixture.packagePanel.innerHTML, /Android auto-connects only to the first network/);
  assert.match(fixture.packagePanel.innerHTML, /data-policy-action="move-network"/);
  assert.match(fixture.packagePanel.innerHTML, /data-field="auto_return" checked/);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /wifi-network-head-compact/);

  fixture.edit({ dataset: { setting: 'wifi', field: 'prioritize_networks' }, checked: false, type: 'checkbox' });
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /data-policy-action="move-network"/);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /data-field="auto_return"/);
  assert.match(fixture.packagePanel.innerHTML,
    /class="wifi-network-head wifi-network-head-compact">\s*<label>SSID<input[^>]*><\/label>\s*<div class="wifi-network-actions">\s*<button[^>]*data-policy-action="remove-network"/);
  assert.match(fixture.packagePanel.innerHTML, /Android chooses the network/);
  assert.match(fixture.packagePanel.innerHTML, /Auto-connect is on for listed SSID and security matches and off for other saved networks/);
  await fixture.editClick('deploy');

  assert.deepEqual(fixture.requests.at(-1).body.settings.wifi.value, {
    networks: [
      { ssid: 'Studio', security: 'OPEN', hidden: false },
      { ssid: 'Backup', security: 'OPEN', hidden: false },
    ],
    auto_return: false,
    prioritize_networks: false,
  });
  const saved = loadDraft(sections, { wifi: { managed: true, value: {
    prioritize_networks: false, auto_return: false,
    networks: [{ ssid: 'Studio', security: 'OPEN', hidden: false }],
  } } });
  assert.equal(saved.wifi.value.prioritize_networks, false);
  assert.deepEqual(buildPayload(sections, saved, saved).wifi.value, {
    networks: [{ ssid: 'Studio', security: 'OPEN', hidden: false }],
    auto_return: false, prioritize_networks: false,
  });
  saved.wifi.value.auto_return = true;
  assert.throws(() => buildPayload(sections, saved, saved), /Turn off automatic return/);
});

test('managed Wi-Fi allows at most four candidates in the editor and payload', async () => {
  const networks = Array.from({ length: 3 }, (_, index) => ({
    ssid: `Network-${index + 1}`, security: 'OPEN', hidden: false,
  }));
  let latest = profile({ settings: { wifi: { managed: true, value: { auto_return: false, networks } } } });
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    latest = profile({ settings: body.settings, editRevision: 'edit2', publishedRevision: 'r1' });
    return response(latest);
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  assert.equal(fixture.addNetworkButton.disabled, false);
  fixture.policyClick({ policyAction: 'add-network', setting: 'wifi' });
  assert.equal((fixture.packagePanel.innerHTML.match(/class="wifi-network"/g) || []).length, 4);
  assert.equal(fixture.addNetworkButton.disabled, true);
  fixture.policyClick({ policyAction: 'add-network', setting: 'wifi' });
  assert.equal((fixture.packagePanel.innerHTML.match(/class="wifi-network"/g) || []).length, 4);
  fixture.edit({ dataset: { setting: 'wifi', network: '3', field: 'ssid' }, value: 'Network-4', type: 'text' });
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.at(-1).body.settings.wifi.value.networks.map(network => network.ssid),
    ['Network-1', 'Network-2', 'Network-3', 'Network-4']);

  const saved = loadDraft(sections, { wifi: { managed: true, value: { auto_return: false, networks } } });
  const overflow = structuredClone(saved);
  overflow.wifi.value.networks.push(
    { ssid: 'Network-4', security: 'OPEN', hidden: false, password: '' },
    { ssid: 'Network-5', security: 'OPEN', hidden: false, password: '' },
  );
  assert.throws(() => buildPayload(sections, overflow, saved), /Wi-Fi supports up to 4 networks/);
});

test('a new package gets its first Wi-Fi network after Manage and reopens with deploy available', async () => {
  let latest = profile({ settings: {} });
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    latest = profile({ settings: body.settings, editRevision: 'edit2', publishedRevision: 'r1' });
    return response(latest);
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  assert.equal(fixture.addNetworkButton.disabled, true);

  fixture.edit({ dataset: { manage: 'wifi' }, checked: true });
  assert.equal(fixture.valueField.disabled, false);
  assert.equal(fixture.addNetworkButton.disabled, false);

  fixture.policyClick({ policyAction: 'add-network', setting: 'wifi' });
  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'ssid' }, value: 'Studio', type: 'text' });
  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'security' }, value: 'WPA2_WPA3', type: 'select-one' });
  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'password' }, value: 'studio-pass', type: 'text' });
  // Rendering a second row must restore the typed password into the first row's new input.
  fixture.policyClick({ policyAction: 'add-network', setting: 'wifi' });
  assert.deepEqual(fixture.passwordInputs().map(input => input.value), ['studio-pass', '']);
  fixture.policyClick({ policyAction: 'remove-network', setting: 'wifi', network: '1' });
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.at(-1).body.settings.wifi, { managed: true, value: {
    auto_return: false, networks: [{ ssid: 'Studio', security: 'WPA2_WPA3', hidden: false, password: 'studio-pass' }],
  } });

  await fixture.controller.showPackages('pkg');
  assert.deepEqual(fixture.passwordInputs().map(input => input.value), ['studio-pass']);
  assert.equal(fixture.editorButtons.deploy.disabled, false);
  assert.match(fixture.packagePanel.innerHTML, /type="text"[^>]*data-field="password"/);
});

const pkg = { package_id: 'pkg', name: 'Studio', edit_revision: 'edit1', published_revision: 'r0' };
const pkg2 = { package_id: 'pkg2', name: 'Night studio', edit_revision: 'edit1', published_revision: null };
const d1 = { package_id: 'pkg', revision: 'r1', keys: ['brightness'] };

function groupSnapshot(revision, { packages = [pkg, pkg2], assignments = {}, deployments = {}, groups = { 'The Lab': ['headset'] },
  server_instance_id = 'server-a', configuration_available = true } = {}) {
  return { type: 'GROUP_LIST', revision, packages, assignments, deployments, groups,
    registry_writable: true, configuration_available, server_instance_id };
}
const online = { device_id: 'headset', label: 'DEV-003', status: 'online', configuration_supported: true };
const applied = { ...d1, status: 'complete', results: { brightness: { status: 'applied', value: 60 } } };
const failed = { ...applied, results: { brightness: { status: 'failed', reason: 'WRITE_FAILED' } } };
const unsupported = { ...applied, results: { brightness: { status: 'unsupported' } } };

test('device status uses deployment keys and requires both IDs for current results and Retry', () => {
  const device = (report, overrides) => ({ ...online, configuration_state: report, ...overrides });
  const status = (report, deployment = d1, overrides) => deviceOutcome(device(report, overrides), pkg.package_id, deployment)[1];
  assert.equal(status(applied), 'Applied');
  assert.equal(status(applied, { ...d1, keys: ['brightness', 'wifi'] }), 'Partially applied');
  assert.equal(status(applied, d1, { status: 'offline' }), 'Applied · Offline');
  assert.equal(status(applied, d1, { configuration_supported: false }), 'Client update needed');
  assert.equal(status({ ...applied, package_id: 'other' }), 'Pending');
  assert.equal(status({ ...applied, revision: 'old' }, d1, { status: 'offline' }), 'Pending · Offline');
  assert.equal(status({ ...applied, status: 'interrupted' }), 'Interrupted');
  assert.equal(status({ ...applied, status: 'applying' }), 'Applying');
  assert.equal(status(applied, null), 'Waiting for deployment');
  assert.equal(status(unsupported), 'Unsupported');
  assert.equal(deviceOutcome(online, null, null)[1], 'No managed settings');
  for (const report of [failed, unsupported, { ...applied, status: 'interrupted' }]) {
    assert.equal(retryEligible(device(report), d1), true);
    assert.equal(retryEligible(device({ ...report, package_id: 'other' }), d1), false);
    assert.equal(retryEligible(device({ ...report, revision: 'old' }), d1), false);
    assert.equal(retryEligible(device(report, { status: 'offline' }), d1), false);
    assert.equal(retryEligible(device(report, { configuration_supported: false }), d1), false);
  }
  assert.equal(retryEligible(device(applied), d1), false);
  assert.equal(retryEligible(device({ ...failed, status: 'applying' }), d1), false);
});

test('temporary boundary restart wait survives offline status and failures can be retried', async () => {
  const deployment = { ...d1, keys: ['temporaryPlayBoundary'] };
  const waiting = { ...deployment, status: 'applying', results: {
    temporaryPlayBoundary: { status: 'waiting', value: true, reason: 'BOUNDARY_RESTART_PENDING' },
  } };
  const offline = { ...online, status: 'offline', configuration_state: waiting };
  const waitOutcome = deviceOutcome(offline, 'pkg', deployment);
  assert.equal(waitOutcome[0], 'pending');
  assert.equal(waitOutcome[1], 'Waiting for headset restart · Offline');
  assert.match(waitOutcome[2], /restarting to apply.*then will verify the setting/);
  assert.equal(retryEligible(offline, deployment), false);

  const failedReport = { ...deployment, status: 'complete', results: {
    temporaryPlayBoundary: { status: 'failed', value: true, reason: 'BOUNDARY_READBACK_MISMATCH' },
  } };
  const failedDevice = { ...online, configuration_state: failedReport };
  const failedOutcome = deviceOutcome(failedDevice, 'pkg', deployment);
  assert.equal(failedOutcome[0], 'failed');
  assert.match(failedOutcome[2], /did not match after restart/);
  assert.equal(retryEligible(failedDevice, deployment), true);

  const unsupported = { ...deployment, status: 'complete', results: {
    temporaryPlayBoundary: { status: 'unsupported' },
  } };
  const unsupportedOutcome = deviceOutcome({ ...online, configuration_state: unsupported }, 'pkg', deployment);
  assert.equal(unsupportedOutcome[0], 'unavailable');
  assert.equal(unsupportedOutcome[1], 'Unsupported');
  assert.match(unsupportedOutcome[2], /does not support temporary play boundary/);

  const missing = { ...deployment, status: 'complete', results: {} };
  const missingOutcome = deviceOutcome({ ...online, configuration_state: missing }, 'pkg', deployment);
  assert.equal(missingOutcome[0], 'failed');
  assert.match(missingOutcome[2], /did not report this setting; it is not treated as applied/);

  const boundaryDevice = { ...online, configuration_state: failedReport };
  const fixture = createHarness(({ url }) => url === '/api/packages'
    ? response({ packages: [pkg], sections: boundarySections }) : response({}), {
    devices: [boundaryDevice],
  });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  const results = fixture.groupControls['[data-settings-results]'].innerHTML;
  assert.match(results, /Temporary play boundary/);
  assert.match(results, /did not match after restart/);
  assert.match(results, /data-group-action="retry"/);

  boundaryDevice.status = 'offline';
  boundaryDevice.configuration_state = waiting;
  fixture.controller.renderGroup('The Lab');
  assert.match(fixture.groupControls['[data-settings-results]'].innerHTML,
    /Waiting for headset restart · Offline/);
  assert.match(fixture.groupControls['[data-settings-results]'].innerHTML,
    /class="waiting"[\s\S]*restarting to apply the temporary play boundary/);
  assert.doesNotMatch(fixture.groupControls['[data-settings-results]'].innerHTML, /data-group-action="retry"/);

  boundaryDevice.status = 'online';
  boundaryDevice.configuration_state = unsupported;
  fixture.controller.renderGroup('The Lab');
  assert.match(fixture.groupControls['[data-settings-results]'].innerHTML,
    /Unsupported[\s\S]*does not support temporary play boundary/);
  assert.match(fixture.groupControls['[data-settings-results]'].innerHTML, /data-group-action="retry"/);
});

test('a missing PICO home app shows Waiting without Retry and later shows Accepted', async () => {
  const deployment = { ...d1, keys: ['startupApp'] };
  const app = 'com.example.viewer';
  const startupApp = { status: 'waiting', value: app, reason: 'APP_NOT_INSTALLED' };
  const report = { ...deployment, status: 'complete', results: { startupApp } };
  const devices = [{ ...online, configuration_state: report }];
  const fixture = createHarness(() => response(profile()), { devices });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));

  const results = fixture.groupControls['[data-settings-results]'];
  assert.match(results.innerHTML, /settings-device-result pending/);
  assert.match(results.innerHTML, /class="waiting"[\s\S]*Waiting · App not found on the headset \(com\.example\.viewer\)/);
  assert.doesNotMatch(results.innerHTML, /data-group-action="retry"|unverified/);
  assert.equal(fixture.groupControls['[data-deployment-count]'].textContent, 'Applied 0/1');

  devices[0].configuration_state = { ...report, results: { startupApp: { status: 'applied', value: app } } };
  fixture.controller.renderGroup('The Lab');
  assert.match(results.innerHTML, /settings-device-result success/);
  assert.match(results.innerHTML, /aria-label="Accepted"[\s\S]*Takes effect after reboot/);
  assert.doesNotMatch(results.innerHTML, /App not found|data-group-action="retry"/);
  assert.equal(fixture.groupControls['[data-deployment-count]'].textContent, 'Applied 1/1');

  const mixed = { ...online, configuration_state: { ...report, results: { ...failed.results, startupApp } } };
  const mixedDeployment = { ...deployment, keys: ['brightness', 'startupApp'] };
  const mixedOutcome = deviceOutcome(mixed, pkg.package_id, mixedDeployment);
  assert.equal(mixedOutcome[0], 'failed');
  assert.match(mixedOutcome[2], /App not found on the headset \(com\.example\.viewer\)\./);
  assert.equal(retryEligible(mixed, mixedDeployment), true);
});

test('release stays pending for a device that still reports a previous deployment', () => {
  const device = { ...online, configuration_state: applied };
  assert.equal(deviceOutcome(device, null, null)[1], 'Release pending');
  assert.equal(deviceOutcome({ ...device, status: 'offline' }, null, null)[1], 'Release pending · Offline');
  assert.equal(deviceOutcome({ ...device, configuration_supported: false }, null, null)[1], 'Client update needed');
  assert.equal(deviceOutcome({ ...device, configuration_state: null }, null, null)[1], 'No managed settings');
});

test('a disabled PICO home app shows the package and offers Retry', () => {
  const deployment = { ...d1, keys: ['startupApp'] };
  const startupApp = { status: 'failed', value: 'com.example.viewer', reason: 'APP_DISABLED' };
  const report = { ...deployment, status: 'complete', results: { startupApp } };
  const device = { ...online, configuration_state: report };
  const fixture = createHarness(() => response(profile()), { devices: [device] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');

  const results = fixture.groupControls['[data-settings-results]'].innerHTML;
  assert.match(results, /aria-label="Failed"/);
  assert.match(results, /App disabled on the headset \(com\.example\.viewer\)/);
  assert.match(results, /data-group-action="retry"/);
  assert.doesNotMatch(results, /Invalid value|App not found/);
});

test('Wi-Fi deployment does not use the removed Wi-Fi priority client gate', () => {
  const wifiDeployment = { ...d1, keys: ['wifi'] };
  const wifiApplied = { ...wifiDeployment, status: 'complete', results: { wifi: { status: 'applied' } } };
  const device = { ...online, configuration_state: wifiApplied };
  assert.equal(deviceOutcome(device, pkg.package_id, wifiDeployment)[1], 'Applied');
});

test('priority and Android selection deployments use package support without a separate Wi-Fi gate', () => {
  for (const wifiMode of ['priority', 'android_selection']) {
    const deployment = { ...d1, keys: ['wifi'], wifi_mode: wifiMode };
    const report = { ...deployment, status: 'complete', results: {
      wifi: { status: 'failed', reason: 'WRITE_FAILED' },
    } };
    const device = { ...online, configuration_state: report };
    assert.equal(deviceOutcome(device, pkg.package_id, deployment)[1], 'Apply failed');
    assert.equal(retryEligible(device, deployment), true);
  }
});

test('group results fetch only public sections and retry failed reads on reopen', async () => {
  let attempts = 0;
  const fixture = createHarness(request => {
    assert.equal(request.url, '/api/packages');
    attempts++;
    return attempts < 3 ? response({}, 503) : response({ packages: [pkg], sections });
  }, { devices: [{ ...online, configuration_state: applied }] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });

  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(attempts, 1);

  for (let index = 0; index < 4; index++) fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(attempts, 1, 'repeated renders must not retry a failed request');

  fixture.controller.renderGroup(null);
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(attempts, 2, 'reopening the group permits one retry');
  for (let index = 0; index < 4; index++) fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(attempts, 2);
  fixture.controller.renderGroup(null);
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(attempts, 3);
  assert.match(fixture.groupControls['[data-settings-results]'].innerHTML, /Screen brightness/);
});

test('Wi-Fi SAVED reports verified profiles and leaves connection selection to Android', () => {
  const deployment = { ...d1, keys: ['brightness', 'wifi'], wifi_mode: 'android_selection' };
  const report = { ...deployment, status: 'complete', results: {
    brightness: { status: 'applied', value: 60 },
    wifi: { status: 'applied', reason: 'SAVED' },
  } };
  const device = { ...online, configuration_state: report };
  assert.equal(deviceOutcome(device, pkg.package_id, deployment)[1], 'Applied');
  assert.match(deviceOutcome(device, pkg.package_id, deployment)[2], /Wi-Fi profiles and auto-connect flags were read back\. Android selects the network/);

  const fixture = createHarness(() => assert.fail('rendering results should not call the API'), { devices: [device] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  const results = fixture.groupControls['[data-settings-results]'].innerHTML;
  assert.match(results, /aria-label="Applied">✓<\/span>\s*<span>wifi<\/span><span class="settings-readback-value">Saved\. Android selects the network\./);
  assert.doesNotMatch(results, /auto-return|higher-priority/);
});

test('priority Wi-Fi deployments show a live notice when switching networks', () => {
  const deployment = { ...d1, keys: ['wifi'], wifi_mode: 'priority' };
  const device = { ...online, wifi_state: { priority_monitor: 'switching' } };
  const fixture = createHarness(() => assert.fail('rendering status should not call the API'), { devices: [device] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  assert.match(fixture.groupControls['[data-settings-results]'].innerHTML, /Switching to a higher-priority Wi-Fi network/);
});

test('Wi-Fi fallback is displayed as Applied', () => {
  const deployment = { ...d1, keys: ['brightness', 'wifi'] };
  const report = { ...deployment, status: 'complete', results: {
    brightness: { status: 'applied', value: 60 },
    wifi: { status: 'applied', reason: 'FALLBACK' },
  } };
  const devices = [{ ...online, configuration_state: report }];
  const fixture = createHarness(() => assert.fail('rendering results should not call the API'), { devices });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');

  const results = fixture.groupControls['[data-settings-results]'].innerHTML;
  assert.match(results, /Applied/);
  assert.match(results, /Results at apply time/);
  assert.match(results, /aria-label="Applied">✓<\/span>\s*<span>wifi<\/span>/);
  assert.match(results, /Fallback/);
  assert.doesNotMatch(results, /rolled back|restored|reboot required/i);
  assert.equal(deviceOutcome(devices[0], 'pkg', deployment)[1], 'Applied');
});

test('device results start collapsed and reveal failed settings and verified values on card click', async () => {
  const deployment = { ...d1, keys: ['brightness', 'wifi', 'autoSleep', 'screenOff'] };
  const report = { ...deployment, status: 'complete', results: {
    brightness: { status: 'applied', value: 60 },
    wifi: { status: 'failed', reason: 'PERMISSION_DENIED' },
    autoSleep: { status: 'unsupported' },
  } };
  const devices = [{ ...online, configuration_state: report }];
  const fixture = createHarness(() => response(profile()), { devices });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));

  const results = fixture.groupControls['[data-settings-results]'];
  assert.match(results.innerHTML, /Partially applied/);
  assert.match(results.innerHTML, /aria-expanded="false" aria-controls="group-device-results-headset"/);
  assert.match(results.innerHTML, /aria-label="Results at apply time" hidden/);
  const click = fixture.groupPanel.handlers.get('click');
  const card = { dataset: { resultDevice: 'headset' } };
  click({ target: { closest: selector => selector === '[data-result-device]' ? card : null } });
  assert.match(results.innerHTML, /aria-expanded="true"/);
  assert.doesNotMatch(results.innerHTML, /aria-label="Results at apply time" hidden/);
  assert.match(results.innerHTML, /aria-label="Applied">✓<\/span>\s*<span>Screen brightness<\/span><span class="settings-readback-value">60%/);
  assert.match(results.innerHTML, /aria-label="Failed">×<\/span>\s*<span>Wi-Fi networks<\/span><span class="settings-readback-value">Permission denied/);
  assert.match(results.innerHTML, /aria-label="Unsupported">×<\/span>\s*<span>Auto sleep<\/span>/);
  assert.match(results.innerHTML, /aria-label="Not verified">×<\/span>\s*<span>Screen off delay<\/span>/);
  fixture.controller.renderGroup('The Lab');
  assert.match(results.innerHTML, /aria-expanded="true"/);
  click({ target: { closest: selector => selector === 'button, a' ? {} :
    selector === '[data-result-device]' ? card : null } });
  assert.match(results.innerHTML, /aria-expanded="true"/);
  const toggle = { dataset: { groupAction: 'toggle-result', deviceId: 'headset' } };
  click({ target: { closest: selector => selector === '[data-group-action]' ? toggle : card } });
  assert.match(results.innerHTML, /aria-expanded="false"/);
  assert.equal(deviceOutcome(devices[0], 'pkg', deployment)[1], 'Partially applied');
  assert.equal(retryEligible(devices[0], deployment), true);
});

test('failed Wi-Fi remains failed and retryable regardless of its reason', () => {
  const deployment = { ...d1, keys: ['brightness', 'wifi'] };
  const report = { ...deployment, status: 'complete', results: {
    brightness: { status: 'applied', value: 60 },
    wifi: { status: 'failed', reason: 'VERIFY_AFTER_REBOOT' },
  } };
  const device = { ...online, configuration_state: report };
  assert.equal(deviceOutcome(device, pkg.package_id, deployment)[0], 'failed');
  assert.equal(deviceOutcome(device, pkg.package_id, deployment)[1], 'Partially applied');
  assert.equal(retryEligible(device, deployment), true);

  const fixture = createHarness(() => assert.fail('rendering results should not call the API'), { devices: [device] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  const results = fixture.groupControls['[data-settings-results]'].innerHTML;
  assert.match(results, /aria-label="Failed"/);
  assert.match(results, /Verify after reboot/);
  assert.match(results, /data-group-action="retry"/);

  const retryableMixed = { ...report, results: { ...report.results,
    brightness: { status: 'failed', reason: 'WRITE_FAILED' } } };
  assert.equal(deviceOutcome({ ...device, configuration_state: retryableMixed }, pkg.package_id, deployment)[1], 'Apply failed');
  assert.equal(retryEligible({ ...device, configuration_state: retryableMixed }, deployment), true);
});

test('device results explain conflicting sleep and screen-off delays', async () => {
  for (const key of ['sleepDelay', 'screenOff']) {
    const deployment = { ...d1, keys: [key] };
    const device = { ...online, configuration_state: {
      ...deployment, status: 'complete', results: { [key]: { status: 'failed', reason: 'DELAY_CONFLICT' } },
    } };
    const fixture = createHarness(() => assert.fail('rendering results should not call the API'), { devices: [device] });
    fixture.broadcast({ assignments: { 'The Lab': pkg.package_id }, deployments: { 'The Lab': deployment } });
    fixture.controller.renderGroup('The Lab');

    const results = fixture.groupControls['[data-settings-results]'].innerHTML;
    assert.match(results, /Set Screen off delay to be no longer than Sleep delay\. Manage both settings in this package if needed\./);
  }
});

test('a boundary restart wait remains visible beside failures and stays counted as failed', () => {
  const deployment = { ...d1, keys: ['brightness', 'temporaryPlayBoundary'] };
  const report = { ...deployment, status: 'complete', results: {
    brightness: { status: 'failed', reason: 'WRITE_FAILED' },
    temporaryPlayBoundary: { status: 'waiting', value: true, reason: 'BOUNDARY_RESTART_PENDING' },
  } };
  const device = { ...online, configuration_state: report };
  const outcome = deviceOutcome(device, pkg.package_id, deployment);
  assert.equal(outcome[0], 'failed');
  assert.match(outcome[1], /Partially applied · Restart pending/);
  assert.match(outcome[2], /failed or are unsupported/);
  assert.match(outcome[2], /restarting/);
  assert.equal(retryEligible(device, deployment), true);
  assert.match(deviceOutcome({ ...device, status: 'offline' }, pkg.package_id, deployment)[1], /Offline/);
  const fixture = createHarness(() => assert.fail('rendering results should not call the API'), { devices: [device] });
  fixture.broadcast({ assignments: { 'The Lab': pkg.package_id }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  assert.equal(fixture.groupControls['[data-deployment-count]'].dataset.state, 'failed');
});

test('Retry confirms a possible temporary boundary write and skips confirmation after mismatch', async () => {
  const deployment = { ...d1, keys: ['temporaryPlayBoundary'] };
  const pendingWrite = { ...deployment, status: 'complete', results: {
    temporaryPlayBoundary: { status: 'failed', reason: 'BOUNDARY_RETRY_REQUIRED' },
  } };
  const device = { ...online, configuration_state: pendingWrite };
  const fixture = createHarness(request => {
    assert.equal(request.url, '/api/package-retry');
    return response({ accepted: true });
  }, { devices: [device], confirm: () => false });
  fixture.broadcast({ assignments: { 'The Lab': pkg.package_id }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  await fixture.groupClick('retry');
  assert.match(fixture.confirmations[0], /changes the temporary play boundary, this headset will restart once/);
  assert.equal(fixture.requests.filter(request => request.method === 'POST').length, 0,
    'canceling confirmation does not send Retry');

  device.configuration_state = { ...pendingWrite, results: {
    temporaryPlayBoundary: { status: 'failed', value: false, reason: 'BOUNDARY_READBACK_MISMATCH' },
  } };
  const approve = createHarness(request => {
    assert.equal(request.url, '/api/package-retry');
    return response({ accepted: true });
  }, { devices: [device] });
  approve.broadcast({ assignments: { 'The Lab': pkg.package_id }, deployments: { 'The Lab': deployment } });
  approve.controller.renderGroup('The Lab');
  await approve.groupClick('retry');
  assert.equal(approve.confirmations.length, 0);
  assert.equal(approve.requests.filter(request => request.method === 'POST').length, 1);

  device.configuration_state = { ...pendingWrite, results: {
    temporaryPlayBoundary: { status: 'unsupported', reason: 'UNSUPPORTED' },
  } };
  const unsupportedFixture = createHarness(request => {
    assert.equal(request.url, '/api/package-retry');
    return response({ accepted: true });
  }, { devices: [device] });
  unsupportedFixture.broadcast({ assignments: { 'The Lab': pkg.package_id }, deployments: { 'The Lab': deployment } });
  unsupportedFixture.controller.renderGroup('The Lab');
  await unsupportedFixture.groupClick('retry');
  assert.match(unsupportedFixture.confirmations[0], /changes the temporary play boundary/);
  assert.equal(unsupportedFixture.requests.filter(request => request.method === 'POST').length, 1);
});

test('Group Settings keeps only exceptional or switching live notices next to applied results', () => {
  const deployment = { ...d1, keys: ['brightness', 'wifi'] };
  const report = { ...deployment, status: 'complete', results: {
    brightness: { status: 'applied', value: 60 }, wifi: { status: 'applied' },
  } };
  const devices = [{ ...online, configuration_state: report, wifi_state: { priority_monitor: 'degraded' } }];
  const fixture = createHarness(() => assert.fail('rendering results should not call the API'), {
    groups: { 'The Lab': ['headset'] }, devices,
  });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });

  for (const [monitor, notice] of [
    ['off', null], ['monitoring', null], ['degraded', 'Wi-Fi auto-return is degraded.'],
    ['switching', 'Switching to a higher-priority Wi-Fi network.'],
    ['unsupported', 'Wi-Fi auto-return is unavailable.'],
  ]) {
    devices[0].wifi_state = { priority_monitor: monitor };
    fixture.controller.renderGroup('The Lab');
    const results = fixture.groupControls['[data-settings-results]'].innerHTML;
    assert.match(results, /Applied/);
    if (notice) assert.ok(results.includes(notice));
    else assert.doesNotMatch(results, /auto-return|higher-priority/);
    assert.equal(fixture.groupControls['[data-deployment-count]'].textContent, 'Applied 1/1');
  }

  devices[0].wifi_state = {};
  fixture.controller.renderGroup('The Lab');
  assert.doesNotMatch(fixture.groupControls['[data-settings-results]'].innerHTML, /auto-return|higher-priority/);
});

test('membership edits derive the roster from the latest snapshot and one edit map', () => {
  const edits = new Map();
  const currentGroups = { Studio: ['kept'], Gallery: ['moved'] };
  edits.set('local-add', { kind: 'add', expectedOwner: null });

  assert.deepEqual(selectedMembers(currentGroups.Studio, edits), new Set(['kept', 'local-add']));
  assert.deepEqual(buildMembershipEdit('Studio', currentGroups, edits), {
    type: 'UPDATE_GROUP_MEMBERS', name: 'Studio', add: { 'local-add': null }, remove: [],
  });
  assert.deepEqual(membershipGroups('moved', currentGroups), ['Gallery']);
});

test('membership toggles add, remove, and clear an edit when reverted', () => {
  const groups = { Studio: ['kept'], Gallery: ['headset'] };
  const edits = new Map();

  assert.equal(toggleMember('Studio', groups, edits, 'headset'), true);
  assert.deepEqual(edits.get('headset'), { kind: 'add', expectedOwner: 'Gallery' });
  assert.equal(toggleMember('Studio', groups, edits, 'headset'), false);
  assert.equal(edits.has('headset'), false);

  assert.equal(toggleMember('Studio', groups, edits, 'kept'), false);
  assert.deepEqual(edits.get('kept'), { kind: 'remove' });
  assert.equal(toggleMember('Studio', groups, edits, 'kept'), true);
  assert.equal(edits.has('kept'), false);
});

test('a broadcast follows untouched moves while preserving staged additions and removals', () => {
  const edits = new Map([
    ['remove', { kind: 'remove' }],
    ['local-add', { kind: 'add', expectedOwner: null }],
  ]);
  const currentGroups = { Studio: ['remove', 'kept'], Gallery: ['moved'] };
  assert.deepEqual(selectedMembers(currentGroups.Studio, edits), new Set(['kept', 'local-add']));
  assert.deepEqual(buildMembershipEdit('Studio', currentGroups, edits), {
    type: 'UPDATE_GROUP_MEMBERS', name: 'Studio', add: { 'local-add': null }, remove: ['remove'],
  });

  const latestGroups = { Studio: ['kept', 'remote-add'], Gallery: ['moved'] };
  assert.deepEqual(selectedMembers(latestGroups.Studio, edits),
    new Set(['kept', 'remote-add', 'local-add']));
  assert.deepEqual(buildMembershipEdit('Studio', latestGroups, edits), {
    type: 'UPDATE_GROUP_MEMBERS', name: 'Studio', add: { 'local-add': null }, remove: [],
  });
});

test('membership edits already applied by another console are pruned from the map', () => {
  const edits = new Map([
    ['added', { kind: 'add', expectedOwner: null }],
    ['removed', { kind: 'remove' }],
    ['still-pending-add', { kind: 'add', expectedOwner: 'Gallery' }],
    ['still-pending-remove', { kind: 'remove' }],
  ]);

  reconcileMembers(['added', 'still-pending-remove'], edits);
  assert.deepEqual(edits, new Map([
    ['still-pending-add', { kind: 'add', expectedOwner: 'Gallery' }],
    ['still-pending-remove', { kind: 'remove' }],
  ]));

  const laterGroups = { Studio: [], Gallery: [] };
  assert.deepEqual(selectedMembers(laterGroups.Studio, edits), new Set(['still-pending-add']));
});

test('membership payload skips edits already satisfied by the latest group snapshot', () => {
  const groups = { Studio: ['already-added'] };
  const edits = new Map([
    ['already-added', { kind: 'add', expectedOwner: 'Gallery' }],
    ['already-removed', { kind: 'remove' }],
  ]);

  assert.deepEqual(buildMembershipEdit('Studio', groups, edits), {
    type: 'UPDATE_GROUP_MEMBERS', name: 'Studio', add: {}, remove: [],
  });
});

test('membership payload safely preserves device IDs that are object property names', () => {
  const payload = buildMembershipEdit('Studio', { Studio: [] }, new Map([
    ['__proto__', { kind: 'add', expectedOwner: null }],
  ]));

  assert.equal(Object.hasOwn(payload.add, '__proto__'), true);
  assert.equal(payload.add.__proto__, null);
});

test('membership additions reject changed or conflicting owners without changing the draft', () => {
  const edits = new Map();
  const initialGroups = { Studio: [], LabA: ['headset'] };
  toggleMember('Studio', initialGroups, edits, 'headset');

  const changedGroups = { Studio: [], LabB: ['headset'] };
  assert.throws(() => buildMembershipEdit('Studio', changedGroups, edits), /Group membership changed/);
  assert.deepEqual(edits.get('headset'), { kind: 'add', expectedOwner: 'LabA' });

  assert.throws(() => toggleMember('Studio', {
    Studio: [], LabA: ['other'], LabB: ['other'],
  }, edits, 'other'), /conflicting group memberships/);
  assert.equal(edits.has('other'), false);

  const reviewedEdits = new Map([['headset', { kind: 'add', expectedOwner: 'LabB' }]]);
  assert.deepEqual(buildMembershipEdit('Studio', changedGroups, reviewedEdits), {
    type: 'UPDATE_GROUP_MEMBERS', name: 'Studio', add: { headset: 'LabB' }, remove: [],
  });
});

test('membership payload rejects duplicate IDs and stale removals', () => {
  assert.throws(() => buildMembershipEdit('Studio', { Studio: ['headset', 'headset'] }, new Map()),
    /duplicate device IDs/);
  assert.throws(() => buildMembershipEdit('Studio', {
    Studio: ['headset'], Gallery: ['headset'],
  }, new Map([['headset', { kind: 'remove' }]])), /membership changed/);
});

test('membership review warns only when added members receive a temporary boundary deployment', () => {
  const snapshot = {
    deployments: {
      Studio: { package_id: 'pkg', revision: 'studio-r2', keys: ['brightness', 'temporaryPlayBoundary'] },
      Gallery: { package_id: 'pkg2', revision: 'gallery-r2', keys: ['temporaryPlayBoundary'] },
    },
    packages: [{ package_id: 'pkg', name: 'Studio policy' }, { package_id: 'pkg2', name: 'Gallery policy' }],
  };

  const added = reviewMembershipDeployment({ name: 'Studio', add: { fresh: null }, remove: [] }, snapshot);
  assert.match(added.message, /Apply "Studio policy".*to 1 device/);
  assert.match(added.message, /Temporary play boundary requires LBE mode On and a managed, uploaded map ZIP/);
  assert.match(added.message, /headsets restart once only if their value changes/);

  const moveToNewRevision = reviewMembershipDeployment({
    name: 'Studio', add: { moved: 'Gallery' }, remove: [],
  }, snapshot);
  assert.match(moveToNewRevision.message, /Temporary play boundary requires LBE mode On/,
    'a move applies a new target revision and carries its warning');

  const removed = reviewMembershipDeployment({ name: 'Studio', add: {}, remove: ['leaving'] }, snapshot);
  assert.match(removed.message, /Release managed settings on 1 device/);
  assert.doesNotMatch(removed.message, /Temporary play boundary|restart/);

  const sameRevisionMove = reviewMembershipDeployment({
    name: 'Studio', add: { moved: 'Gallery' }, remove: [],
  }, { ...snapshot, deployments: {
    ...snapshot.deployments,
    Gallery: { ...snapshot.deployments.Gallery, revision: 'studio-r2' },
  } });
  assert.equal(sameRevisionMove.message, '', 'moving between groups on the same revision does not newly deploy the policy');
});

function response(data, status = 200) {
  return { status, ok: status < 400, json: async () => data };
}

function profile({
  id = 'pkg', name = 'Studio', editRevision = 'edit1', publishedRevision = 'r0',
  settings = { brightness: { managed: true, value: 60 } },
  impact = { groups: 2, devices: 5, token: 'impact1' },
  itemSections = sections,
} = {}) {
  const profileSettings = settings.lbeMode?.managed === true && settings.lbeMode.value === true &&
    !Object.hasOwn(settings, 'securityZone')
    ? { securityZone: { managed: true, value: true }, ...settings }
    : settings;
  return { package_id: id, name, edit_revision: editRevision, published_revision: publishedRevision,
    settings: profileSettings, sections: itemSections, impact };
}

function createHarness(respond, { devices = [], groups = { 'The Lab': ['headset'] }, confirm = () => true,
  prompt = (_, value) => value,
  onSnapshot, requestGroupSnapshot = () => false } = {}) {
  const createElement = overrides => ({
    innerHTML: '', textContent: '', value: '', hidden: false, disabled: false,
    classList: { toggle() {} },
    querySelectorAll: () => [],
    handlers: new Map(),
    addEventListener(type, handler) { this.handlers.set(type, handler); },
    ...overrides,
  });
  const editorButtons = Object.fromEntries(['deploy', 'discard', 'reload', 'delete', 'duplicate'].map(action =>
    [action, createElement({ dataset: { policyAction: action } })]));
  const groupButtons = Object.fromEntries(['edit', 'deploy', 'retry'].map(action =>
    [action, createElement({ dataset: { groupAction: action, deviceId: 'headset' } })]));
  const editorControls = {
    '.settings-editor': createElement(),
    '.settings-actions': { querySelector: selector => selector === '.settings-meta' ? footerStatus :
      editorButtons[selector.match(/"([^"]+)"/)[1]] },
    '[data-package-name]': createElement(),
    '[data-setting="startupApp"]': createElement({ dataset: { setting: 'startupApp' } }),
    '[data-package-publication]': createElement(),
    '[data-deploy-hint]': createElement(),
    '[data-settings-feedback]': createElement(),
    ...Object.fromEntries(Object.entries(editorButtons).map(([key, button]) => [`[data-policy-action="${key}"]`, button])),
  };
  const footerStatus = createElement();
  const mapFileInput = createElement({ clicked: false, click() { this.clicked = true; } });
  const lbeManageControl = createElement({ focused: false, focus() { this.focused = true; } });
  const lbeModeRadios = [];
  const mapSelect = createElement({ dataset: { setting: 'lbeMap' }, type: 'select-one',
    matches: selector => selector === ':disabled' ? false : false,
    closest(selector) { return selector === '[data-setting="lbeMap"]' ? this :
      selector === '.settings-value' ? mapFieldset : null; },
    focus() { this.focused = true; } });
  const mapFieldset = createElement({ contains: element => element === mapSelect,
    querySelector: selector => selector === '[data-setting="lbeMap"]' ? mapSelect : null });
  const boundaryManageControl = createElement();
  const boundaryRadios = [];
  const boundaryFieldset = createElement({
    querySelectorAll: selector => selector === '[data-setting="temporaryPlayBoundary"]' ? boundaryRadios : [],
  });
  const boundaryRow = { querySelector: selector => selector === '.settings-value' ? boundaryFieldset : null };
  boundaryManageControl.closest = selector => selector === '.settings-row' ? boundaryRow : null;
  const groupControls = {
    '[data-group-package]': createElement({ matches: () => true }),
    '[data-assignment-feedback]': createElement(),
    '[data-deploy-hint]': createElement(),
    '[data-group-publication]': createElement(),
    '[data-deployment-count]': createElement({ dataset: {} }),
    '[data-settings-results]': createElement(),
    ...Object.fromEntries(Object.entries(groupButtons).map(([key, button]) => [`[data-group-action="${key}"]`, button])),
  };
  // The rendered markup decides which password inputs exist and whether Add starts disabled,
  // as in the browser. Each render replaces the inputs, so restored values are observable.
  const addNetworkButton = { disabled: false };
  let panelHtml = '';
  let passwordInputs = [];
  let packageRenderCount = 0;
  let hasMapFieldset = false;
  const packagePanel = createElement({
    querySelector: selector => selector === '[data-map-upload]' ? mapFileInput :
      selector === '[data-manage="lbeMode"]' ? lbeManageControl :
        selector === '[data-manage="temporaryPlayBoundary"]' ? boundaryManageControl :
        selector === '[data-setting="lbeMap"]' && hasMapFieldset ? mapSelect :
          packagePanel.innerHTML.includes('settings-editor') ? editorControls[selector] : null,
    querySelectorAll: selector => selector === '[data-field="password"]' ? passwordInputs :
      selector === '[data-setting="lbeMode"]' ? lbeModeRadios : [],
  });
  Object.defineProperty(packagePanel, 'innerHTML', {
    get() {
      if (!hasMapFieldset) return panelHtml;
      return panelHtml.replace(/(<fieldset class="settings-value" aria-label="LBE map"[^>]*>)[\s\S]*?(<\/fieldset>)/,
        (_, opening, closing) => opening + mapFieldset.innerHTML + closing);
    },
    set(html) {
      panelHtml = html;
      packageRenderCount++;
      const mapMarkup = html.match(/<fieldset class="settings-value" aria-label="LBE map"[^>]*>([\s\S]*?)<\/fieldset>/);
      hasMapFieldset = Boolean(mapMarkup);
      if (mapMarkup) mapFieldset.innerHTML = mapMarkup[1];
      const boundaryManageMarkup = html.match(/<input type="checkbox" data-manage="temporaryPlayBoundary"[^>]*>/)?.[0] || '';
      boundaryManageControl.disabled = /\sdisabled(?:\s|>)/.test(boundaryManageMarkup);
      lbeModeRadios.splice(0, lbeModeRadios.length,
        ...[...html.matchAll(/<input type="radio"[^>]*data-setting="lbeMode"[^>]*>/g)].map(([markup]) => ({
          value: markup.match(/value="([^"]+)"/)?.[1],
          disabled: /\sdisabled(?:\s|>)/.test(markup),
        })));
      const boundaryFieldsetMarkup = html.match(/<fieldset class="settings-value" aria-label="Temporary play boundary"([^>]*)>/)?.[0] || '';
      boundaryFieldset.disabled = /\sdisabled(?:\s|>)/.test(boundaryFieldsetMarkup);
      boundaryRadios.splice(0, boundaryRadios.length,
        ...[...html.matchAll(/<input type="radio"[^>]*data-setting="temporaryPlayBoundary"[^>]*>/g)]
          .map(([markup]) => ({ disabled: /\sdisabled(?:\s|>)/.test(markup) })));
      passwordInputs = [...html.matchAll(/<input[^>]*data-field="password"[^>]*>/g)].map(([tag]) => ({
        dataset: { setting: tag.match(/data-setting="([^"]*)"/)[1], network: tag.match(/data-network="([^"]*)"/)[1] },
        value: '',
      }));
      const packageName = html.match(/data-setting="startupApp" value="([^"]*)"/);
      editorControls['[data-setting="startupApp"]'].value = packageName ? packageName[1] : '';
      addNetworkButton.disabled = /data-policy-action="add-network"[^>]*disabled/.test(html);
    },
  });
  const groupPanel = createElement({ querySelector: selector => groupControls[selector] });
  const packageList = createElement();
  const catalogStatus = createElement();
  const catalogNotice = createElement({ querySelector: selector => selector === '[role="status"]' ? catalogStatus : null });
  const createControls = {
    input: createElement({ focus() { this.focused = true; } }),
    button: createElement(),
    '[role="status"]': createElement(),
  };
  const createForm = createElement({ querySelector: selector => createControls[selector] });
  const requests = [];
  const confirmations = [];
  let lastSnapshotRevision = 0;
  let opened = 0;
  const controller = createController({
    groupPanel, packagePanel, packageList, catalogNotice, createForm,
    getGroups: () => groups,
    getDevice: id => devices.find(device => device.device_id === id),
    openPackages: () => { opened++; },
    confirmAction: message => { confirmations.push(message); return confirm(message); },
    promptForValue: prompt,
    onSnapshot,
    requestGroupSnapshot,
    fetch: async (url, init) => {
      const request = { url, method: init.method, body: typeof init.body === 'string' ? JSON.parse(init.body) : init.body };
      requests.push(request);
      return respond(request);
    },
  });
  const moveButtons = [
    { dataset: { network: '0', direction: 'up' }, disabled: true },
    { dataset: { network: '0', direction: 'down' }, disabled: true },
    { dataset: { network: '1', direction: 'up' }, disabled: true },
    { dataset: { network: '1', direction: 'down' }, disabled: true },
  ];
  const wifiLimitWarning = { hidden: true };
  const wifiHiddenWarning = { hidden: true };
  const wifiArticle = dataset => ({
    querySelector: selector => selector === '[data-field="password"]'
      ? passwordInputs.find(input => input.dataset.setting === dataset.setting && input.dataset.network === dataset.network)
      : { textContent: '' },
  });
  const valueField = { disabled: true, querySelector: selector => selector === '[data-wifi-limit-warning]' ? wifiLimitWarning :
    selector === '[data-wifi-hidden-warning]' ? wifiHiddenWarning :
      selector === '[data-policy-action="add-network"]' ? addNetworkButton : ({}), querySelectorAll: selector =>
    selector.includes('move-network') ? moveButtons : [] };
  const policyClick = dataset => {
    const button = { dataset, disabled: dataset.policyAction === 'add-network' ? addNetworkButton.disabled : false };
    return packagePanel.handlers.get('click')({ target: { closest: selector =>
      selector === '[data-policy-action]' ? button : null } });
  };
  // A Manage checkbox sits beside the value fieldset, not inside it.
  const edit = ({ dataset, value, checked, type }) => packagePanel.handlers.get('input')({ target: {
    dataset, value, checked, type, matches: () => false, setAttribute: () => {}, nextElementSibling: {},
    closest: selector => selector === '.settings-row' ? { querySelector: () => valueField } :
      selector === '.settings-value' ? (dataset.manage ? null : valueField) :
        selector === '.wifi-network' ? wifiArticle(dataset) :
        { dataset: { settingsSection: 'basic' }, querySelector: () => ({}), querySelectorAll: () => [] },
  } });
  const editClick = action => packagePanel.handlers.get('click')({ target: { closest: selector =>
    selector === '[data-policy-action]' ? editorButtons[action] : null } });
  const openLbe = () => {
    const section = { dataset: { settingsSection: 'lbe' }, open: false };
    const summary = { closest: selector => selector === '[data-settings-section]' ? section : null };
    packagePanel.handlers.get('click')({ isTrusted: true, target: { closest: selector => selector === 'summary' ? summary : null } });
    section.open = true;
    packagePanel.handlers.get('toggle')({ target: section });
  };
  const changeMap = sha256 => {
    mapSelect.value = sha256;
    packagePanel.handlers.get('change')({ target: mapSelect });
  };
  const uploadMap = async file => packagePanel.handlers.get('change')({ target: {
    files: [file], value: '', matches: () => false,
    closest(selector) { return selector === '[data-map-upload]' ? this : null; },
  } });
  const groupClick = action => groupPanel.handlers.get('click')({ target: { closest: () => groupButtons[action] } });
  const select = id => {
    const control = groupControls['[data-group-package]'];
    control.value = id;
    groupPanel.handlers.get('change')({ target: control });
  };
  const broadcast = ({ revision, packages = [pkg, pkg2], assignments = {}, deployments = {}, groups: snapshotGroups,
    server_instance_id, configuration_available } = {}) => {
    const currentRevision = revision ?? lastSnapshotRevision + 1;
    lastSnapshotRevision = Math.max(lastSnapshotRevision, currentRevision);
    controller.updateSnapshot(groupSnapshot(currentRevision, { packages, assignments, deployments,
      groups: snapshotGroups || groups, server_instance_id, configuration_available }), 'ws');
  };
  const create = async name => {
    createControls.input.value = name;
    await createForm.handlers.get('submit')({ preventDefault() {} });
  };
  return {
    controller, packagePanel, packageList, catalogNotice, catalogStatus, groupPanel, edit, editClick, policyClick, editorButtons, editorControls, groupControls,
    groupClick, groupButtons, select, broadcast, create, createControls, requests, confirmations,
    passwordInputs: () => passwordInputs,
    mapFileInput, lbeManageControl, openLbe, changeMap, uploadMap, mapSelect,
    boundaryManageControl, boundaryFieldset, boundaryRadios, lbeModeRadios,
    packageRenderCount: () => packageRenderCount,
    valueField, moveButtons, wifiLimitWarning, wifiHiddenWarning, addNetworkButton, footerStatus,
    opened: () => opened,
  };
}

test('Device status follows live Wi-Fi independently of any deployment', () => {
  const device = { ...online, current_wifi: { ssid: 'Hall', bssid: 'aa:bb:cc:dd:ee:ff' } };
  const fixture = createHarness(() => assert.fail('unexpected fetch'), { devices: [device] });
  fixture.broadcast();
  fixture.controller.renderGroup('The Lab');
  const results = fixture.groupControls['[data-settings-results]'];
  assert.match(results.innerHTML, /title="BSSID: aa:bb:cc:dd:ee:ff">Wi-Fi: Hall/);
  device.current_wifi = { ssid: 'Guest', bssid: null };
  fixture.controller.renderGroup('The Lab');
  assert.match(results.innerHTML, /Wi-Fi: Guest/);
  assert.doesNotMatch(results.innerHTML, /BSSID|Hall/);
  device.wifi_state = { available: false, unavailable_reason: 'DUMP_PERMISSION_MISSING' };
  device.current_wifi = null;
  fixture.controller.renderGroup('The Lab');
  assert.match(results.innerHTML, /Wi-Fi management requires the DUMP permission/);
  device.status = 'offline';
  fixture.controller.renderGroup('The Lab');
  assert.doesNotMatch(results.innerHTML, /Wi-Fi: Guest|DUMP permission/);
});

test('LBE editor uploads a ZIP, keeps the manage control usable, and confirms the selected map', async () => {
  let latest = profile({ settings: { lbeMode: { managed: false, value: false },
    lbeMap: { managed: false, value: null } }, itemSections: lbeSections });
  const maps = [];
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages' && method === 'GET') return response({ packages: [pkg] });
    if (url === '/api/lbe-maps' && method === 'GET') return response({ maps });
    if (url === '/api/lbe-maps' && method === 'POST') {
      assert.equal(body.get('map').name, 'Venue.zip');
      maps.push(mapReference);
      return response({ map: mapReference });
    }
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/packages/pkg/save-and-deploy') {
      latest = { ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  assert.equal(fixture.requests.filter(request => request.url === '/api/lbe-maps').length, 0,
    'map catalog is not fetched while the LBE section is closed');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.packagePanel.innerHTML, /LBE On required/);
  assert.match(fixture.packagePanel.innerHTML, /<strong>LBE mode<\/strong>[\s\S]*?<small>Safety zone must be managed On before deploying LBE mode On\.<\/small>/);

  assert.doesNotMatch(fixture.packagePanel.innerHTML, /data-manage="lbeMap"/,
    'the map does not have a separate Manage checkbox');
  const rendersBeforeManage = fixture.packageRenderCount();
  fixture.edit({ dataset: { manage: 'lbeMode' }, checked: true, type: 'checkbox' });
  assert.equal(fixture.packageRenderCount(), rendersBeforeManage,
    'managing LBE updates its controls without rebuilding the editor');
  assert.match(fixture.packagePanel.innerHTML, /settings-map-summary" data-setting="lbeMap"/);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /<select[^>]*data-setting="lbeMap"|data-map-choose/,
    'the map selector and upload action appear only when LBE mode is On');
  assert.equal(fixture.lbeModeRadios.find(radio => radio.value === 'true').disabled, true,
    'LBE On stays disabled until Safety zone is explicitly managed On');
  fixture.edit({ dataset: { manage: 'securityZone' }, checked: true, type: 'checkbox' });
  assert.equal(fixture.lbeModeRadios.find(radio => radio.value === 'true').disabled, true,
    'Safety zone must also be set On, not only managed');
  fixture.edit({ dataset: { setting: 'securityZone' }, type: 'radio', value: 'true' });
  assert.equal(fixture.lbeModeRadios.find(radio => radio.value === 'true').disabled, false,
    'selecting Safety zone On enables LBE On without rebuilding the editor');
  fixture.edit({ dataset: { setting: 'lbeMode' }, type: 'radio', value: 'true' });
  assert.equal(fixture.editorButtons.deploy.disabled, true, 'managed On requires a selected ZIP');
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /data-map-choose disabled/,
    'the map controls enable with managed LBE On');
  assert.match(fixture.packagePanel.innerHTML, /Select a map ZIP/);
  assert.match(fixture.packagePanel.innerHTML, /No map ZIPs uploaded/);
  assert.match(fixture.packagePanel.innerHTML, /<button class="btn-outline" type="button" data-map-choose\s*>Upload ZIP…<\/button>/,
    'upload is a keyboard reachable button');
  const uploadsBeforeInvalidFiles = fixture.requests.filter(request => request.url === '/api/lbe-maps' && request.method === 'POST').length;
  await fixture.uploadMap({ name: 'Empty.zip', size: 0 });
  assert.match(fixture.packagePanel.innerHTML, /ZIP file is empty/);
  await fixture.uploadMap({ name: 'Too-large.zip', size: 512 * 1024 * 1024 + 1 });
  assert.match(fixture.packagePanel.innerHTML, /no larger than 512 MiB/);
  assert.equal(fixture.requests.filter(request => request.url === '/api/lbe-maps' && request.method === 'POST').length,
    uploadsBeforeInvalidFiles, 'empty and oversized files are rejected before upload');
  fixture.packagePanel.handlers.get('click')({ target: { closest: selector =>
    selector === '[data-map-choose]' ? { disabled: false } : null } });
  assert.equal(fixture.mapFileInput.clicked, true);

  const file = new File(['zip-bytes'], 'Venue.zip', { type: 'application/zip' });
  await fixture.packagePanel.handlers.get('change')({ target: {
    files: [file], value: '', matches: () => false,
    closest(selector) { return selector === '[data-map-upload]' ? this : null; },
  } });
  assert.match(fixture.packagePanel.innerHTML, /Venue\.zip · 1 KB/);

  const rendersBeforeOff = fixture.packageRenderCount();
  fixture.edit({ dataset: { setting: 'lbeMode' }, type: 'radio', value: 'false' });
  assert.equal(fixture.packageRenderCount(), rendersBeforeOff,
    'changing LBE mode only updates the map fieldset');
  assert.match(fixture.packagePanel.innerHTML, /settings-map-filename">Venue\.zip<\/span>[\s\S]*1 KB · Kept in this package/,
    'switching LBE Off shows the retained ZIP as a read-only summary');
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /<select[^>]*data-setting="lbeMap"|data-map-choose/);
  const rendersBeforeOn = fixture.packageRenderCount();
  fixture.edit({ dataset: { setting: 'lbeMode' }, type: 'radio', value: 'true' });
  assert.equal(fixture.packageRenderCount(), rendersBeforeOn);
  await fixture.editClick('deploy');
  assert.match(fixture.confirmations[0], /LBE mode will turn on and import Venue\.zip/);
  assert.match(fixture.confirmations[0], /may open in the foreground/);
  assert.deepEqual(fixture.requests.at(-1).body.settings.lbeMap, { managed: true, value: mapReference });

  fixture.broadcast({ server_instance_id: 'server-b', packages: [pkg] });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.requests.filter(request => request.url === '/api/lbe-maps' && request.method === 'GET').length, 2,
    'a new server instance reloads the map library while its section is open');
});

test('map catalog refreshes update only the map control and preserve the surrounding editor', async () => {
  let resolveMaps;
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(profile({
      itemSections: lbeSections, settings: { lbeMode: { managed: true, value: true } },
    }));
    if (url === '/api/lbe-maps') return new Promise(resolve => { resolveMaps = () => resolve(response({ maps: [mapReference] })); });
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  const rendersBeforeOpen = fixture.packageRenderCount();
  fixture.openLbe();
  assert.equal(fixture.requests.filter(request => request.url === '/api/lbe-maps').length, 1);
  assert.equal(fixture.packageRenderCount(), rendersBeforeOpen,
    'opening and loading the map catalog do not replace the editor or its other input controls');
  assert.match(fixture.packagePanel.innerHTML, /Loading map list/);
  resolveMaps();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.packageRenderCount(), rendersBeforeOpen,
    'async map results update only the LBE fieldset');
  assert.match(fixture.packagePanel.innerHTML, /Venue\.zip/);
});

test('a saved map can be reselected when it is missing from the loaded catalog', async () => {
  let latest = profile({ itemSections: lbeSections, settings: {
    lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference },
  } });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/lbe-maps') return response({ error: 'temporarily unavailable' }, 503);
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/packages/pkg/save-and-deploy') {
      latest = { ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.packagePanel.innerHTML, /Stored in this package/);
  fixture.changeMap('');
  assert.match(fixture.packagePanel.innerHTML, /Venue\.zip · Stored in this package/);
  fixture.changeMap(mapReference.sha256);
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.at(-1).body.settings.lbeMap, { managed: true, value: mapReference });
});

test('selecting an available map clears the missing map warning in place', async () => {
  const fixture = createHarness(({ url }) => {
    if (url === '/api/lbe-maps') return response({ maps: [mapReference] });
    if (url === '/api/packages/pkg') return response(profile({ itemSections: lbeSections, settings: {
      lbeMode: { managed: true, value: true },
      lbeMap: { managed: true, value: { ...mapReference, sha256: 'b'.repeat(64) } },
    } }));
    assert.fail(`Unexpected request: ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.packagePanel.innerHTML, /is missing from the server library/);
  const renders = fixture.packageRenderCount();
  fixture.changeMap(mapReference.sha256);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /is missing from the server library/);
  assert.equal(fixture.packageRenderCount(), renders);
});

test('an uploaded map stays selectable when map list refresh fails', async () => {
  let latest = profile({ itemSections: lbeSections, settings: {
    lbeMode: { managed: true, value: true }, lbeMap: { managed: false, value: null },
  } });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages/pkg' && method === 'GET') {
      return response(latest);
    }
    if (url === '/api/lbe-maps' && method === 'GET') {
      return response({ error: 'temporarily unavailable' }, 503);
    }
    if (url === '/api/lbe-maps' && method === 'POST') return response({ map: mapReference });
    if (url === '/api/packages/pkg/save-and-deploy' && method === 'POST') {
      latest = { ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.packagePanel.innerHTML, /Retry map list/);
  await fixture.uploadMap(new File(['zip-bytes'], 'Venue.zip', { type: 'application/zip' }));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.requests.filter(request => request.url === '/api/lbe-maps' && request.method === 'GET').length, 2,
    'successful upload retries the full list after the earlier GET failed');
  assert.match(fixture.packagePanel.innerHTML, /Venue\.zip/);
  assert.match(fixture.packagePanel.innerHTML, /Could not load uploaded maps/);
  fixture.changeMap('');
  fixture.changeMap(mapReference.sha256);
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.at(-1).body.settings.lbeMap, { managed: true, value: mapReference },
    'the uploaded map remains selectable even when the follow-up list request also fails');
});

test('map upload errors clear after selection, LBE changes, discard, reload, and save', async () => {
  let latest = profile({ itemSections: lbeSections, settings: {
    lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference },
  } });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/lbe-maps' && method === 'GET') return response({ maps: [mapReference] });
    if (url === '/api/lbe-maps' && method === 'POST') {
      return response({ error: 'The ZIP could not be validated.' }, 400);
    }
    if (url === '/api/packages/pkg/save-and-deploy' && method === 'POST') {
      latest = { ...latest, settings: body.settings, edit_revision: 'edit2' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  const upload = () => fixture.uploadMap(new File(['invalid'], 'Invalid.zip', { type: 'application/zip' }));

  await upload();
  assert.match(fixture.packagePanel.innerHTML, /ZIP could not be validated/);
  assert.doesNotMatch(fixture.editorControls['[data-settings-feedback]'].textContent, /ZIP could not be validated/,
    'the field error does not become an unrelated package notification');
  fixture.changeMap(mapReference.sha256);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /ZIP could not be validated/);

  await upload();
  fixture.edit({ dataset: { setting: 'lbeMode' }, type: 'radio', value: 'false' });
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /ZIP could not be validated/);
  fixture.edit({ dataset: { setting: 'lbeMode' }, type: 'radio', value: 'true' });

  await upload();
  fixture.edit({ dataset: { packageName: '' }, value: 'Edited package name', type: 'text' });
  await fixture.editClick('discard');
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /ZIP could not be validated/);

  await upload();
  await fixture.editClick('reload');
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /ZIP could not be validated/);

  await upload();
  await fixture.editClick('deploy');
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /ZIP could not be validated/);
});

test('an upload interrupted by a server restart reports uncertainty and reloads maps', async () => {
  let finishUpload;
  const fixture = createHarness(({ method, url }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(profile({ itemSections: lbeSections, settings: {
      lbeMode: { managed: true, value: true }, lbeMap: { managed: false, value: null },
    } }));
    if (url === '/api/lbe-maps' && method === 'GET') return response({ maps: [mapReference] });
    if (url === '/api/lbe-maps' && method === 'POST') {
      return new Promise(resolve => { finishUpload = () => resolve(response({ map: mapReference })); });
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ server_instance_id: 'server-a', packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));

  const pendingUpload = fixture.uploadMap(new File(['zip'], 'Venue.zip', { type: 'application/zip' }));
  fixture.broadcast({ server_instance_id: 'server-b', packages: [pkg] });
  finishUpload();
  await pendingUpload;
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.packagePanel.innerHTML, /server restarted during upload/i);
  assert.equal(fixture.requests.filter(request => request.url === '/api/lbe-maps' && request.method === 'GET').length, 2,
    'the new server instance map catalog is loaded');
  assert.equal(fixture.requests.some(request => request.url === '/api/lbe-maps' && request.method === 'POST'), true);
});

test('selecting a registered map on managed LBE On enables Save & deploy', async () => {
  let latest = profile({ settings: { lbeMode: { managed: true, value: true },
    lbeMap: { managed: false, value: null } }, itemSections: lbeSections });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages' && method === 'GET') return response({ packages: [pkg] });
    if (url === '/api/lbe-maps' && method === 'GET') return response({ maps: [mapReference] });
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/packages/pkg/save-and-deploy') {
      latest = { ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.editorButtons.deploy.disabled, true, 'LBE On blocks until a map is selected');

  const select = {
    dataset: { setting: 'lbeMap' }, value: mapReference.sha256, type: 'select-one', matches: () => false,
    closest(selector) { return selector === '[data-setting="lbeMap"]' ? this : null; },
  };
  fixture.packagePanel.handlers.get('change')({ target: select });
  assert.equal(fixture.editorButtons.deploy.disabled, false,
    'the ZIP change event updates the draft and unblocks deployment');
  await fixture.editClick('deploy');
  assert.match(fixture.confirmations[0], /import Venue\.zip/);
  assert.deepEqual(fixture.requests.at(-1).body.settings.lbeMap, { managed: true, value: mapReference });
});

test('a failed map library request waits for explicit Retry without a rerender loop', async () => {
  let requests = 0;
  const fixture = createHarness(({ url }) => {
    if (url === '/api/packages') return response({ packages: [pkg] });
    if (url === '/api/packages/pkg') return response(profile({ itemSections: lbeSections }));
    if (url === '/api/lbe-maps') {
      requests += 1;
      return requests === 1 ? response({}, 503) : response({ maps: [mapReference] });
    }
    assert.fail(`Unexpected request: ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.packagePanel.innerHTML, /Retry map list/);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /aria-label="LBE map" disabled/,
    'the catalog can be retried before enabling LBE');
  fixture.packagePanel.handlers.get('toggle')({ target: { dataset: { settingsSection: 'lbe' }, open: true } });
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(requests, 1);
  fixture.packagePanel.handlers.get('click')({ target: { closest: selector =>
    selector === '[data-map-retry]' ? { disabled: false } : null } });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(requests, 2);
  fixture.edit({ dataset: { manage: 'lbeMode' }, type: 'checkbox', checked: true });
  fixture.edit({ dataset: { setting: 'lbeMode' }, type: 'radio', value: 'true' });
  assert.match(fixture.packagePanel.innerHTML, /Venue\.zip/);
});

test('Reload fetches map metadata again before warning about a new remote selection', async () => {
  let latest = profile({ itemSections: lbeSections });
  let maps = [];
  const fixture = createHarness(({ url }) => {
    if (url === '/api/packages') return response({ packages: [pkg] });
    if (url === '/api/packages/pkg') return response(latest);
    if (url === '/api/lbe-maps') return response({ maps });
    assert.fail(`Unexpected request: ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  latest = profile({
    editRevision: 'edit2', itemSections: lbeSections,
    settings: { lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference } },
  });
  maps = [mapReference];
  await fixture.editClick('reload');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.requests.filter(request => request.url === '/api/lbe-maps').length, 2);
  assert.match(fixture.packagePanel.innerHTML, /Venue\.zip/);
  assert.doesNotMatch(fixture.packagePanel.innerHTML, /Not in map library/);
});

test('group redeploy confirmation explains LBE mode and map behavior', async () => {
  const fixture = createHarness(({ method }) => method === 'POST'
    ? response(groupSnapshot(2, { packages: [pkg], assignments: { 'The Lab': 'pkg' },
      deployments: { 'The Lab': d1 } }))
    : response({ ...profile(), use_current: true, lbe_mode: true, lbe_map_name: 'Hall.zip',
      impact: { groups: 1, devices: 1, token: 'impact1' } }));
  fixture.broadcast({ packages: [pkg], assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');
  await fixture.groupClick('deploy');
  assert.match(fixture.confirmations[0], /LBE mode will turn on and import Hall\.zip/);
  assert.match(fixture.confirmations[0], /may open in the foreground/);

  const offFixture = createHarness(({ method }) => method === 'POST'
    ? response(groupSnapshot(2, { packages: [pkg], assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } }))
    : response({ ...profile(), use_current: true, lbe_mode: false,
      impact: { groups: 1, devices: 1, token: 'impact1' } }));
  offFixture.broadcast({ packages: [pkg], assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  offFixture.controller.renderGroup('The Lab');
  await offFixture.groupClick('deploy');
  assert.match(offFixture.confirmations[0], /LBE mode will turn off[\s\S]*selected ZIP stays in this package/);
});

test('new group assignment confirmation explains temporary boundary restart behavior', async () => {
  const nextPackage = { ...pkg2, published_revision: 'r2' };
  const path = '/api/group-package/deploy?' +
    new URLSearchParams({ name: 'The Lab', package_id: nextPackage.package_id });
  const fixture = createHarness(({ method, url }) => {
    if (url === '/api/packages' && method === 'GET') {
      return response({ packages: [pkg, nextPackage], sections: boundarySections });
    }
    if (url === path && method === 'GET') {
      return response({ name: nextPackage.name, use_current: false, lbe_mode: true,
        lbe_map_name: 'Venue.zip', temporary_play_boundary: true,
        impact: { groups: 1, devices: 1, token: 'impact1' } });
    }
    if (url === path && method === 'POST') {
      return response(groupSnapshot(2, { packages: [pkg, nextPackage],
        assignments: { 'The Lab': nextPackage.package_id },
        deployments: { 'The Lab': { package_id: nextPackage.package_id, revision: 'r2',
          keys: ['lbeMode', 'lbeMap', 'temporaryPlayBoundary'] } } }));
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg, nextPackage] });
  fixture.controller.renderGroup('The Lab');
  fixture.select(nextPackage.package_id);
  await fixture.groupClick('deploy');
  assert.match(fixture.confirmations[0], /Temporary play boundary requires LBE mode On and a managed, uploaded map ZIP/);
  assert.match(fixture.confirmations[0], /restarts once only if the value changes; if it already matches, no restart is needed/);
  assert.match(fixture.confirmations[0], /verifies the value after restart/);
  assert.equal(fixture.requests.find(request => request.url === path && request.method === 'POST').body.expected_impact,
    'impact1');
});

test('a group redeploy map conflict refreshes the open package map library', async () => {
  let mapListRequests = 0;
  const deploymentUrl = '/api/group-package/deploy?' +
    new URLSearchParams({ name: 'The Lab', package_id: 'pkg' });
  const fixture = createHarness(({ method, url }) => {
    if (url === '/api/packages/pkg' && method === 'GET') {
      return response(profile({ itemSections: lbeSections, settings: {
        lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference },
      } }));
    }
    if (url === '/api/lbe-maps' && method === 'GET') {
      mapListRequests += 1;
      return response({ maps: mapListRequests === 1 ? [mapReference] : [] });
    }
    if (url === deploymentUrl && method === 'GET') {
      return response({ ...profile(), use_current: true, lbe_mode: true, lbe_map_name: mapReference.name,
        impact: { groups: 1, devices: 1, token: 'impact1' } });
    }
    if (url === deploymentUrl && method === 'POST') {
      return response({ error: 'The selected LBE map is unavailable.', code: 'map_unavailable' }, 409);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg], assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.packagePanel.innerHTML, /Venue\.zip · 1 KB/);

  fixture.controller.renderGroup('The Lab');
  await fixture.groupClick('deploy');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(mapListRequests, 2);
  assert.match(fixture.packagePanel.innerHTML, /This ZIP is missing from the server library/);
});

test('same-name packages are disambiguated in selectors and deployment confirmations', async () => {
  const first = { ...pkg, package_id: 'a1b2c3d4-left', name: 'Shared venue' };
  const second = { ...pkg2, package_id: 'a1b2c3d4-right', name: 'Shared venue' };
  const assignedDeployment = { ...d1, package_id: first.package_id };
  let latest = profile({ id: first.package_id, name: first.name });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/group-package/deploy?' + new URLSearchParams({ name: 'The Lab', package_id: first.package_id })) {
      if (method === 'GET') return response({ ...latest, use_current: true,
        impact: { groups: 1, devices: 1, token: 'impact1' } });
      return response(groupSnapshot(2, { packages: [first, second], assignments: { 'The Lab': first.package_id },
        deployments: { 'The Lab': assignedDeployment } }));
    }
    if (url === '/api/packages/' + first.package_id && method === 'GET') return response(latest);
    if (url === '/api/packages/' + first.package_id + '/save-and-deploy') {
      latest = { ...latest, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [first, second], assignments: { 'The Lab': first.package_id },
    deployments: { 'The Lab': assignedDeployment } });
  fixture.controller.renderGroup('The Lab');
  assert.match(fixture.groupControls['[data-group-package]'].innerHTML, /Shared venue \(a1b2c3d4-left\)/);
  assert.match(fixture.groupControls['[data-group-package]'].innerHTML, /Shared venue \(a1b2c3d4-right\)/,
    'colliding short IDs use full IDs in the selector');
  assert.match(fixture.packageList.innerHTML, /Shared venue \(a1b2c3d4-left\)/);

  await fixture.groupClick('deploy');
  assert.match(fixture.confirmations[0], /Shared venue \(a1b2c3d4-left\)/);
  await fixture.controller.showPackages(first.package_id);
  await fixture.editClick('deploy');
  assert.match(fixture.confirmations[1], /Shared venue \(a1b2c3d4-left\)/,
    'package deploy confirmation identifies the package ID as well as its name');
});

test('group cards use the committed assignment and count only reports for its deployed revision', () => {
  const devices = [
    { ...online, status: 'offline', configuration_state: applied },
    { ...online, device_id: 'stale', configuration_state: { ...applied, revision: 'old' } },
    { ...online, device_id: 'other', configuration_state: { ...applied, package_id: 'other' } },
  ];
  const groups = { 'The Lab': ['headset', 'stale', 'other', 'missing'], Empty: [], Undeployed: [], None: [] };
  const fixture = createHarness(() => assert.fail('group cards should not fetch data'), { groups, devices });
  fixture.broadcast({
    assignments: { 'The Lab': 'pkg', Empty: 'pkg', Undeployed: 'pkg2' },
    deployments: { 'The Lab': d1, Empty: d1, Undeployed: d1 },
  });
  const summary = name => fixture.controller.groupPackageSummary(name);
  assert.deepEqual(summary('The Lab'), { name: 'Studio', count: { text: 'Applied 1/4', state: 'pending' } });
  assert.deepEqual(summary('Empty'), { name: 'Studio', count: { text: 'Applied 0/0', state: '' } });
  assert.deepEqual(summary('Undeployed'), { name: 'Night studio', count: null });
  assert.equal(summary('None'), null);

  devices[1].configuration_state = applied;
  assert.equal(summary('The Lab').count.text, 'Applied 2/4');
  fixture.broadcast({
    packages: [{ ...pkg, name: 'Renamed' }, pkg2],
    assignments: { 'The Lab': 'pkg' },
    deployments: { 'The Lab': { ...d1, revision: 'r2' } },
  });
  assert.deepEqual(summary('The Lab'), { name: 'Renamed', count: { text: 'Applied 0/4', state: 'pending' } });
  fixture.broadcast();
  assert.equal(summary('The Lab'), null);
});

test('reported LBE prerequisite failures explain both package and headset checks', () => {
  const report = {
    ...d1,
    status: 'complete',
    results: {
      lbeMap: { status: 'failed', reason: 'LBE_SAFETY_ZONE_REQUIRED' },
      lbeMode: { status: 'failed', reason: 'LBE_SAFETY_ZONE_REQUIRED' },
      securityZone: { status: 'failed', reason: 'LBE_MODE_OFF_REQUIRED' },
    },
  };
  const device = { ...online, configuration_state: report };
  const deployment = { ...d1, keys: ['lbeMap', 'lbeMode', 'securityZone'] };
  const fixture = createHarness(() => assert.fail('unexpected fetch'), { devices: [device] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': deployment } });
  fixture.controller.renderGroup('The Lab');
  const results = fixture.groupControls['[data-settings-results]'];
  assert.match(results.innerHTML,
    /Safety zone On was not confirmed\. Check that the package manages it On and the headset reports it On, then retry\./);
  assert.match(results.innerHTML,
    /PICO could not confirm LBE mode Off\. Keep Safety zone On, deploy LBE Off, then retry\./);
});

test('group deployment preview shows the server prerequisite error without confirming or posting', async () => {
  const path = '/api/group-package/deploy?' +
    new URLSearchParams({ name: 'The Lab', package_id: 'pkg' });
  const message = 'Set Safety zone to Manage and On before deploying LBE mode On.';
  const fixture = createHarness(({ url, method }) => {
    if (url === path && method === 'GET') return response({ error: message,
      code: 'lbe_safety_zone_required' }, 409);
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg], assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');
  await fixture.groupClick('deploy');
  assert.equal(fixture.confirmations.length, 0);
  assert.equal(fixture.requests.some(request => request.url === path && request.method === 'POST'), false);
  assert.equal(fixture.groupControls['[data-assignment-feedback]'].textContent, message);
});

test('an authoritative WS catalog clears a previous package-list failure', async () => {
  const fixture = createHarness(() => response({ error: 'Unavailable' }, 503));
  fixture.controller.showPackages();
  await new Promise(resolve => setImmediate(resolve));
  assert.match(fixture.packageList.innerHTML, /data-refresh-packages/);

  fixture.broadcast({ packages: [] });
  assert.match(fixture.packageList.innerHTML, /No packages yet/);
  assert.doesNotMatch(fixture.packageList.innerHTML, /data-refresh-packages|Reload packages/);
});

test('an unavailable configuration snapshot keeps known packages visible but disables configuration actions', () => {
  const fixture = createHarness(() => assert.fail('unavailable configuration must not start a write'));
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.broadcast({ packages: [], configuration_available: false,
    assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');

  assert.equal(fixture.catalogNotice.hidden, false);
  assert.match(fixture.catalogStatus.textContent, /Waiting for the server connection/);
  assert.doesNotMatch(fixture.packageList.innerHTML, /Waiting for the server connection/);
  assert.match(fixture.packageList.innerHTML, /data-package-id="pkg"[^>]*disabled/);
  assert.equal(fixture.groupControls['[data-group-package]'].disabled, true);
  assert.equal(fixture.groupButtons.edit.disabled, true);
  assert.equal(fixture.groupButtons.deploy.disabled, true);
  assert.deepEqual(fixture.controller.groupPackageSummary('The Lab'), { name: null, count: null });
  assert.equal(fixture.controller.groupPackageSummary('Empty')?.name, null);
});

test('package Reload waits for a fresh group snapshot and retries after reconnect', async () => {
  const snapshotRequests = [];
  let socketConnected = false;
  const fixture = createHarness(({ url }) => url === '/api/packages'
    ? response({ packages: [pkg] })
    : response(profile()), { requestGroupSnapshot: () => {
      snapshotRequests.push('requested');
      return socketConnected;
    } });
  fixture.broadcast({ packages: [pkg], configuration_available: true,
    assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');
  assert.equal(fixture.createControls.input.disabled, false);

  fixture.broadcast({ packages: [], configuration_available: false,
    assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');
  assert.equal(fixture.createControls.input.disabled, true);
  assert.equal(fixture.createControls.button.disabled, true);

  const reload = { dataset: {} };
  const requestsBeforeReload = fixture.requests.length;
  await fixture.catalogNotice.handlers.get('click')({ target: { closest: () => reload } });
  assert.equal(snapshotRequests.length, 1);
  assert.equal(fixture.requests.length, requestsBeforeReload,
    'an unavailable server snapshot does not start a catalog GET while disconnected');
  assert.match(fixture.catalogStatus.textContent, /Waiting for the server connection/);
  assert.equal(fixture.createControls.input.disabled, true,
    'catalog contents do not determine configuration availability');
  assert.equal(fixture.groupControls['[data-group-package]'].disabled, true);

  socketConnected = true;
  fixture.controller.setGroupSnapshotConnected(true);
  assert.equal(snapshotRequests.length, 2, 'reconnection requests a fresh authoritative snapshot');
  assert.match(fixture.catalogStatus.textContent, /Checking configuration status with the server/);

  fixture.broadcast({ packages: [pkg], configuration_available: true,
    assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  assert.equal(fixture.catalogNotice.hidden, true);
  assert.equal(fixture.createControls.input.disabled, false,
    'a later authoritative GROUP_LIST restores package actions');
});

test('opening the package catalog waits for configuration availability on the group snapshot', async () => {
  const fixture = createHarness(() => assert.fail('opening the catalog must wait for the group snapshot'));
  fixture.broadcast({ packages: [], configuration_available: false });

  await fixture.controller.showPackages();

  assert.equal(fixture.requests.length, 0);
  assert.match(fixture.catalogStatus.textContent, /Waiting for the server connection/);
  assert.equal(fixture.createControls.input.disabled, true);
});

test('a delayed successful catalog GET cannot replace a newer GROUP_LIST catalog', async () => {
  const oldPackage = { ...pkg, name: 'Stale package' };
  const currentPackage = { ...pkg2, name: 'Current package' };
  let resolveCatalog;
  const fixture = createHarness(({ url }) => url === '/api/packages'
    ? new Promise(resolve => { resolveCatalog = resolve; })
    : response(profile()));
  fixture.broadcast({ packages: [oldPackage], configuration_available: true });
  fixture.controller.renderGroup('The Lab');

  const reload = fixture.packageList.handlers.get('click')({ target: { closest: () => ({ dataset: {} }) } });
  assert.equal(fixture.requests.at(-1).url, '/api/packages');
  fixture.broadcast({ packages: [currentPackage], configuration_available: true });
  assert.match(fixture.packageList.innerHTML, /Current package/);

  resolveCatalog(response({ packages: [oldPackage] }));
  await reload;
  assert.match(fixture.packageList.innerHTML, /Current package/);
  assert.doesNotMatch(fixture.packageList.innerHTML, /Stale package/);
  assert.equal(fixture.createControls.button.disabled, false);
});

test('package creation finally keeps controls disabled after availability becomes false', async () => {
  let rejectCreate;
  const fixture = createHarness(({ url, method }) => {
    if (url === '/api/packages' && method === 'POST') {
      return new Promise((_, reject) => { rejectCreate = reject; });
    }
    return response({ packages: [] });
  });
  fixture.broadcast({ packages: [], configuration_available: true });

  const pendingCreate = fixture.create('New package');
  assert.equal(fixture.createControls.button.disabled, true);
  fixture.broadcast({ packages: [], configuration_available: false });
  rejectCreate(Object.assign(new Error('Configuration packages are unavailable'), { status: 503 }));
  await pendingCreate;

  assert.equal(fixture.createControls.input.disabled, true);
  assert.equal(fixture.createControls.button.disabled, true);
  const requestCount = fixture.requests.length;
  await fixture.create('Blocked package');
  assert.equal(fixture.requests.length, requestCount,
    'a re-enabled submit must not reach the API while the snapshot is unavailable');
});

test('a late package-list failure cannot override a newer WS catalog', async () => {
  let rejectCatalog;
  const fixture = createHarness(() => new Promise((_, reject) => { rejectCatalog = reject; }));
  fixture.controller.showPackages();
  assert.equal(fixture.requests.length, 1);

  fixture.broadcast({ packages: [] });
  rejectCatalog(new Error('network unavailable'));
  await new Promise(resolve => setImmediate(resolve));

  assert.match(fixture.packageList.innerHTML, /No packages yet/);
  assert.doesNotMatch(fixture.packageList.innerHTML, /data-refresh-packages|Reload packages/);
});

test('save and deploy sends the edited name and settings in one confirmed request', async () => {
  let approve = false;
  let draft = profile({ editRevision: null, publishedRevision: null, settings: {} });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages' && method === 'POST') return response(draft);
    if (method === 'GET') return response(draft);
    draft = { ...draft, name: body.name, settings: body.settings, edit_revision: 'edit2', published_revision: 'r1' };
    return response(draft);
  }, { confirm: () => approve });
  fixture.broadcast({ packages: [] });
  fixture.controller.showPackages();
  await fixture.create(' Studio ');
  assert.match(fixture.packageList.innerHTML, /Studio.*New/s);
  assert.match(fixture.packagePanel.innerHTML, /data-manage="brightness".*?<\/label>\s*<div class="settings-label"><strong>Screen brightness<\/strong>.*?<\/div>\s*<fieldset class="settings-value" aria-label="Screen brightness" disabled>/s);
  fixture.edit({ dataset: { packageName: '' }, value: '   ' });
  assert.equal(fixture.editorButtons.deploy.disabled, true);
  assert.match(fixture.editorControls['[data-deploy-hint]'].textContent, /Enter a package name/);
  fixture.edit({ dataset: { packageName: '' }, value: 'Day studio' });
  fixture.edit({ dataset: { manage: 'brightness' }, checked: true });
  assert.equal(fixture.valueField.disabled, false);
  fixture.edit({ dataset: { setting: 'brightness' }, type: 'range', value: '81' });
  fixture.edit({ dataset: { manage: 'brightness' }, checked: false });
  assert.equal(fixture.valueField.disabled, true);
  await fixture.editClick('deploy');
  assert.equal(fixture.requests.length, 2);
  assert.equal(fixture.editorButtons.deploy.disabled, false);
  assert.equal(fixture.editorControls['[data-deploy-hint]'].hidden, true);
  approve = true;
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.map(({ url, method }) => [url, method]), [
    ['/api/packages', 'POST'], ['/api/packages/pkg', 'GET'], ['/api/packages/pkg', 'GET'],
    ['/api/packages/pkg/save-and-deploy', 'POST'],
  ]);
  assert.deepEqual(fixture.requests[0].body, { name: 'Studio' });
  const mutation = fixture.requests[3].body;
  assert.deepEqual(mutation.settings.brightness, { managed: false, value: 81 });
  assert.equal(mutation.name, 'Day studio');
  assert.equal(mutation.expected_revision, null);
  assert.equal(mutation.expected_impact, 'impact1');
  assert.match(fixture.confirmations[0], /Deploy "Day studio" to 2 groups and 5 devices/);
  assert.match(fixture.confirmations[0], /includes offline devices/);
  assert.match(fixture.editorControls['[data-package-publication]'].textContent, /Loaded version r1/);
});

test('renaming a package saves only its name and leaves explicit deployment available', async () => {
  let latest = profile({ settings: { wifi: { managed: false, value: {
    auto_return: false,
    prioritize_networks: true,
    networks: [{ ssid: 'Office', security: 'OPEN', hidden: false }],
  } } } });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/packages/pkg' && method === 'PATCH') {
      assert.deepEqual(body, { name: 'Gallery', expected_revision: 'edit1' });
      latest = { ...latest, name: body.name, edit_revision: 'edit2' };
      return response(latest);
    }
    if (url === '/api/packages/pkg/save-and-deploy' && method === 'POST') {
      latest = { ...latest, settings: body.settings, edit_revision: 'edit3', published_revision: 'r2' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [latest] });
  await fixture.controller.showPackages('pkg');
  assert.equal(fixture.editorButtons.deploy.textContent, 'Deploy');

  fixture.edit({ dataset: { packageName: '' }, value: 'Gallery', type: 'text' });
  assert.equal(fixture.editorButtons.deploy.textContent, 'Save name');
  assert.equal(fixture.editorButtons.deploy.disabled, false);
  await fixture.editClick('deploy');

  assert.deepEqual(fixture.requests.map(({ url, method }) => [url, method]), [
    ['/api/packages/pkg', 'GET'], ['/api/packages/pkg', 'PATCH'],
  ]);
  assert.equal(fixture.confirmations.length, 0);
  assert.match(fixture.packageList.innerHTML, /Gallery/);
  assert.match(fixture.packagePanel.innerHTML, /data-package-name maxlength="64" value="Gallery"/);
  assert.equal(fixture.editorButtons.discard.disabled, true);
  assert.equal(fixture.editorButtons.deploy.textContent, 'Deploy',
    'after the rename, the button offers explicit redeployment of the published package');

  await fixture.editClick('deploy');
  assert.equal(fixture.requests.at(-1).url, '/api/packages/pkg/save-and-deploy');
  assert.equal(fixture.requests.at(-1).method, 'POST');
  assert.equal(fixture.requests.at(-1).body.expected_impact, 'impact1');
  assert.equal(fixture.confirmations.length, 1);
  assert.match(fixture.confirmations[0], /Deploy "Gallery"/);
});

test('renaming with setting edits still saves and deploys them together', async () => {
  let latest = profile({ name: 'Studio' });
  const fixture = createHarness(({ method, url, body }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/packages/pkg/save-and-deploy' && method === 'POST') {
      latest = { ...latest, name: body.name, settings: body.settings,
        edit_revision: 'edit2', published_revision: 'r1' };
      return response(latest);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [latest] });
  await fixture.controller.showPackages('pkg');
  fixture.edit({ dataset: { packageName: '' }, value: 'Gallery', type: 'text' });
  fixture.edit({ dataset: { manage: 'brightness' }, checked: true });
  fixture.edit({ dataset: { setting: 'brightness' }, type: 'range', value: '81' });
  assert.equal(fixture.editorButtons.deploy.dataset.policyAction, 'deploy');
  assert.equal(fixture.editorButtons.deploy.textContent, 'Save & deploy');

  await fixture.editClick('deploy');

  assert.deepEqual(fixture.requests.map(({ url, method }) => [url, method]), [
    ['/api/packages/pkg', 'GET'], ['/api/packages/pkg', 'GET'], ['/api/packages/pkg/save-and-deploy', 'POST'],
  ]);
  assert.equal(fixture.requests.at(-1).body.name, 'Gallery');
  assert.equal(fixture.requests.at(-1).body.settings.brightness.value, 81);
});

test('duplicating a package copies saved settings and opens an unpublished package', async () => {
  const source = profile({ name: 'Office', editRevision: 'edit1', publishedRevision: 'published1' });
  const duplicate = profile({ id: 'copy', name: 'Office (copy)', editRevision: 'edit2', publishedRevision: null });
  const fixture = createHarness(({ url, method, body }) => {
    if (url === '/api/packages') return response({ packages: [source] });
    if (url === '/api/packages/pkg') return response(source);
    if (url === '/api/packages/pkg/duplicate' && method === 'POST') return response(duplicate);
    assert.fail('unexpected request ' + method + ' ' + url + ' ' + JSON.stringify(body));
  });
  fixture.broadcast({ packages: [source] });
  fixture.controller.showPackages();
  fixture.packageList.handlers.get('click')({ target: { closest: () => ({
    dataset: { packageId: 'pkg' }, disabled: false,
  }) } });
  await new Promise(resolve => setImmediate(resolve));
  await fixture.editClick('duplicate');
  assert.deepEqual(fixture.requests.at(-1), {
    url: '/api/packages/pkg/duplicate', method: 'POST',
    body: { expected_revision: 'edit1', name: 'Office (copy)' },
  });
  assert.equal(fixture.packagePanel.innerHTML.includes('Edit configuration package'), true);
  assert.match(fixture.packageList.innerHTML, /Office \(copy\)/);
});

test('Save & deploy fills a cleared shutdown time when the schedule is disabled or unmanaged', async () => {
  for (const mode of ['disabled', 'unmanaged']) {
    let latest = profile({ settings: { shutdown: { managed: true, value: {
      enabled: true, hour: 22, minute: 15, repeat: 127,
    } } } });
    const fixture = createHarness(({ method, body }) => {
      if (method === 'GET') return response(latest);
      latest = profile({ settings: body.settings, editRevision: 'edit2', publishedRevision: 'r1' });
      return response(latest);
    });
    fixture.broadcast();
    await fixture.controller.showPackages('pkg');
    fixture.edit({ dataset: { setting: 'shutdown', field: 'time' }, type: 'time', value: '' });
    if (mode === 'disabled') {
      fixture.edit({ dataset: { setting: 'shutdown', field: 'enabled' }, type: 'checkbox', checked: false });
    } else {
      fixture.edit({ dataset: { manage: 'shutdown' }, checked: false });
    }
    await fixture.editClick('deploy');
    assert.deepEqual(fixture.requests.at(-1).body.settings.shutdown, {
      managed: mode !== 'unmanaged',
      value: { enabled: mode !== 'disabled', hour: 22, minute: 15, repeat: 127 },
    });
  }
});

test('a stale impact never republishes automatically and a subsequent confirmation uses the refreshed counts and token', async () => {
  let latest = profile();
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    if (body.expected_impact === 'impact1') {
      latest = profile({ impact: { groups: 1, devices: 4, token: 'impact2' } });
      return response({ error: 'Deployment targets changed. Review the updated targets before deploying.',
        code: 'deployment_targets_changed' }, 409);
    }
    return response({ ...latest, published_revision: 'r2' });
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  await fixture.editClick('deploy');
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /deployment targets changed/);
  assert.match(fixture.editorControls['[data-deploy-hint]'].textContent, /Select Reload package/);
  assert.equal(fixture.editorButtons.deploy.disabled, true);
  await fixture.editClick('deploy');
  assert.equal(fixture.requests.filter(request => request.method === 'POST').length, 1);
  await fixture.editClick('reload');
  await fixture.editClick('deploy');
  assert.equal(fixture.requests.at(-1).body.expected_revision, 'edit1');
  assert.equal(fixture.requests.at(-1).body.expected_impact, 'impact2');
  assert.match(fixture.confirmations.at(-1), /1 group and 4 devices/);
});

test('a revision changed by another console blocks publication before confirmation', async () => {
  let latest = profile();
  const fixture = createHarness(() => response(latest));
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  latest = profile({ editRevision: 'remote' });
  await fixture.editClick('deploy');
  assert.equal(fixture.confirmations.length, 0);
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /The package changed/);
  assert.equal(fixture.editorButtons.reload.hidden, false);
  assert.equal(fixture.editorButtons.deploy.disabled, true);
});

test('a rejected LBE map selection leaves the editor available for correction', async () => {
  const latest = profile({ itemSections: lbeSections, settings: {
    lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference },
  } });
  const fixture = createHarness(({ url, method }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/lbe-maps' && method === 'GET') return response({ maps: [] });
    if (url === '/api/packages/pkg/save-and-deploy') {
      return response({ error: 'The selected LBE map is unavailable. Upload or select it again.',
        code: 'map_unavailable' }, 409);
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  fixture.broadcast({ packages: [pkg] });
  await fixture.controller.showPackages('pkg');
  await fixture.editClick('deploy');
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /selected LBE map is unavailable/);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.requests.filter(request => request.url === '/api/lbe-maps').length, 1);
  assert.match(fixture.packagePanel.innerHTML, /This ZIP is missing from the server library/);
  assert.equal(fixture.editorButtons.deploy.disabled, true);
});

test('a known missing LBE ZIP blocks a map-only deployment and keeps map correction available', async () => {
  const latest = profile({ itemSections: lbeSections, settings: {
    lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference },
  } });
  const fixture = createHarness(({ url, method }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/lbe-maps' && method === 'GET') return response({ maps: [] });
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.editorButtons.deploy.disabled, true);
  assert.match(fixture.editorControls['[data-deploy-hint]'].textContent, /missing from the server library/);
  assert.match(fixture.packagePanel.innerHTML, /Upload ZIP/);
  assert.match(fixture.packagePanel.innerHTML, /Venue\.zip.*Not in map library/);
  await fixture.editClick('deploy');
  assert.equal(fixture.requests.filter(request => request.method === 'POST').length, 0);

  const boundaryPackage = profile({ itemSections: boundarySections, settings: {
    lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference },
    temporaryPlayBoundary: { managed: true, value: true },
  } });
  const boundaryFixture = createHarness(({ url, method }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(boundaryPackage);
    if (url === '/api/lbe-maps' && method === 'GET') return response({ maps: [] });
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  await boundaryFixture.controller.showPackages('pkg');
  boundaryFixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(boundaryFixture.boundaryFieldset.disabled, true);
  assert.ok(boundaryFixture.boundaryRadios.every(radio => radio.disabled));
  assert.equal(boundaryFixture.boundaryManageControl.disabled, false,
    'the package can still stop managing the boundary');
  assert.match(boundaryFixture.packagePanel.innerHTML, /Upload ZIP/,
    'the package can still correct the missing map');
});

test('map deployment gating updates after a delayed refresh and stays open when the list fails', async () => {
  const latest = profile({ itemSections: lbeSections, settings: {
    lbeMode: { managed: true, value: true }, lbeMap: { managed: true, value: mapReference },
  } });
  let mapRequests = 0;
  let resolveMapList;
  const fixture = createHarness(({ url, method }) => {
    if (url === '/api/packages/pkg' && method === 'GET') return response(latest);
    if (url === '/api/lbe-maps' && method === 'GET') {
      mapRequests++;
      if (mapRequests === 1) return response({ maps: [mapReference] });
      if (mapRequests === 2) return new Promise(resolve => { resolveMapList = resolve; });
      return Promise.reject(new Error('Map library is unavailable'));
    }
    assert.fail(`Unexpected request: ${method} ${url}`);
  });
  await fixture.controller.showPackages('pkg');
  fixture.openLbe();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.editorButtons.deploy.disabled, false);

  const click = fixture.packagePanel.handlers.get('click');
  const retryButton = { disabled: false };
  click({ target: { closest: selector => selector === '[data-map-retry]' ? retryButton : null } });
  await Promise.resolve();
  assert.equal(fixture.editorButtons.deploy.disabled, false, 'refreshing the list leaves the server as the authority');
  resolveMapList(response({ maps: [] }));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.editorButtons.deploy.disabled, true,
    'a successful refresh blocks the missing ZIP after rendering finishes');

  click({ target: { closest: selector => selector === '[data-map-retry]' ? retryButton : null } });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(fixture.editorButtons.deploy.disabled, false,
    'a failed refresh leaves the server as the authority');
});

test('a save conflict preserves independent edits and replaces overlapping values with the latest version', async () => {
  let latest = profile();
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    if (method === 'PATCH') {
      latest = { ...latest, name: body.name, edit_revision: 'edit2' };
      return response(latest);
    }
    if (body.expected_revision === 'edit1') {
      latest = profile({ editRevision: 'remote', settings: {
        brightness: { managed: true, value: 62 }, autoSleep: { managed: true, value: true },
      } });
      return response({ error: 'The package changed. Reload the package.', code: 'revision_conflict' }, 409);
    }
    return response({ ...latest, edit_revision: 'edit2', settings: body.settings, name: body.name });
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  fixture.edit({ dataset: { packageName: '' }, value: 'Local name' });
  fixture.edit({ dataset: { setting: 'brightness' }, type: 'range', value: '86' });
  await fixture.editClick('deploy');
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /package or deployment targets changed/);
  assert.equal(fixture.editorButtons.deploy.disabled, true);
  await fixture.editClick('reload');
  assert.match(fixture.packagePanel.innerHTML, /data-package-name[^>]+value="Local name"/);
  assert.match(fixture.packagePanel.innerHTML, /type="range"[^>]+value="62"/);
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /overlapped newer server changes.*Screen brightness/);
  assert.equal(fixture.editorButtons.deploy.disabled, false);
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.at(-1), {
    url: '/api/packages/pkg', method: 'PATCH',
    body: { name: 'Local name', expected_revision: 'remote' },
  });
  assert.deepEqual(latest.settings, {
    brightness: { managed: true, value: 62 }, autoSleep: { managed: true, value: true },
  });
});

test('a Wi-Fi strategy edit conflicts with a remote network addition', async () => {
  const initialWifi = { managed: true, value: { auto_return: false, prioritize_networks: true,
    networks: [{ ssid: 'Office', security: 'OPEN', hidden: false }] } };
  let latest = profile({ settings: { wifi: initialWifi } });
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    if (body.expected_revision === 'edit1') {
      latest = profile({ editRevision: 'remote', settings: { wifi: { managed: true, value: {
        ...initialWifi.value,
        networks: [...initialWifi.value.networks, { ssid: 'Backup', security: 'OPEN', hidden: false }],
      } } } });
      return response({ error: 'The package changed. Reload the package.', code: 'revision_conflict' }, 409);
    }
    latest = { ...latest, edit_revision: 'edit2', published_revision: 'r1', settings: body.settings };
    return response(latest);
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  fixture.edit({ dataset: { setting: 'wifi', field: 'auto_return' }, type: 'checkbox', checked: true });
  await fixture.editClick('deploy');
  await fixture.editClick('reload');

  assert.match(fixture.packagePanel.innerHTML, /value="Backup"/);
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /overlapped newer server changes.*Wi-Fi networks/);
  assert.equal(fixture.editorButtons.deploy.disabled, false);
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.at(-1).body.settings.wifi.value, {
    auto_return: false,
    networks: [
      { ssid: 'Office', security: 'OPEN', hidden: false },
      { ssid: 'Backup', security: 'OPEN', hidden: false },
    ],
  });
});

test('reload replaces a conflicting local Wi-Fi password with the newer saved password', async () => {
  const initial = profile({ settings: { wifi: { managed: true, value: {
    auto_return: false, prioritize_networks: true,
    networks: [{ ssid: 'Studio', security: 'WPA2_WPA3', hidden: false,
      password: 'saved-secret' }],
  } } } });
  let latest = initial;
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    if (body.expected_revision === 'edit1') {
      latest = profile({ editRevision: 'remote', settings: { wifi: { managed: true, value: {
        auto_return: false, prioritize_networks: true,
        networks: [{ ssid: 'Studio', security: 'WPA2_WPA3', hidden: false,
          password: 'remote-secret' }],
      } } } });
      return response({ error: 'The package changed. Reload the package.', code: 'revision_conflict' }, 409);
    }
    return response({ ...latest, edit_revision: 'edit2', settings: body.settings });
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  fixture.edit({ dataset: { setting: 'wifi', network: '0', field: 'password' }, type: 'text', value: 'local-secret' });
  await fixture.editClick('deploy');
  await fixture.editClick('reload');

  assert.deepEqual(fixture.passwordInputs().map(input => input.value), ['remote-secret']);
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /overlapped newer server changes.*Wi-Fi networks/);
  await fixture.editClick('deploy');
  assert.equal(fixture.requests.at(-1).body.settings.wifi.value.networks[0].password, 'remote-secret',
    'the latest saved password is the explicit value in the draft and request');
});

test('concurrent edits to hour and minute cannot produce a third shutdown time', async () => {
  const initial = { managed: true, value: { enabled: true, hour: 22, minute: 15, repeat: 127 } };
  let latest = profile({ settings: { shutdown: initial } });
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    if (body.expected_revision === 'edit1') {
      latest = profile({ editRevision: 'remote', settings: { shutdown: { managed: true, value: {
        enabled: true, hour: 22, minute: 45, repeat: 127,
      } } } });
      return response({ error: 'The package changed. Reload the package.', code: 'revision_conflict' }, 409);
    }
    return response({ ...latest, settings: body.settings, edit_revision: 'edit2' });
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  fixture.edit({ dataset: { setting: 'shutdown', field: 'time' }, type: 'time', value: '20:15' });
  await fixture.editClick('deploy');
  await fixture.editClick('reload');

  assert.match(fixture.packagePanel.innerHTML, /data-field="time" value="22:45"/);
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /overlapped newer server changes.*Scheduled shutdown/);
  await fixture.editClick('deploy');
  assert.deepEqual(fixture.requests.at(-1).body.settings.shutdown.value,
    { enabled: true, hour: 22, minute: 45, repeat: 127 });
});

test('newer package edits or a removed package require reload', async () => {
  let latest = profile();
  let removed = false;
  const fixture = createHarness(({ method }) => {
    if (method === 'GET') return removed
      ? response({ error: 'Package not found.' }, 404) : response(latest);
    assert.fail('stale or removed packages must not be deployed');
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');

  fixture.broadcast({ packages: [{ ...pkg, edit_revision: 'edit2', published_revision: 'r1' }, pkg2] });
  assert.match(fixture.editorControls['[data-package-publication]'].textContent,
    /Loaded version r0.*Package changes are available/);
  assert.match(fixture.editorControls['[data-deploy-hint]'].textContent, /Reload package before deploying/);
  assert.equal(fixture.editorButtons.reload.hidden, false);
  assert.equal(fixture.editorButtons.deploy.disabled, true);

  latest = profile({ editRevision: 'edit2', publishedRevision: 'r1' });
  await fixture.editClick('reload');
  assert.match(fixture.editorControls['[data-package-publication]'].textContent, /Loaded version r1/);
  assert.equal(fixture.editorButtons.deploy.disabled, false);

  removed = true;
  fixture.broadcast({ packages: [pkg2] });
  assert.match(fixture.editorControls['[data-package-publication]'].textContent, /removed elsewhere/);
  assert.equal(fixture.editorButtons.reload.hidden, false);
  assert.equal(fixture.editorButtons.deploy.disabled, true);
  await fixture.editClick('reload');
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /removed elsewhere/);
  assert.equal(fixture.editorButtons.deploy.disabled, true);
});

test('a group-only redeploy does not mark unchanged package edits stale', async () => {
  let latest = profile({ editRevision: 'edit1', publishedRevision: 'r0' });
  const fixture = createHarness(({ method, url, body }) => {
    if (method === 'GET') return response(latest);
    assert.equal(url, '/api/packages/pkg/save-and-deploy');
    latest = profile({ editRevision: 'edit2', publishedRevision: 'r2', settings: body.settings });
    return response(latest);
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');

  fixture.broadcast({ packages: [{ ...pkg, published_revision: 'r1' }, pkg2] });
  assert.match(fixture.editorControls['[data-package-publication]'].textContent,
    /Loaded version r0.*Latest deployed version r1/);
  assert.equal(fixture.editorButtons.reload.hidden, true);
  assert.equal(fixture.editorButtons.deploy.disabled, false);

  fixture.edit({ dataset: { setting: 'brightness' }, type: 'range', value: '63' });
  await fixture.editClick('deploy');
  assert.equal(fixture.requests.at(-2).url, '/api/packages/pkg');
  assert.equal(fixture.requests.at(-1).url, '/api/packages/pkg/save-and-deploy');
  assert.equal(fixture.requests.at(-1).body.expected_impact, 'impact1');
});

test('a lost publish response requires reloading the package before publishing again', async () => {
  let latest = profile();
  const fixture = createHarness(({ method }) => {
    if (method === 'GET') return response(latest);
    latest = profile({ editRevision: 'edit2', publishedRevision: 'r1' });
    throw new Error('Connection closed before the response.');
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  await fixture.editClick('deploy');
  assert.equal(fixture.editorButtons.deploy.disabled, true);
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /Could not confirm/);
  fixture.broadcast({ packages: [{ ...pkg, edit_revision: 'edit2', published_revision: 'r1' }, pkg2] });
  await fixture.editClick('reload');
  assert.match(fixture.editorControls['[data-package-publication]'].textContent, /Loaded version r1/);
  assert.equal(fixture.editorButtons.deploy.disabled, false);
});

test('a publish response after a server restart exposes reload before another deploy', async () => {
  let finishPublish;
  const fixture = createHarness(({ method }) => {
    if (method === 'GET') return response(profile());
    return new Promise(resolve => { finishPublish = resolve; });
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');

  const deploying = fixture.editClick('deploy');
  await new Promise(resolve => setImmediate(resolve));
  fixture.broadcast({ server_instance_id: 'server-b' });
  finishPublish(response(profile({ publishedRevision: 'r1' })));
  await deploying;

  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /server restarted/);
  assert.equal(fixture.editorButtons.reload.hidden, false);
  assert.equal(fixture.editorButtons.deploy.disabled, true);

  await fixture.editClick('reload');
  assert.equal(fixture.editorButtons.reload.hidden, true);
  assert.equal(fixture.editorButtons.deploy.disabled, false);
});

test('an own WS publication update is not shown as loaded until the matching HTTP profile arrives', async () => {
  let finishSave;
  const fixture = createHarness(({ method }) => method === 'GET' ? response(profile()) :
    new Promise(resolve => { finishSave = resolve; }));
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  fixture.edit({ dataset: { setting: 'brightness' }, type: 'range', value: '63' });
  const saving = fixture.editClick('deploy');
  await new Promise(resolve => setImmediate(resolve));
  const before = fixture.packagePanel.innerHTML;
  fixture.broadcast({ packages: [{ ...pkg, name: 'Remote name', edit_revision: 'edit2', published_revision: 'newer' }, pkg2] });
  assert.equal(fixture.packagePanel.innerHTML, before);
  assert.match(fixture.editorControls['[data-package-publication]'].textContent,
    /Loaded version r0.*Checking latest deployed version newer/);
  finishSave(response(profile({ editRevision: 'edit2', publishedRevision: 'newer', settings: { brightness: { managed: true, value: 63 } } })));
  await saving;
  assert.match(fixture.packagePanel.innerHTML, /type="range"[^>]+value="63"/);
  assert.match(fixture.packageList.innerHTML, /Remote name/);
  assert.match(fixture.editorControls['[data-package-publication]'].textContent, /Loaded version newer/);
  assert.equal(fixture.editorButtons.reload.hidden, true);
  assert.equal(fixture.editorButtons.deploy.disabled, false);
});

test('the final assignment option opens package creation and preserves a staged assignment', () => {
  const fixture = createHarness(() => assert.fail('Choosing the creation option should not call the API'));
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' } });
  fixture.controller.renderGroup('The Lab');
  const selection = fixture.groupControls['[data-group-package]'];
  const createOption = selection.innerHTML.match(/<option value="([^"]+)">Create package…<\/option>$/);
  assert.ok(createOption, 'Create package should be the last option');

  fixture.select('pkg2');
  fixture.select(createOption[1]);
  assert.equal(fixture.opened(), 1);
  assert.equal(fixture.createControls.input.focused, true);
  fixture.controller.renderGroup(null);
  fixture.controller.renderGroup('The Lab');
  assert.equal(selection.value, 'pkg2');
});

test('package creation shows the HTTP status of a non-JSON failure', async () => {
  const fixture = createHarness(() => ({
    ok: false,
    status: 404,
    json: async () => { throw new SyntaxError('Not JSON'); },
  }));
  fixture.broadcast({ packages: [] });
  await fixture.create('Studio');
  assert.equal(fixture.createControls['[role="status"]'].textContent, 'Request failed (HTTP 404).');
  assert.equal(fixture.createControls.input.value, 'Studio');
});

test('group deployment preserves a staged selection and ignores a delayed older group snapshot', async () => {
  let finishAssignment;
  const name = 'lab/+ Wi-Fi?&';
  const fixture = createHarness(({ method }) => method === 'GET' ? response(profile()) :
    new Promise(resolve => { finishAssignment = resolve; }), {
    groups: { [name]: ['headset'] }, devices: [{ ...online, configuration_state: applied }],
  });
  const groupBroadcast = (assigned, deployment) => fixture.broadcast({
    packages: [pkg, { ...pkg2, published_revision: 'r2' }],
    assignments: { [name]: assigned }, deployments: deployment ? { [name]: deployment } : {},
  });
  const selection = fixture.groupControls['[data-group-package]'];
  const results = fixture.groupControls['[data-settings-results]'];
  groupBroadcast('pkg', d1);
  fixture.controller.renderGroup(name);
  assert.equal(selection.value, 'pkg');
  assert.match(results.innerHTML, /All managed settings were verified/);
  fixture.select('pkg2');
  groupBroadcast('pkg', d1);
  fixture.controller.renderGroup(name);
  assert.equal(selection.value, 'pkg2');
  assert.match(results.innerHTML, /All managed settings were verified/);
  const saving = fixture.groupClick('deploy');
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(fixture.requests.at(-1), {
    url: '/api/group-package/deploy?name=lab%2F%2B+Wi-Fi%3F%26&package_id=pkg2', method: 'POST', body: { expected_impact: 'impact1' },
  });
  groupBroadcast('pkg2');
  fixture.controller.renderGroup(name);
  assert.match(results.innerHTML, /Waiting for deployment/);
  groupBroadcast('pkg', d1);
  fixture.controller.renderGroup(name);
  finishAssignment(response(groupSnapshot(3, {
    packages: [pkg, { ...pkg2, published_revision: 'r2' }],
    assignments: { [name]: 'pkg2' }, deployments: { [name]: { package_id: 'pkg2', revision: 'r2', keys: ['brightness'] } },
  })));
  await saving;
  assert.equal(selection.value, 'pkg');
  assert.match(results.innerHTML, /All managed settings were verified/);
  await fixture.groupClick('edit');
  assert.equal(fixture.opened(), 1);
});

test('group deploy applies its committed HTTP snapshot before a delayed older GROUP_LIST', async () => {
  const nextPackage = { ...pkg2, published_revision: 'r2' };
  const nextDeployment = { package_id: 'pkg2', revision: 'r2', keys: ['brightness'] };
  const acceptedSnapshots = [];
  const fixture = createHarness(({ method }) => method === 'POST'
    ? response(groupSnapshot(3, { packages: [pkg, nextPackage], assignments: { [name]: 'pkg2' },
      deployments: { [name]: nextDeployment } }))
    : response({ ...profile(), use_current: true, impact: { groups: 1, devices: 1, token: 'impact1' } }), {
    devices: [{ ...online, configuration_state: applied }],
    onSnapshot: (data, source) => acceptedSnapshots.push([data.revision, source]),
  });
  const name = 'The Lab';
  const publication = fixture.groupControls['[data-group-publication]'];
  const results = fixture.groupControls['[data-settings-results]'];
  fixture.broadcast({ packages: [pkg, nextPackage], assignments: { [name]: 'pkg' }, deployments: { [name]: d1 } });
  fixture.controller.renderGroup(name);
  fixture.select('pkg2');
  await fixture.groupClick('deploy');
  assert.match(fixture.confirmations[0], /Deploy the current version.* to "The Lab" \(1 device\)/);

  assert.equal(fixture.groupControls['[data-group-package]'].value, 'pkg2');
  assert.equal(publication.textContent, 'Deployed version r2');
  assert.match(results.innerHTML, /Waiting for the device to report this deployment/);

  fixture.broadcast({ revision: 2, packages: [pkg, nextPackage], assignments: { [name]: 'pkg' }, deployments: { [name]: d1 } });
  fixture.controller.renderGroup(name);
  assert.deepEqual(acceptedSnapshots, [[1, 'ws'], [3, 'http']]);
  assert.equal(publication.textContent, 'Deployed version r2');
  assert.match(results.innerHTML, /Waiting for the device to report this deployment/);
});

test('a newer GROUP_LIST received before the deploy response remains authoritative', async () => {
  const name = 'The Lab';
  const nextPackage = { ...pkg2, published_revision: 'r2' };
  const latestDeployment = { package_id: 'pkg', revision: 'r3', keys: ['brightness'] };
  let finishDeploy;
  const fixture = createHarness(({ method }) => method === 'POST'
    ? new Promise(resolve => { finishDeploy = resolve; })
    : response({ ...profile(), use_current: true, impact: { groups: 1, devices: 1, token: 'impact1' } }));
  fixture.broadcast({ revision: 10, packages: [pkg, nextPackage], assignments: { [name]: 'pkg' }, deployments: { [name]: d1 } });
  fixture.controller.renderGroup(name);
  fixture.select('pkg2');
  const deploying = fixture.groupClick('deploy');
  await new Promise(resolve => setImmediate(resolve));

  fixture.broadcast({ revision: 12, packages: [pkg, nextPackage], assignments: { [name]: 'pkg' },
    deployments: { [name]: latestDeployment } });
  finishDeploy(response(groupSnapshot(11, { packages: [pkg, nextPackage], assignments: { [name]: 'pkg2' },
    deployments: { [name]: { package_id: 'pkg2', revision: 'r2', keys: ['brightness'] } } })));
  await deploying;

  assert.equal(fixture.groupControls['[data-group-package]'].value, 'pkg');
  assert.equal(fixture.groupControls['[data-group-publication]'].textContent, 'Deployed version r3');
  assert.match(fixture.groupControls['[data-assignment-feedback]'].textContent, /newer group state/);
});

test('a new active server instance resets revision ordering and rejects an old in-flight HTTP response', async () => {
  let finishDeploy;
  const name = 'The Lab';
  const nextPackage = { ...pkg2, published_revision: 'r2' };
  const latestDeployment = { package_id: 'pkg', revision: 'r3', keys: ['brightness'] };
  const accepted = [];
  const fixture = createHarness(({ method }) => method === 'POST'
    ? new Promise(resolve => { finishDeploy = resolve; })
    : response({ ...profile(), use_current: true, impact: { groups: 1, devices: 1, token: 'impact1' } }), {
    onSnapshot: data => accepted.push([data.server_instance_id, data.revision]),
  });
  fixture.broadcast({ revision: 50, server_instance_id: 'server-old', packages: [pkg, nextPackage],
    assignments: { [name]: 'pkg' }, deployments: { [name]: d1 } });
  fixture.controller.renderGroup(name);
  fixture.select('pkg2');
  const deploying = fixture.groupClick('deploy');
  await new Promise(resolve => setImmediate(resolve));

  fixture.broadcast({ revision: 0, server_instance_id: 'server-new', assignments: { [name]: 'pkg' },
    deployments: { [name]: latestDeployment } });
  finishDeploy(response(groupSnapshot(51, { packages: [pkg, nextPackage], assignments: { [name]: 'pkg2' },
    deployments: { [name]: { package_id: 'pkg2', revision: 'r2', keys: ['brightness'] } },
    server_instance_id: 'server-old' })));
  await deploying;

  assert.deepEqual(accepted, [['server-old', 50], ['server-new', 0]]);
  assert.equal(fixture.groupControls['[data-group-package]'].value, 'pkg');
  assert.equal(fixture.groupControls['[data-group-publication]'].textContent, 'Deployed version r3');
});

test('Group Settings redeploys the assigned package only after confirming the shared targets', async () => {
  let allowDeploy = false;
  const fixture = createHarness(({ method }) => method === 'POST'
    ? response(groupSnapshot(2, { assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': { ...d1, revision: 'r2' } } }))
    : response(profile()), { confirm: () => allowDeploy });
  const name = 'The Lab';
  const hint = fixture.groupControls['[data-deploy-hint]'];
  const deployRequests = () => fixture.requests.filter(request => request.url.startsWith('/api/group-package/'));
  fixture.broadcast({ assignments: { [name]: 'pkg' }, deployments: { [name]: d1 } });
  fixture.controller.renderGroup(name);
  assert.equal(fixture.groupButtons.deploy.hidden, false);
  assert.equal(fixture.groupButtons.deploy.disabled, false);
  fixture.select('pkg2');
  assert.equal(fixture.groupButtons.deploy.disabled, true);
  assert.equal(hint.hidden, false);
  assert.match(hint.textContent, /Save & deploy/);
  assert.equal(fixture.groupButtons.edit.hidden, false);
  await fixture.groupClick('deploy');
  assert.deepEqual(deployRequests(), []);

  fixture.select('pkg');
  assert.equal(fixture.groupButtons.deploy.disabled, false);
  assert.equal(hint.hidden, true);
  await fixture.groupClick('deploy');
  assert.match(fixture.confirmations[0], /Deploy "Studio" to 2 groups and 5 devices\?[\s\S]*again as a new version[\s\S]*includes offline devices/);
  assert.deepEqual(deployRequests().map(request => request.method), ['GET']);

  allowDeploy = true;
  const deploying = fixture.groupClick('deploy');
  assert.equal(fixture.groupButtons.deploy.disabled, true);
  await fixture.groupClick('deploy');
  await deploying;
  const url = '/api/group-package/deploy?name=The+Lab&package_id=pkg';
  assert.deepEqual(deployRequests().slice(1), [
    { url, method: 'GET', body: undefined },
    { url, method: 'POST', body: { expected_impact: 'impact1' } },
  ]);
  assert.match(fixture.groupControls['[data-assignment-feedback]'].textContent, /Deployment started/);
});

test('Group Settings stops managing settings through the same confirmation flow', async () => {
  const url = '/api/group-package/deploy?name=The+Lab&package_id=';
  const fixture = createHarness(request => {
    if (request.url === '/api/packages/pkg') return response(profile());
    if (request.method === 'POST') return response(groupSnapshot(2));
    return response({ name: 'No managed settings', clear: true, wifi_mode: 'priority',
      impact: { groups: 1, devices: 1, token: 'clear1' } });
  });
  const name = 'The Lab';
  fixture.broadcast({ assignments: { [name]: 'pkg' }, deployments: { [name]: d1 } });
  fixture.controller.renderGroup(name);
  fixture.select('');
  assert.equal(fixture.groupButtons.edit.hidden, true);
  assert.equal(fixture.groupButtons.deploy.disabled, false);
  const requestCount = fixture.requests.length;
  await fixture.groupClick('deploy');
  assert.match(fixture.confirmations[0], /Stop managing settings for "The Lab" \(1 device\)\?[\s\S]*leaves current device values in place[\s\S]*Wi-Fi auto-connect settings still apply after release[\s\S]*enable auto-connect for it on the headset/);
  assert.deepEqual(fixture.requests.slice(requestCount), [
    { url, method: 'GET', body: undefined },
    { url, method: 'POST', body: { expected_impact: 'clear1' } },
  ]);
  assert.equal(fixture.groupButtons.deploy.disabled, false);
  fixture.controller.renderGroup(name);
  assert.equal(fixture.groupControls['[data-group-package]'].value, '');
  assert.equal(fixture.groupControls['[data-deployment-count]'].hidden, true);
  assert.equal(fixture.groupButtons.deploy.disabled, false);
  assert.equal(fixture.groupControls['[data-assignment-feedback]'].textContent, 'Release saved. Offline devices receive it when they reconnect.');
});

test('No managed settings for Android selection explains retained Wi-Fi auto-connect settings', async () => {
  const url = '/api/group-package/deploy?name=The+Lab&package_id=';
  const fixture = createHarness(request => {
    if (request.url === '/api/packages/pkg') return response(profile());
    if (request.method === 'POST') return response(groupSnapshot(2));
    return response({ name: 'No managed settings', clear: true, wifi_mode: 'android_selection',
      impact: { groups: 1, devices: 1, token: 'clear1' } });
  });
  const name = 'The Lab';
  fixture.broadcast({ assignments: { [name]: 'pkg' }, deployments: { [name]: { ...d1, keys: ['wifi'], wifi_mode: 'android_selection' } } });
  fixture.controller.renderGroup(name);
  fixture.select('');
  await fixture.groupClick('deploy');
  assert.match(fixture.confirmations[0], /leaves current device values in place/);
  assert.match(fixture.confirmations[0], /Wi-Fi auto-connect settings still apply after release/);
  assert.match(fixture.confirmations[0], /enable auto-connect for it on the headset/);
});

test('No managed settings for a scalar-only deployment has no Wi-Fi confirmation text', async () => {
  const fixture = createHarness(request => {
    if (request.method === 'POST') return response(groupSnapshot(2));
    return response({ name: 'No managed settings', clear: true, wifi_mode: null,
      impact: { groups: 1, devices: 1, token: 'clear1' } });
  });
  const name = 'The Lab';
  fixture.broadcast({ assignments: { [name]: 'pkg' }, deployments: { [name]: d1 } });
  fixture.controller.renderGroup(name);
  fixture.select('');
  await fixture.groupClick('deploy');
  assert.match(fixture.confirmations[0], /leaves current device values in place/);
  assert.doesNotMatch(fixture.confirmations[0], /first listed network|auto-connect state/);
});

test('deployment counts track current-revision results for online and offline members', () => {
  const name = 'The Lab';
  const members = ['headset', 'headset2'];
  const devices = [online, { ...online, device_id: 'headset2', status: 'offline' }];
  const fixture = createHarness(() => {}, { groups: { [name]: members }, devices });
  const count = fixture.groupControls['[data-deployment-count]'];
  const render = (deployment, first, second) => {
    devices[0].configuration_state = first;
    devices[1].configuration_state = second;
    fixture.broadcast({ assignments: { [name]: 'pkg' }, deployments: deployment ? { [name]: deployment } : {} });
    fixture.controller.renderGroup(name);
    return [count.textContent, count.dataset.state];
  };
  assert.deepEqual(render(null, applied, applied), ['Applied 0/2', '']);
  assert.deepEqual(render(d1, { ...applied, revision: 'r0' }, undefined), ['Applied 0/2', 'pending']);
  assert.deepEqual(render(d1, failed, undefined), ['Applied 0/2', 'pending']);
  assert.deepEqual(render(d1, failed, unsupported), ['Applied 0/2', 'failed']);
  assert.deepEqual(render(d1, failed, applied), ['Applied 1/2', 'pending']);
  assert.deepEqual(render(d1, applied, applied), ['Applied 2/2', 'success']);
  members.length = 0;
  assert.deepEqual(render(d1, applied, applied), ['Applied 0/0', '']);
});

test('Retry sends exactly the current device, package and revision and ignores repeat clicks in flight', async () => {
  const devices = [{ ...online, configuration_state: failed }];
  let finishRetry;
  const fixture = createHarness(({ method }) => method === 'GET' ? response(profile()) :
    new Promise(resolve => { finishRetry = resolve; }), { devices });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');
  const results = fixture.groupControls['[data-settings-results]'];
  assert.match(results.innerHTML, /Apply failed/);
  assert.match(results.innerHTML, /class="settings-result-actions"><span>Apply failed<\/span><button[^>]*>Retry</);
  const retry = fixture.groupClick('retry');
  fixture.groupClick('retry');
  assert.match(results.innerHTML, /aria-expanded="false"/);
  assert.equal(fixture.requests.filter(request => request.method === 'POST').length, 1);
  assert.deepEqual(fixture.requests.at(-1), {
    url: '/api/package-retry', method: 'POST',
    body: { device_id: 'headset', package_id: 'pkg', revision: 'r1' },
  });
  assert.match(results.innerHTML, /Retry requested/);
  devices[0].configuration_state = { ...failed, status: 'applying' };
  fixture.controller.renderGroup('The Lab');
  assert.doesNotMatch(results.innerHTML, /data-group-action="retry"/);
  finishRetry(response({ sent: true }));
  await retry;
  devices[0].configuration_state = { ...failed, package_id: 'pkg2' };
  fixture.controller.renderGroup('The Lab');
  assert.doesNotMatch(results.innerHTML, /WRITE_FAILED|Write failed|data-group-action="retry"/);
});

test('Retry keeps focus on the pending result action when its row updates', async () => {
  const devices = [{ ...online, configuration_state: failed }];
  let finishRetry;
  const fixture = createHarness(request => request.url === '/api/packages/pkg'
    ? response(profile()) : new Promise(resolve => { finishRetry = resolve; }), { devices });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');
  const results = fixture.groupControls['[data-settings-results]'];
  let html = '';
  let activeElement = null;
  let focusedAfterReplace = false;
  Object.defineProperty(results, 'innerHTML', {
    get() { return html; },
    set(value) { html = value; activeElement = null; },
  });
  results.querySelectorAll = selector => {
    if (selector === '[data-group-action="retry"]' && /data-group-action="retry"/.test(html)) {
      return [{ dataset: { deviceId: 'headset' }, focus(options) {
        activeElement = this;
        focusedAfterReplace = options.preventScroll === true;
      } }];
    }
    return [];
  };
  const originalDocument = Object.getOwnPropertyDescriptor(globalThis, 'document');
  Object.defineProperty(globalThis, 'document', {
    configurable: true,
    value: { get activeElement() { return activeElement; } },
  });
  try {
    activeElement = {
      dataset: { deviceId: 'headset' },
      matches(selector) { return selector === '[data-group-action="retry"]'; },
    };
    const handler = fixture.groupPanel.handlers.get('click');
    const retry = handler({ target: { closest: () => ({
      dataset: { groupAction: 'retry', deviceId: 'headset' }, disabled: false,
    }) } });

    assert.equal(focusedAfterReplace, true);
    assert.ok(activeElement);
    assert.match(results.innerHTML, /aria-disabled="true"/);
    devices[0].configuration_state = { ...failed, status: 'applying' };
    fixture.controller.renderGroup('The Lab');
    finishRetry(response({ sent: true }));
    await retry;
  } finally {
    if (originalDocument) Object.defineProperty(globalThis, 'document', originalDocument);
    else delete globalThis.document;
  }
});

test('deletion sends the loaded revision and displays a server reference conflict', async () => {
  let referenced = true;
  const fixture = createHarness(({ method }) => method === 'GET' ? response(profile()) :
    referenced ? response({ error: 'Configuration package is assigned to a group', code: 'package_assigned' }, 409) :
      response({ deleted: true }));
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');
  await fixture.editClick('delete');
  assert.deepEqual(fixture.requests.at(-1).body, { expected_revision: 'edit1' });
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /assigned to a group/);
  assert.equal(fixture.editorButtons.reload.hidden, true);
  referenced = false;
  await fixture.editClick('delete');
  assert.equal(fixture.requests.at(-1).method, 'DELETE');
  assert.doesNotMatch(fixture.packageList.innerHTML, /data-package-id="pkg"/);
  assert.match(fixture.packagePanel.innerHTML, /Select a configuration package/);
});

test('a stale delete revision requires reload before the latest package can be deleted', async () => {
  let latest = profile();
  const fixture = createHarness(({ method, body }) => {
    if (method === 'GET') return response(latest);
    if (body.expected_revision !== latest.edit_revision) {
      latest = profile({ editRevision: 'remote' });
      return response({ error: 'The package changed. Reload the package.', code: 'revision_conflict' }, 409);
    }
    return response({ deleted: true });
  });
  fixture.broadcast();
  await fixture.controller.showPackages('pkg');

  latest = profile({ editRevision: 'remote' });
  await fixture.editClick('delete');
  assert.match(fixture.editorControls['[data-settings-feedback]'].textContent, /The package changed/);
  assert.equal(fixture.editorButtons.reload.hidden, false);
  assert.equal(fixture.editorButtons.deploy.disabled, true);
  assert.deepEqual(fixture.requests.filter(({ method }) => method === 'DELETE').map(({ body }) => body), [
    { expected_revision: 'edit1' },
  ]);

  await fixture.editClick('reload');
  assert.equal(fixture.editorButtons.deploy.disabled, false);
  await fixture.editClick('delete');
  assert.deepEqual(fixture.requests.filter(({ method }) => method === 'DELETE').map(({ body }) => body), [
    { expected_revision: 'edit1' }, { expected_revision: 'remote' },
  ]);
  assert.doesNotMatch(fixture.packageList.innerHTML, /data-package-id="pkg"/);
});

test('editor sections are shared with group results for other packages', async () => {
  const fixture = createHarness(({ url }) => {
    if (url === '/api/packages') return response({ packages: [pkg, pkg2] });
    if (url === '/api/packages/pkg') {
      return response(profile({ itemSections: [{ ...sections[0], items: [
        { ...sections[0].items[0], label: 'Editor brightness' },
      ] }] }));
    }
    assert.fail('group results should reuse the editor sections');
  }, { groups: { 'The Lab': ['headset'] }, devices: [{ ...online, configuration_state: {
    package_id: 'pkg2', revision: 'r2', status: 'complete', results: { brightness: { status: 'applied', value: 60 } },
  } }] });

  fixture.broadcast({ assignments: { 'The Lab': 'pkg2' }, deployments: { 'The Lab': {
    package_id: 'pkg2', revision: 'r2', keys: ['brightness'],
  } } });
  await fixture.controller.showPackages('pkg');
  await new Promise(resolve => setImmediate(resolve));
  await new Promise(resolve => setImmediate(resolve));
  fixture.controller.renderGroup('The Lab');

  assert.match(fixture.groupControls['[data-settings-results]'].innerHTML, /Editor brightness/);
  assert.equal(fixture.requests.filter(request => request.url.startsWith('/api/packages/')).length, 1);
});

test('old section responses cannot replace schema after a server instance change', async () => {
  const pending = [];
  const fixture = createHarness(({ url }) => {
    if (url !== '/api/packages') assert.fail('unexpected package request');
    return new Promise(resolve => pending.push(resolve));
  }, { devices: [{ ...online, configuration_state: applied }] });
  fixture.broadcast({ assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));

  fixture.broadcast({ revision: 1, server_instance_id: 'server-b',
    assignments: { 'The Lab': 'pkg' }, deployments: { 'The Lab': d1 } });
  fixture.controller.renderGroup('The Lab');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(pending.length, 2);

  const namedSections = label => [{ ...sections[0], items: [
    { ...sections[0].items[0], label },
  ] }];
  pending[0](response({ packages: [pkg], sections: namedSections('Old server brightness') }));
  await new Promise(resolve => setImmediate(resolve));
  pending[1](response({ packages: [pkg], sections: namedSections('Current server brightness') }));
  await new Promise(resolve => setImmediate(resolve));

  const rendered = fixture.groupControls['[data-settings-results]'].innerHTML;
  assert.match(rendered, /Current server brightness/);
  assert.doesNotMatch(rendered, /Old server brightness/);
});
