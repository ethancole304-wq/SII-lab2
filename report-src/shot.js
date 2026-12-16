// Снимки экрана через Chrome DevTools Protocol (без внешних пакетов, Node 22+).
const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');
const os = require('os');
const { pathToFileURL } = require('url');

const CHROME = process.env.CHROME || [
    'C:/Program Files/Google/Chrome/Application/chrome.exe',
    'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
].find(file => fs.existsSync(file));
const PORT = 9377;
const sleep = ms => new Promise(r => setTimeout(r, ms));

async function main() {
    const manifest = path.resolve(process.argv[2]);
    const shots = JSON.parse(fs.readFileSync(manifest, 'utf8'));
    if (!CHROME) throw new Error('Укажите путь к Chromium в переменной CHROME.');
    const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'sii-shot-'));
    const chrome = spawn(CHROME, ['--headless=new', '--remote-debugging-port=' + PORT, '--user-data-dir=' + profile,
        '--no-first-run', '--no-default-browser-check', '--disable-gpu', '--hide-scrollbars', '--allow-file-access-from-files',
        'about:blank'], { stdio: 'ignore' });
    try {
        let target;
        for (let i = 0; i < 50 && !target; i++) {
            await sleep(200);
            try {
                const list = await (await fetch('http://127.0.0.1:' + PORT + '/json/list')).json();
                target = list.find(t => t.type === 'page');
            } catch (_) { }
        }
        if (!target) throw new Error('Chrome не ответил');
        const ws = new WebSocket(target.webSocketDebuggerUrl);
        await new Promise((res, rej) => {
            const timer = setTimeout(() => rej(new Error('Нет соединения с Chromium')), 10000);
            ws.onopen = () => { clearTimeout(timer); res(); };
            ws.onerror = () => { clearTimeout(timer); rej(new Error('Ошибка соединения с Chromium')); };
        });
        let seq = 0;
        const pending = new Map();
        const events = [];
        ws.onmessage = e => {
            const m = JSON.parse(e.data);
            if (m.id && pending.has(m.id)) {
                const { res, rej } = pending.get(m.id);
                pending.delete(m.id);
                m.error ? rej(new Error(JSON.stringify(m.error))) : res(m.result);
            } else if (m.method) events.push(m.method);
        };
        const send = (method, params = {}) => new Promise((res, rej) => {
            const id = ++seq;
            pending.set(id, { res, rej });
            ws.send(JSON.stringify({ id, method, params }));
        });
        const evaluate = async expression => {
            const r = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
            if (r.exceptionDetails) throw new Error(JSON.stringify(r.exceptionDetails).slice(0, 400));
            return r.result.value;
        };
        await send('Page.enable');
        for (const shot of shots) {
            const url = new URL(shot.url, pathToFileURL(manifest)).href;
            const width = shot.width || 1280, height = shot.height || 900, scale = shot.scale || 2;
            await send('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: scale, mobile: false });
            events.length = 0;
            await send('Page.navigate', { url: 'about:blank' });
            await sleep(100);
            await send('Page.navigate', { url });
            for (let i = 0; i < 100 && !events.includes('Page.loadEventFired'); i++) await sleep(100);
            // событие загрузки могла прислать ещё пустая страница: ждём, пока откроется нужный адрес
            let loaded = false;
            for (let i = 0; i < 100; i++) {
                const state = await evaluate('location.href + " " + document.readyState').catch(() => '');
                if (state === url + ' complete') { loaded = true; break; }
                await sleep(100);
            }
            if (!loaded) throw new Error('Страница не загрузилась: ' + url);
            await sleep(400);
            for (const action of shot.actions || []) { await evaluate(action); await sleep(250); }
            if (shot.wait) await sleep(shot.wait);
            let clip;
            if (shot.selector) {
                const box = await evaluate(`(() => { const list = ${JSON.stringify([].concat(shot.selector))}.map(s => document.querySelector(s));
                    if (list.some(e => !e)) return null;
                    const r = list.map(e => e.getBoundingClientRect());
                    const x1 = Math.min(...r.map(b => b.left)), y1 = Math.min(...r.map(b => b.top));
                    const x2 = Math.max(...r.map(b => b.right)), y2 = Math.max(...r.map(b => b.bottom));
                    return { x: x1 + scrollX, y: y1 + scrollY, width: x2 - x1, height: y2 - y1 }; })()`);
                if (!box) throw new Error('Нет элемента ' + shot.selector + ' для ' + shot.out);
                const pad = shot.pad ?? 12;
                clip = { x: Math.max(0, box.x - pad), y: Math.max(0, box.y - pad), width: box.width + 2 * pad,
                    height: Math.min(box.height, shot.maxHeight || 1e9) + 2 * pad, scale: 1 };
            } else if (shot.clip) clip = { ...shot.clip, scale: 1 };
            const params = { format: 'png', captureBeyondViewport: true };
            if (clip) params.clip = clip;
            const png = await send('Page.captureScreenshot', params);
            fs.writeFileSync(path.resolve(path.dirname(manifest), shot.out), Buffer.from(png.data, 'base64'));
            console.log('ok', shot.out, clip ? Math.round(clip.width) + 'x' + Math.round(clip.height) : 'viewport');
        }
        ws.close();
    } finally {
        chrome.kill();
        await sleep(500);
        try { fs.rmSync(profile, { recursive: true, force: true }); } catch (_) { }
    }
}
main().catch(e => { console.error('ERROR', e.message); process.exit(1); });
