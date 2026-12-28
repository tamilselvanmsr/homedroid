'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const load = () => import('../tools/catalog-updates.mjs');
const D = c => 'sha256:' + c.repeat(64);

test('image names parse with registries, Docker Hub short names and digests', async () => {
  const {parseRef} = await load();
  assert.deepEqual(parseRef(`ghcr.io/a/b:v1.2.3@${D('a')}`), {registry: 'ghcr.io', repo: 'a/b', tag: 'v1.2.3', digest: D('a')});
  assert.deepEqual(parseRef('mariadb:11.4.8'), {registry: 'registry-1.docker.io', repo: 'library/mariadb', tag: '11.4.8', digest: null});
  assert.equal(parseRef('n8nio/n8n:3.4.5').repo, 'n8nio/n8n');
  assert.equal(parseRef(`ghcr.io/a/b@${D('a')}`).tag, null);
});

test('only tags written the same way count, and a new major is kept apart', async () => {
  const {newest} = await load();
  const tags = ['v3.2.4', 'v3.10.0', 'v3.9.9', 'v4.0.1', 'v4.0.0-rc.1', '5.0.0', 'v3', 'latest', 'v3.99.0-debug'];
  assert.deepEqual(newest('v3.2.4', tags), {same: 'v3.10.0', major: 'v4.0.1'});
  assert.deepEqual(newest('5.0.10-minimal', ['5.0.11', '5.1.0-minimal', '6.0.0-minimal']), {same: '5.1.0-minimal', major: '6.0.0-minimal'});
  assert.deepEqual(newest('11.4.8', ['11.4.9', '11.8.1', '12.0.1'], {patchOnly: true}), {same: '11.4.9', major: null});
  assert.deepEqual(newest('14-vectorchord0.4.3', ['15-vectorchord0.4.3']), {same: null, major: null});
});

const catalog = JSON.stringify([
  {name: 'Photos', arches: ['arm64', 'amd64'], images: {server: `ghcr.io/x/photos:v1.0.0@${D('1')}`, db: `mariadb:11.4.8@${D('2')}`}},
  {name: 'Digest only', images: {server: `ghcr.io/x/d@${D('3')}`}},
  {name: 'No images'},
]);
const client = (arches = ['arm64', 'amd64']) => ({
  tags: async r => r.repo === 'x/photos' ? ['v1.0.1', 'v2.0.0'] : ['11.8.0'],
  image: async (r, tag) => ({digest: D(tag === 'v2.0.0' ? 'f' : 'e'), arches}),
});

test('an update is pinned with its digest; a major one only on request', async () => {
  const {check, report} = await load();
  const minor = await check(catalog, client());
  assert.ok(minor.text.includes(`photos:v1.0.1@${D('e')}`));
  assert.ok(minor.text.includes(`mariadb:11.4.8@${D('2')}`), 'a database stays on its release line');
  assert.match(report(minor.rows), /\| Photos \| x\/photos \| v1\.0\.0 \| v1\.0\.1 \| v2\.0\.0 \|/);
  assert.match(report(minor.rows), /pinned by digest/);
  assert.ok((await check(catalog, client(), {majors: true})).text.includes(`photos:v2.0.0@${D('f')}`));
});

test('a version without an image for a supported CPU, or an unreachable registry, changes nothing', async () => {
  const {check} = await load();
  const noArm = await check(catalog, client(['amd64']));
  assert.equal(noArm.text, catalog); assert.match(noArm.rows[0].note, /no arm64/);
  const down = await check(catalog, {tags: async () => { throw new Error('HTTP 503'); }});
  assert.equal(down.text, catalog); assert.match(down.rows[0].note, /HTTP 503/);
});

test('the client signs in anonymously and follows pages on the same host only', async () => {
  const {registry, parseRef} = await load();
  const seen = [];
  const res = (status, body, headers = {}) => ({status, ok: status < 300, headers: new Headers(headers), json: async () => body});
  const make = next => registry(async (url, o = {}) => {
    seen.push(url);
    if (url.startsWith('https://auth.test/')) return res(200, {token: 't'});
    if (!o.headers.Authorization) return res(401, {}, {'www-authenticate': 'Bearer realm="https://auth.test/token",service="reg"'});
    return url.includes('last=') ? res(200, {tags: ['b']}) : res(200, {tags: ['a']}, {link: `<${next}>; rel="next"`});
  });
  assert.deepEqual(await make('/v2/x/y/tags/list?last=a').tags(parseRef('ghcr.io/x/y:1.0')), ['a', 'b']);
  assert.ok(seen.some(u => u.includes('scope=repository%3Ax%2Fy%3Apull')));
  await assert.rejects(make('https://evil.test/v2/x/y/tags/list').tags(parseRef('ghcr.io/x/y:1.0')), /another host/);
});

test('every catalog image is pinned by digest', () => {
  for (const app of JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'))) {
    for (const image of Object.values(app.images || {})) assert.match(image, /@sha256:[0-9a-f]{64}$/, app.id);
  }
});
