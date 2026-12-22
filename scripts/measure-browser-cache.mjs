const port = process.argv[2] ? Number(process.argv[2]) : 9222;
const url = process.argv[3] ?? 'http://localhost:8080/';

const targets = await fetch(`http://127.0.0.1:${port}/json`).then(response => response.json());
const target = targets.find(item => item.type === 'page');
if (!target) throw new Error(`No Chrome page target on port ${port}`);

const socket = new WebSocket(target.webSocketDebuggerUrl);
const pending = new Map();
let nextId = 1;

socket.onmessage = event => {
    const message = JSON.parse(event.data);
    if (message.id && pending.has(message.id)) {
        const { resolve, reject } = pending.get(message.id);
        pending.delete(message.id);
        if (message.error) reject(new Error(message.error.message));
        else resolve(message.result);
    }
};

await new Promise((resolve, reject) => {
    socket.onopen = resolve;
    socket.onerror = () => reject(new Error('Could not connect to Chrome'));
});

function send(method, params = {}) {
    const id = nextId++;
    socket.send(JSON.stringify({ id, method, params }));
    return new Promise((resolve, reject) => pending.set(id, { resolve, reject }));
}

async function waitForLoad() {
    await new Promise(resolve => setTimeout(resolve, 3000));
}

async function measure(label, reload = false) {
    if (reload) await send('Page.reload', { ignoreCache: false });
    await waitForLoad();
    const result = await send('Runtime.evaluate', {
        expression: `JSON.stringify(performance.getEntriesByType('resource')
            .filter(entry => entry.name.includes(location.origin))
            .map(entry => ({
                name: entry.name.replace(location.origin, ''),
                type: entry.initiatorType,
                durationMs: Math.round(entry.duration),
                transferBytes: entry.transferSize,
                encodedBytes: entry.encodedBodySize,
                cache: entry.name.includes('/vendor/v1/') ? 'immutable' : 'revalidated'
            }))
            .sort((a, b) => b.durationMs - a.durationMs))`,
        returnByValue: true,
    });
    const entries = JSON.parse(result.result.value);
    const modules = entries.filter(entry => entry.type === 'other' || entry.name.endsWith('.js'));
    const transferred = entries.reduce((sum, entry) => sum + entry.transferBytes, 0);
    const navigation = await send('Runtime.evaluate', {
        expression: `(() => {
            const timing = performance.timing;
            const navigation = timing.loadEventEnd - timing.navigationStart;
            const largest = Math.max(...performance.getEntriesByType('resource')
                .map(entry => entry.duration), 0);
            return JSON.stringify({ navigationMs: navigation, largestResourceMs: Math.round(largest) });
        })()`,
        returnByValue: true,
    });
    const timing = JSON.parse(navigation.result.value);
    console.log(`${label}: ${transferred} transferred bytes; ${modules.length} module/module-like resources; `
        + `${timing.navigationMs} ms load, ${timing.largestResourceMs} ms largest resource`);
    for (const entry of modules) {
        console.log(`${entry.name}: ${entry.durationMs} ms, ${entry.transferBytes} transfer bytes`);
    }
}

await send('Page.enable');
await send('Network.enable');
await send('Page.navigate', { url });
await measure('cold');
await measure('warm', true);
socket.close();
