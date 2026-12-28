#!/usr/bin/env node
// Finds newer container images for the app library (app/src/main/assets/apps.json).
//
//   node tools/catalog-updates.mjs            report only
//   node tools/catalog-updates.mjs --write    also pin new versions of the same major
//   node tools/catalog-updates.mjs --write --majors   ...and new major versions (read their notes first)
//
// Every image is pinned as tag@digest, so a module only gets a new version when this file changes
// and a new Homedroid ships. A change here still needs a look at the project's release notes and a
// try on a phone. Images pinned by digest alone have no version to compare and are listed as such.
import {appendFileSync, readFileSync, writeFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';

const CATALOG = fileURLToPath(new URL('../app/src/main/assets/apps.json', import.meta.url));
const INDEX = 'application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json';
// Their data folder belongs to one release line; moving it needs a dump or an upgrade step.
const DATABASES = /(^|\/)(postgres|mariadb|mysql|mongo)$/;

/** "ghcr.io/a/b:v1.2.3@sha256:…" as {registry, repo, tag, digest}; Docker Hub names get their long form. */
export function parseRef(ref) {
  const [name, digest = null] = ref.split('@');
  const m = /^(.*?)(?::([^/:]+))?$/.exec(name);
  const parts = m[1].split('/');
  const hosted = parts.length > 1 && /[.:]/.test(parts[0]);
  const registry = hosted ? parts.shift() : 'registry-1.docker.io';
  return {registry, repo: !hosted && parts.length === 1 ? `library/${parts[0]}` : parts.join('/'), tag: m[2] || null, digest};
}

const shape = tag => {
  const m = /^(v?)(\d+(?:\.\d+)+)(.*)$/.exec(tag);
  return m && {prefix: m[1], numbers: m[2].split('.').map(Number), suffix: m[3]};
};
const compare = (a, b) => { for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return a[i] - b[i]; return 0; };

/** The newest tags written like [tag] (same prefix, number of parts and suffix): within its major version, and beyond it. */
export function newest(tag, tags, {patchOnly = false} = {}) {
  const from = shape(tag), out = {same: null, major: null};
  if (!from) return out;
  const best = {};
  for (const t of tags) {
    const s = shape(t);
    if (!s || s.prefix !== from.prefix || s.suffix !== from.suffix || s.numbers.length !== from.numbers.length || compare(s.numbers, from.numbers) <= 0) continue;
    if (patchOnly && (s.numbers[0] !== from.numbers[0] || s.numbers[1] !== from.numbers[1])) continue;
    const kind = s.numbers[0] === from.numbers[0] ? 'same' : 'major';
    if (!best[kind] || compare(s.numbers, best[kind]) > 0) { best[kind] = s.numbers; out[kind] = t; }
  }
  return out;
}

/** Minimal registry client: anonymous pull tokens, as any `docker pull` of a public image uses. */
export function registry(fetcher = fetch) {
  const tokens = new Map();
  async function get(ref, path, headers = {}) {
    const key = `${ref.registry}/${ref.repo}`, url = path.startsWith('http') ? path : `https://${ref.registry}/v2/${ref.repo}/${path}`;
    const send = () => fetcher(url, {headers: {...headers, ...(tokens.has(key) ? {Authorization: `Bearer ${tokens.get(key)}`} : {})}, signal: AbortSignal.timeout(30_000)});
    let res = await send();
    if (res.status === 401 && !tokens.has(key)) {
      const ask = Object.fromEntries([...(res.headers.get('www-authenticate') || '').matchAll(/(\w+)="([^"]*)"/g)].map(m => [m[1], m[2]]));
      if (!ask.realm?.startsWith('https://')) throw new Error(`${key}: no way to sign in`);
      const auth = await fetcher(`${ask.realm}?service=${encodeURIComponent(ask.service || '')}&scope=${encodeURIComponent(`repository:${ref.repo}:pull`)}`, {signal: AbortSignal.timeout(30_000)});
      const body = await auth.json();
      tokens.set(key, body.token || body.access_token);
      res = await send();
    }
    if (!res.ok) throw new Error(`${key}: HTTP ${res.status}`);
    return res;
  }
  return {
    async tags(ref) {
      const all = [];
      let path = 'tags/list?n=1000';
      for (let page = 0; path && page < 100; page++) {
        const res = await get(ref, path);
        all.push(...((await res.json()).tags || []));
        const next = /<([^>]+)>;\s*rel="?next"?/.exec(res.headers.get('link') || '')?.[1];
        path = next ? new URL(next, `https://${ref.registry}`).href : null;
        if (path && new URL(path).host !== ref.registry) throw new Error(`${ref.repo}: the tag list continues on another host`);
      }
      return all;
    },
    /** The digest of [tag] and the CPU types it has. */
    async image(ref, tag) {
      const res = await get(ref, `manifests/${tag}`, {Accept: INDEX});
      const digest = res.headers.get('docker-content-digest');
      if (!/^sha256:[0-9a-f]{64}$/.test(digest || '')) throw new Error(`${ref.repo}:${tag}: no digest`);
      return {digest, arches: ((await res.json()).manifests || []).filter(m => m.platform?.os === 'linux').map(m => m.platform.architecture)};
    },
  };
}

/** Checks every image; returns the rows and the catalog text with the chosen updates pinned. */
export async function check(text, client, {majors = false} = {}) {
  const jobs = JSON.parse(text).flatMap(app => Object.values(app.images || {}).map(image => ({app, image})));
  const rows = await Promise.all(jobs.map(async ({app, image}) => {
    const ref = parseRef(image), row = {app: app.name, image, current: ref.tag, update: null, major: null, pin: null, note: ''};
    if (!ref.tag) return {...row, note: 'pinned by digest, no version to compare'};
    if (!shape(ref.tag)) return {...row, note: 'version not comparable, check by hand'};
    try {
      const found = newest(ref.tag, await client.tags(ref), {patchOnly: DATABASES.test(ref.repo)});
      Object.assign(row, {update: found.same, major: found.major});
      const to = majors && found.major || found.same;
      if (to) {
        const {digest, arches} = await client.image(ref, to);
        const missing = (app.arches || ['arm64']).filter(a => !arches.includes(a));
        if (missing.length) row.note = `${to} has no ${missing.join(', ')} image`;
        else row.pin = `${image.split('@')[0].slice(0, -ref.tag.length)}${to}@${digest}`;
      }
    } catch (e) { row.note = `couldn't check: ${e.message}`; }
    return row;
  }));
  let out = text;
  for (const r of rows) if (r.pin) out = out.replaceAll(`"${r.image}"`, `"${r.pin}"`);
  return {rows, text: out};
}

export function report(rows) {
  return ['| Module | Image | Pinned | Update | New major version | Note |', '| --- | --- | --- | --- | --- | --- |',
    ...rows.map(r => `| ${r.app} | ${parseRef(r.image).repo} | ${r.current || '–'} | ${r.update || '–'} | ${r.major || '–'} | ${r.note} |`)].join('\n');
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const text = readFileSync(CATALOG, 'utf8');
  const result = await check(text, registry(), {majors: process.argv.includes('--majors')});
  const table = report(result.rows);
  console.log(table);
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, `## App library images\n\n${table}\n`);
  if (process.argv.includes('--write') && result.text !== text) { writeFileSync(CATALOG, result.text); console.log('\napps.json updated; read each project\'s release notes before you ship it.'); }
}
