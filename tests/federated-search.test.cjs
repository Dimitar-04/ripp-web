// Run after packaging the three sibling projects. See README.md.
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { spawn, execFile } = require('node:child_process');
const { once } = require('node:events');
const { DatabaseSync } = require('node:sqlite');
const fs = require('node:fs/promises');
const http = require('node:http');
const path = require('node:path');
const os = require('node:os');
const { setTimeout: delay } = require('node:timers/promises');
const { promisify } = require('node:util');

const root = path.resolve(__dirname, '../..');
const host = '127.0.0.1';
const backend = path.join(root, 'ripp-web/ripp-web-backend/target');
const frontend = path.join(root, 'ripp-web/ripp-web-frontend/public');
const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin/java') : 'java';
const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !k.startsWith('RIPP_')));
const children = [];
let work, web, alice, bob, empty, noTarget;
const legacyRipId = randomUUID();

function classpath(project) {
    const target = path.join(root, project, 'target');
    return [path.join(target, 'classes'), path.join(target, 'dependency/*')].join(path.delimiter);
}

async function listen(server) {
    server.listen(0, host);
    await once(server, 'listening');
    return 'http://' + host + ':' + server.address().port + '/';
}

async function eventually(probe, timeout = 10000, interval = 100) {
    const deadline = Date.now() + timeout;
    let error;
    do {
        try { return await probe(); } catch (e) { error = e; }
        await delay(interval);
    } while (Date.now() < deadline);
    throw error;
}

async function start(name, args, config, health, url) {
    if (!url) {
        const listener = http.createServer();
        url = await listen(listener);
        await new Promise(resolve => listener.close(resolve));
    }
    const cwd = path.join(work, name);
    await fs.mkdir(cwd, { recursive: true });
    // Keep local tracker settings out of the isolated federation.
    await fs.writeFile(path.join(cwd, 'ripp-demo.env'), 'RIPP_WEB_TRACKER_URL=\n');
    const child = spawn(java, ['--enable-native-access=ALL-UNNAMED', ...args], {
        cwd, windowsHide: true, env: { ...env, ...config(url, new URL(url).port) }
    });
    children.push(child);
    let log = '';
    for (const stream of [child.stdout, child.stderr]) stream.on('data', chunk => log += chunk);
    child.on('error', e => log += e.message);
    await eventually(async () => {
        try {
            const r = await fetch(url + health);
            assert.equal(r.status, 200);
        } catch (e) { throw new Error(name + ' startup failed: ' + e + '\n' + log); }
    }, 20000);
    return url;
}

function tracker(name) {
    return start(name, ['-cp', classpath('ripp-server'), 'mk.ripp.Main'], (url, port) => ({
        RIPP_TRACKER_BIND_HOST: host, RIPP_TRACKER_PORT: port,
        RIPP_CATALOGUE_URL: web, RIPP_TRACKER_PUBLIC_BASE_URL: url
    }), 'rips');
}

function startWeb(name, address) {
    return start(name, ['-jar', path.join(backend, 'ripp-web-backend-1.0-SNAPSHOT.jar')],
        (_, port) => ({ RIPP_WEB_BIND_HOST: host, RIPP_WEB_PORT: port,
            RIPP_WEB_DEMO_HOST: host, RIPP_WEB_FRONTEND_DIR: frontend,
            RIPP_WEB_DB_PATH: path.join(work, 'registry.db') }), 'health', address);
}

before(async () => {
    work = await fs.mkdtemp(path.join(os.tmpdir(), 'ripp-federated-'));
    web = await startWeb('web');
    empty = await catalogue('missing');
    noTarget = await json(web + 'api/catalogue/seed');
    const trackerData = path.join(work, 'alice', 'data');
    await fs.mkdir(trackerData, { recursive: true });
    const legacy = new DatabaseSync(path.join(trackerData, 'ripp.db'));
    try {
        legacy.exec(`
            CREATE TABLE rips (
                id TEXT PRIMARY KEY, file_name TEXT NOT NULL, chunk_size INTEGER NOT NULL,
                file_size INTEGER NOT NULL, chunk_hashes BLOB NOT NULL
            )
        `);
        legacy.prepare("INSERT INTO rips VALUES (?, ?, 2, 0, X'')").run(legacyRipId, 'legacy-example.txt');
    } finally {
        legacy.close();
    }
    alice = await tracker('alice');
    bob = await tracker('bob');
    await eventually(async () => assert.equal((await catalogue('missing')).responding, 2));
});

after(async () => {
    await Promise.all(children.map(async child => {
        if (child.exitCode !== null || child.signalCode !== null || !child.pid) return;
        const exited = once(child, 'exit');
        child.kill();
        await exited;
    }));
    if (work) await fs.rm(work, { recursive: true, force: true, maxRetries: 5 });
});

function post(url, body) {
    return fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body), signal: AbortSignal.timeout(8000) });
}

async function json(url) {
    const response = await fetch(url, { signal: AbortSignal.timeout(8000) });
    assert.equal(response.status, 200, url);
    return response.json();
}

const catalogue = q => json(web + 'api/catalogue/rips?q=' + encodeURIComponent(q));
const search = (base, q) => json(base + 'rips/search?q=' + encodeURIComponent(q));
const detail = row => web + 'api/catalogue/rips/' + row.trackerId + '/' + row.ripId;

async function publish(base, fileName, ripName) {
    const hash = Buffer.alloc(32, 17).toString('base64');
    const response = await post(base + 'rips/create', {
        fileName, ripName, fileSize: 3, chunkSize: 2, chunkHashes: [hash, hash]
    });
    assert.equal(response.status, 201);
    return (await response.json()).id;
}

async function announce(t, base, rips) {
    const peer = new WebSocket(base.replace('http:', 'ws:') + 'ws');
    t.after(() => peer.close());
    await once(peer, 'open', { signal: AbortSignal.timeout(4000) });
    peer.send(JSON.stringify({ type: 'announce', rips }));
    return peer;
}

test('empty registry, then two independent tracker startup registrations', async () => {
    assert.equal(noTarget.trackerId, null);
    assert.equal(noTarget.trackerBaseUrl, null);
    const target = await json(web + 'api/catalogue/seed');
    assert.ok([alice, bob].includes(target.trackerBaseUrl));
    assert.match(target.trackerId, /^[a-z0-9-]+$/);
    assert.deepEqual(empty, { enabled: 0, responding: 0, items: [] });
    await eventually(async () => assert.deepEqual(await catalogue('missing'),
        { enabled: 2, responding: 2, items: [] }));
    assert.equal((await post(web + 'api/tracker/events', {})).status, 404);
    assert.equal((await fetch(alice + 'api/registration/proof')).status, 404);
});

test('rip names survive tracker storage and are searchable alongside the filename', async () => {
    const original = 'lecture_02_final.mp4';
    const name = 'Втора лекција';
    const id = await publish(alice, original, '  ' + name + '  ');
    const plain = await publish(alice, 'unnamed-lecture.txt', '   ');
    for (const query of ['ВТОРА лекција', '02_final', 'Втора final', id]) {
        const { items } = await catalogue(query);
        assert.equal(items.length, 1, query);
        const [row] = items;
        assert.equal(row.ripId, id);
        assert.equal(row.ripName, name);
        assert.equal(row.fileName, original);
        assert.equal((await json(detail(row))).ripName, name);
    }
    for (const [ripId, fileName] of [[plain, 'unnamed-lecture.txt'], [legacyRipId, 'legacy-example.txt']]) {
        const { items: [row] } = await catalogue(fileName);
        assert.equal(row.ripId, ripId);
        assert.equal(row.fileName, fileName);
        assert.equal(row.ripName, undefined);
        assert.equal((await json(detail(row))).ripName, undefined);
    }
    const metadata = await json(alice + 'rips/' + id);
    assert.equal(metadata.fileName, original);
    assert.equal(metadata.ripName, undefined);
    assert.ok((await json(alice + 'rips')).every(rip => rip.ripName === undefined));
    for (const invalid of ['a'.repeat(121), 'two\nlines']) {
        const response = await post(alice + 'rips/create', {
            fileName: 'invalid.txt', ripName: invalid, fileSize: 0, chunkSize: 1, chunkHashes: []
        });
        assert.equal(response.status, 400);
    }
});

test('reject invalid queries on both HTTP APIs', async () => {
    for (const api of [alice + 'rips/search', web + 'api/catalogue/rips']) {
        for (const q of ['', '   ', '---', 'x'.repeat(257)]) {
            assert.equal((await fetch(api + '?q=' + encodeURIComponent(q))).status, 400);
        }
    }
});

test('identical publications stay independent through announce and disconnect', async t => {
    const name = 'Ubuntu-24_LTS.iso';
    const [a, b] = await Promise.all([publish(alice, name), publish(alice, name)]);
    assert.notEqual(a, b);
    const peer = await announce(t, alice, [a, b]);
    await announce(t, alice, [a]);
    await eventually(async () => {
        const rows = await search(alice, '24 ubun');
        assert.deepEqual(rows.map(r => [r.ripId, r.seederCount]), [[a, 2], [b, 1]]);
    });
    const [row] = await search(alice, a.toUpperCase());
    assert.deepEqual(row, { ripId: a, fileName: name, fileSize: 3, chunkSize: 2, chunkCount: 2, seederCount: 2 });
    assert.equal((await json(alice + 'rips/' + a)).chunkHashes.length, 2);
    peer.close();
    await eventually(async () => assert.deepEqual((await search(alice, 'ubuntu')).map(r => r.seederCount), [1, 0]));
});

test('partial peers remain discoverable without inflating catalogue seeder counts', async t => {
    const name = 'swarm-' + randomUUID();
    const id = await publish(alice, name);
    const socket = new WebSocket(alice.replace('http:', 'ws:') + 'ws');
    t.after(() => socket.close());
    await once(socket, 'open', { signal: AbortSignal.timeout(4000) });
    async function update(complete, partial) {
        const reply = once(socket, 'message', {signal: AbortSignal.timeout(4000)});
        socket.send(JSON.stringify({type:'swarm', complete, partial}));
        return JSON.parse((await reply)[0].data);
    }
    const {peerId, accepted} = await update([], [id]);
    assert.deepEqual(accepted, [id]);
    const url = alice + 'rips/' + id;
    assert.deepEqual(await json(url + '/peers'), [{id:peerId, complete:false, version:2}]);
    assert.deepEqual(await json(url + '/seeders'), []);
    assert.equal((await catalogue(name)).items[0].seederCount, 0);
    assert.equal((await update([id], [id])).type, 'error');
    assert.equal((await json(url + '/peers'))[0].complete, false);
    assert.equal((await update([id], [])).peerId, peerId);
    assert.deepEqual(await json(url + '/seeders'), [peerId]);
    assert.equal((await catalogue(name)).items[0].seederCount, 1);
    socket.close();
    await eventually(async () => assert.deepEqual(await json(url + '/peers'), []));
});

test('Unicode normalization and all-term matching preserve original names', async () => {
    const name = 'Пример_Café-２４.pdf';
    await publish(bob, name);
    assert.deepEqual((await catalogue('24 ПРИМ cafe\u0301')).items.map(r => r.fileName), [name]);
    assert.deepEqual((await catalogue('пример nonexistent')).items, []);
});

test('global top 25 uses live counts before limiting, even for older rips', async t => {
    const names = Array.from({ length: 30 }, (_, i) => 'Ranked-' + String(i).padStart(2, '0'));
    const original = await publish(alice, 'Ranked-99');
    for (const name of names) await publish(alice, name);
    const other = await publish(bob, 'Ranked-99');
    await announce(t, bob, [other]);
    await announce(t, alice, [original]);
    await announce(t, alice, [original]);
    await eventually(async () => {
        const rows = (await catalogue('ranked')).items;
        assert.equal(rows.length, 25);
        assert.deepEqual(rows.slice(0, 2).map(r => [r.ripId, r.seederCount]), [[original, 2], [other, 1]]);
        assert.deepEqual(rows.slice(2).map(r => r.fileName), names.slice(0, 23));
    });
    assert.equal((await search(alice, 'ranked')).length, 25);
});

test('browser renders rip names and filenames as text and hands the selected tracker to the desktop client', async t => {
    const { chromium } = require('playwright');
    const browser = await chromium.launch({ channel: process.env.RIPP_BROWSER, headless: true });
    t.after(() => browser.close());
    const page = await browser.newPage();
    page.setDefaultTimeout(5000);
    const requests = [];
    page.on('request', request => {
        if (request.url().includes('/api/')) requests.push(request.url());
    });
    const name = 'Handoff sample.iso';
    await publish(alice, name);
    const ripName = 'Handoff <em>named rip</em>';
    const selected = await publish(bob, name, ripName);
    await publish(alice, 'Handoff <em>unsafe</em>.iso');
    await page.goto(web);
    assert.equal(await page.getAttribute('#seed', 'href'), 'ripp://seed');
    assert.ok(await page.isVisible('#seed'));
    await page.fill('#search', 'Handoff');
    assert.deepEqual(requests, []);
    await page.click('button[type=submit]');
    await page.waitForSelector('#results');
    assert.equal(await page.locator('#rips tr').count(), 3);
    assert.equal(await page.locator('#rips em').count(), 0);
    assert.match(await page.textContent('#rips'), /<em>unsafe<\/em>/);
    assert.equal(requests.length, 1);
    const link = page.locator('#rips a[href*="' + selected + '"]');
    assert.equal(await link.textContent(), ripName);
    const id = new URL(await link.getAttribute('href'), web).searchParams.get('trackerId');
    await link.click();
    await page.waitForSelector('#open-in-ripp');
    assert.equal(await page.textContent('h1'), ripName);
    assert.equal(await page.locator('h1 em').count(), 0);
    assert.equal(await page.textContent('#file-name'), name);
    assert.ok(await page.isVisible('#file-name'));
    assert.equal(await page.textContent('#tracker-id'), bob);
    const ripUrl = bob + 'rip/' + selected;
    assert.equal(await page.inputValue('#rip-id'), ripUrl);
    const uri = await page.getAttribute('#open-in-ripp', 'href');
    assert.equal(uri, 'ripp://download?' + new URLSearchParams({url: ripUrl}));
    assert.equal(requests.length, 2);
    const cp = classpath('ripp-client');
    await promisify(execFile)(path.join(path.dirname(java), 'javac'), [
        '-cp', cp, '-d', work, path.join(__dirname, 'DownloadHandoffSmoke.java')
    ]);
    const { stdout } = await promisify(execFile)(java, [
        '-cp', work + path.delimiter + cp, 'mk.ripp.desktop.DownloadHandoffSmoke', uri, ripUrl
    ], { env, cwd: work, windowsHide: true, timeout: 15000 });
    assert.equal(stdout.trim(), '3');
    assert.equal((await fetch(detail({ trackerId: id, ripId: randomUUID() }))).status, 404);
    await page.goto(web + '?q=unmatchedterm');
    await page.getByText(/No matches on responding trackers/).waitFor();
    // Check fallback guidance without invoking the user's registered protocol handler.
    await page.locator('#seed').evaluate(a => a.addEventListener('click', event => event.preventDefault()));
    await page.click('#seed');
    assert.ok(await page.isVisible('#seed-help'));

    for (const [responding, enabled, message] of [
        [0, 0, /No trackers have registered/],
        [0, 2, /No trackers are available/],
        [1, 2, /Partial results. Results from 1 of 2 trackers/]
    ]) {
        await page.route('**/api/catalogue/rips?*', route =>
            route.fulfill({ json: { responding, enabled, items: [] } }), { times: 1 });
        await page.reload();
        await page.getByText(message).waitFor();
    }
});

async function source(t, respond) {
    const state = { calls: [], proof: randomUUID() };
    const server = http.createServer((req, res) => {
        const url = new URL(req.url, state.url);
        if (url.pathname === '/api/registration/proof') return res.end(state.proof);
        if (url.pathname !== '/rips/search') return res.writeHead(404).end();
        state.calls.push(url.searchParams.get('q'));
        respond(res, state);
    });
    state.url = await listen(server);
    t.after(async () => {
        const closed = once(server, 'close');
        server.close();
        server.closeAllConnections();
        await closed;
    });
    state.register = async () => {
        state.proof = randomUUID();
        const response = await post(web + 'api/tracker/register', { baseUrl: state.url, proof: state.proof });
        assert.equal(response.status, 200);
        return (await response.json()).trackerId;
    };
    return state;
}

test('registration checks proof, canonical address, callback size, and private destination rules', async t => {
    const fake = await source(t, res => res.end('[]'));
    const register = (baseUrl, proof) => post(web + 'api/tracker/register', { baseUrl, proof });
    assert.equal((await register(fake.url, randomUUID())).status, 403);
    fake.proof = 'x'.repeat(65);
    assert.equal((await register(fake.url, randomUUID())).status, 403);
    assert.equal((await register('http://127.0.0.2:7070/', randomUUID())).status, 400);
    assert.equal((await catalogue('none')).enabled, 2);
    const id = await fake.register();
    fake.proof = randomUUID();
    const renewed = await register(fake.url.slice(0, -1), fake.proof);
    assert.equal((await renewed.json()).trackerId, id);
    assert.equal((await catalogue('none')).enabled, 3);
});

test('CLI seeding ignores saved IDs from a different tracker and downloads honor the requested filename', async () => {
    const cwd = path.join(work, 'cli-seeder');
    const folder = path.join(cwd, 'files');
    await fs.mkdir(folder, { recursive: true });
    await fs.writeFile(path.join(folder, 'sample.pdf'), 'sample');
    for (const base of [alice, bob]) {
        const child = spawn(java, ['--enable-native-access=ALL-UNNAMED', '-cp', classpath('ripp-client'),
            'mk.ripp.Main', '--cli'], { cwd, windowsHide: true,
            env: { ...env, RIPP_TRACKER_BASE_URL: base, RIPP_CLIENT_SEED_DIR: folder } });
        children.push(child);
        let output = '';
        for (const stream of [child.stdout, child.stderr]) stream.on('data', chunk => output += chunk);
        child.stdin.write('1\n0\nCLI sample title\n');
        const id = await eventually(async () => {
            const match = output.match(/Rip ID ([0-9a-f-]+)/);
            assert.ok(match, output);
            assert.equal((await json(base + 'rips/' + match[1] + '/seeders')).length, 1, output);
            return match[1];
        });
        assert.equal((await search(base, 'CLI sample title')).find(row => row.ripId === id)?.fileName, 'sample.pdf');
        if (base === alice) {
            const leecher = path.join(work, 'cli-leecher');
            const destination = path.join(leecher, 'Desktop');
            await fs.mkdir(destination, { recursive: true });
            await fs.writeFile(path.join(destination, 'sample.pdf'), 'original is in use');
            const downloader = spawn(java, [
                '--enable-native-access=ALL-UNNAMED', '-Duser.home=' + leecher, '-cp', classpath('ripp-client'),
                'mk.ripp.Main', '--cli', 'download'
            ], { cwd: leecher, windowsHide: true, env: { ...env, RIPP_TRACKER_BASE_URL: base } });
            children.push(downloader);
            let downloadOutput = '';
            for (const stream of [downloader.stdout, downloader.stderr]) stream.on('data', chunk => downloadOutput += chunk);
            downloader.stdin.write(id + '\n\ncli-copy.pdf\n');
            await eventually(async () => {
                assert.match(downloadOutput, /Save as \[sample\.pdf\]/);
                assert.match(downloadOutput, /A file already exists at .*sample\.pdf/);
                assert.match(downloadOutput, /Seeding cli-copy\.pdf/);
            });
            assert.equal(await fs.readFile(path.join(destination, 'cli-copy.pdf'), 'utf8'), 'sample');
            assert.equal(await fs.readFile(path.join(destination, 'sample.pdf'), 'utf8'), 'original is in use');
            const leecherExit = once(downloader, 'exit');
            downloader.stdin.end('\n');
            assert.equal((await leecherExit)[0], 0, downloadOutput);
        }
        const exited = once(child, 'exit');
        child.stdin.end('\n3\n');
        assert.equal((await exited)[0], 0, output);
        assert.doesNotMatch(output, /Rip not found/);
        await eventually(async () => assert.deepEqual(await json(base + 'rips/' + id + '/seeders'), []));
    }
});

test('desktop seed, catalogue handoff, download and stop', { skip: !process.env.RIPP_SWING_TEST }, async () => {
    const run = promisify(execFile);
    const javac = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin/javac') : 'javac';
    const cp = classpath('ripp-client');
    await run(javac, ['-cp', cp, '-d', work, path.join(__dirname, 'SeedWindowSmoke.java')]);
    await run(java, ['--enable-native-access=ALL-UNNAMED', '-Dripp.catalogueBaseUrl=' + web,
        '-Duser.home=' + work, '-cp', work + path.delimiter + cp, 'mk.ripp.handoff.SeedWindowSmoke'],
        { cwd: work, env: { ...env, LOCALAPPDATA: work, RIPP_TRACKER_BASE_URL: alice },
            timeout: 75000, windowsHide: true });
});

test('parallel sources with identical UUIDs stay separate and use the selected details endpoint', async t => {
    const ripId = randomUUID();
    const waiting = [];
    function answer(res, state) {
        const row = { ripId, fileName: 'collision', fileSize: 1, chunkSize: 1, chunkCount: 1, seederCount: 3 };
        if (state.calls.length > 1) return res.end(JSON.stringify([row]));
        // Neither first request can finish until the other is in flight.
        waiting.push(res);
        if (waiting.length === 2) waiting.forEach(r => r.end(JSON.stringify([row])));
    }
    const left = await source(t, answer);
    const right = await source(t, answer);
    const ids = [await left.register(), await right.register()];
    const { items } = await catalogue('collision');
    assert.deepEqual(items.map(row => row.trackerId), [...ids].sort());
    assert.deepEqual(items.map(row => row.seederCount), [3, 3]);
    const selected = items.find(row => row.trackerId === ids[1]);
    assert.equal((await json(detail(selected))).trackerBaseUrl, right.url);
    assert.deepEqual(left.calls, ['collision']);
    assert.deepEqual(right.calls, ['collision', ripId]);
    assert.equal((await fetch(detail({ ...selected, ripId: randomUUID() }))).status, 502);
});

test('malformed, oversized, redirected and stalled searches leave partial results and enter cooldown', async t => {
    const valid = await publish(alice, 'survivor.iso');
    const sources = [];
    for (const answer of [
        res => res.end('[{"seederCount":-1}]'),
        res => res.end('[]' + ' '.repeat(65536)),
        res => res.writeHead(302, { Location: bob + 'rips/search?q=survivor' }).end(),
        () => {} // Deliberately leave one request unanswered.
    ]) {
        const fake = await source(t, answer);
        fake.id = await fake.register();
        sources.push(fake);
    }
    const started = Date.now();
    const result = await catalogue('survivor');
    assert.ok(Date.now() - started < 5000, 'search exceeded its deadline plus scheduling margin');
    assert.equal(result.responding, 2);
    assert.ok(result.enabled > result.responding);
    assert.deepEqual(result.items.map(r => r.ripId), [valid]);
    for (const fake of sources) assert.equal(await fake.register(), fake.id);
    assert.equal((await catalogue('survivor')).responding, 2);
    for (const fake of sources) {
        assert.deepEqual(fake.calls, ['survivor']);
        assert.equal((await fetch(detail({ trackerId: fake.id, ripId: valid }))).status, 503);
    }
});

test('after a catalogue restart both trackers renew automatically with stable IDs', { timeout: 95000 }, async () => {
    const rip = await publish(alice, 'refresh.iso');
    const [beforeRestart] = (await catalogue(rip)).items;
    assert.equal(beforeRestart.ripId, rip);
    const original = children[0];
    const exited = once(original, 'exit');
    original.kill();
    await exited;
    await startWeb('restarted-web', web);
    // Poll across the actual scheduler interval. RegistryTest covers the pre-refresh state.
    await eventually(async () => {
        const result = await catalogue(rip);
        assert.equal(result.responding, 2);
        assert.deepEqual(result.items, [beforeRestart]);
    }, 80000, 1000);
});
