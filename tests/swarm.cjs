// Run after packaging the client and tracker. No external Node dependencies.
const {spawn, execFileSync} = require('node:child_process');
const fs = require('node:fs');
const {once} = require('node:events');
const {createServer} = require('node:net');
const {setTimeout: sleep} = require('node:timers/promises');
const path = require('node:path');
const assert = require('node:assert/strict');
const {createInterface} = require('node:readline');

const root = path.resolve(__dirname, '../..');
const client = path.join(root, 'ripp-client/target');
const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'ripp-swarm-'));
const cp = [tmp, path.join(client, process.env.CLIENT_CLASSES || 'classes'),
    path.join(client, 'dependency/*')].join(path.delimiter);
const baseline = process.env.BASELINE === '1';

async function trial(i) {
    const dir = path.join(tmp, 'trial-' + i);
    fs.mkdirSync(dir);
    const listener = createServer().listen(0, '127.0.0.1');
    await once(listener, 'listening');
    const port = listener.address().port;
    listener.close();
    await once(listener, 'close');
    const url = 'http://127.0.0.1:' + port;
    fs.writeFileSync(path.join(dir, 'ripp-demo.env'), 'RIPP_TRACKER_BIND_HOST=127.0.0.1\nRIPP_TRACKER_PORT=' + port);
    const children = [];
    let originBytes = 0, peerBytes = 0, retries = 0, peak = 0;
    const byRoute = {};
    function run(name, args) {
        const cwd = path.join(dir, name);
        fs.mkdirSync(cwd);
        const child = spawn('java', ['--enable-native-access=ALL-UNNAMED', '-Dripp.hostOnly=true',
            '-Dripp.transferTrace=true', ...args], {cwd, env:{...process.env, LOCALAPPDATA:cwd}, windowsHide:true});
        children.push(child);
        child.done = once(child, 'close');
        child.lines = createInterface({input:child.stdout});
        child.errors = '';
        child.stderr.on('data', b => child.errors = (child.errors + b).slice(-3000));
        child.lines.on('line', line => {
            const [type, id, seq, bytes] = line.split(' ');
            if (type === 'COMPLETE') child.complete = true;
            if (type === 'RETRY') retries++;
            if (type === 'OUTSTANDING') peak = Math.max(peak, Number(id));
            if (type !== 'SENT') return;
            const route = name + '->' + id;
            byRoute[route] = (byRoute[route] || 0) + Number(bytes);
            if (name === 'origin') originBytes += Number(bytes);
            else if (!child.complete) peerBytes += Number(bytes);
        });
        return child;
    }
    async function waitFor(check) {
        for (let n=0; n<900; n++) {
            for (const c of children) if (c.exitCode) throw Error(c.errors);
            if (await check()) return;
            await sleep(100);
        }
        throw Error('Timeout ' + children.map(c => c.errors).join('\n'));
    }
    try {
        const server = process.env.SERVER_JAR || 'ripp-server-1.0.0.jar';
        fs.copyFileSync(path.join(root, 'ripp-server/target', server), path.join(dir,'tracker.jar'));
        run('tracker',['-jar', '../tracker.jar']);
        await waitFor(() => fetch(url+'/rips').then(r=>r.ok).catch(()=>false));
        const peer = ['-cp', cp, 'mk.ripp.desktop.SwarmPeer', url];
        const origin = run('origin',[...peer,'origin']);
        let id;
        origin.lines.on('line', line => { if (line.startsWith('READY ')) id = line.split(' ')[1]; });
        await waitFor(async () => id && (await (await fetch(url+'/rips/'+id+'/seeders')).json()).length === 1);
        const start = Date.now();
        const peers = ['a','b','c'].map(name => run(name,[...peer,id]));
        await waitFor(() => peers.every(c=>c.exitCode === 0));
        const elapsed = Date.now()-start;
        const bytes = fs.readFileSync(path.join(dir,'origin/payload.bin'));
        for (const name of ['a','b','c']) assert.ok(fs.readFileSync(path.join(dir,name,'payload.bin')).equals(bytes));
        console.log(JSON.stringify({trial:i,originBytes,peerBytes,ratio:originBytes/bytes.length,elapsed,retries,peak,byRoute}));
        if (baseline) assert.equal(originBytes,3*bytes.length);
        else assert.ok(peerBytes > 0 && originBytes < 3*bytes.length);
        return {originBytes, elapsed};
    } finally {
        for (const c of children) if (c.exitCode === null) c.kill();
        await Promise.all(children.map(c=>c.done));
    }
}

async function main() {
    try {
        execFileSync('javac',['-proc:none','-cp',cp,'-d',tmp,path.join(__dirname,'SwarmPeer.java')]);
        const trials = [];
        for (let i=1; i<=Number(process.argv[2] || 1); i++) trials.push(await trial(i));
        const median = k => trials.map(t=>t[k]).sort((a,b)=>a-b)[Math.floor(trials.length/2)];
        console.log('Median bytes',median('originBytes'),'median ms',median('elapsed'));
    } finally {
        fs.rmSync(tmp, {recursive:true, force:true, maxRetries:5});
    }
}
main().catch(e=>{console.error(e);process.exitCode=1});
