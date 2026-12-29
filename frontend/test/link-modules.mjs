// Run by modules.test.js with --experimental-vm-modules: links every module under frontend/js as a browser does,
// without running any of them, so a missing file or export fails. Prints what it linked.
import { existsSync, globSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const root = new URL('../', import.meta.url);
const modules = new Map();

/** The engine's scripts are served from frontend/engine/, which scripts/engine.sh copies from engine/js/. */
function sourceOf(url) {
    const served = new URL('engine/', root).href;
    return url.href.startsWith(served) ? new URL(url.href.replace(served, new URL('../engine/js/', root).href)) : url;
}

function moduleAt(url) {
    let module = modules.get(url.href);
    if (!module) {
        module = new vm.SourceTextModule(readFileSync(sourceOf(url), 'utf8'), { identifier: url.href });
        modules.set(url.href, module);
    }
    return module;
}

/** What import() and new URL(…, import.meta.url) name: linking sees neither, so their files are looked up here. */
function lazyReferences(url, source) {
    const references = [...source.matchAll(/(?:\bimport\(\s*|\bnew URL\(\s*)'(\.[^']+)'(\s*,\s*import\.meta\.url)?/g)];
    return references.map(([, specifier]) => new URL(specifier, url));
}

/** Names a module takes from an import()'s result: `const { a } = await import(…)` or `x = await import(…); x.a()`. */
function lazyNames(url, source) {
    const uses = [];
    for (const [, names, specifier] of source.matchAll(/\{([^{}]*)}\s*=\s*await import\(\s*'([^']+)'/g)) {
        names.split(',').map(name => name.split(':')[0].trim()).filter(Boolean)
            .forEach(name => uses.push({ name, target: new URL(specifier, url) }));
    }
    for (const [, variable, specifier] of source.matchAll(/(\w+) = await import\(\s*'([^']+)'/g)) {
        for (const [, name] of source.matchAll(new RegExp(`\\b${variable}\\.(\\w+)`, 'g'))) {
            uses.push({ name, target: new URL(specifier, url) });
        }
    }
    return uses;
}

async function link(url) {
    const module = moduleAt(url);
    if (module.status === 'unlinked') {
        await module.link((specifier, from) => moduleAt(new URL(specifier, from.identifier)));
    }
    return module;
}

const entries = globSync('js/**/*.js', { cwd: fileURLToPath(root) })
    .map(path => new URL(path.replaceAll('\\', '/'), root));
let lazy = 0;
for (const url of entries) {
    await link(url);
    const source = readFileSync(url, 'utf8');
    for (const target of lazyReferences(url, source)) {
        if (target.pathname.endsWith('.wasm')) continue;
        if (!existsSync(sourceOf(target))) throw new Error(`${url.pathname} names the missing ${target.pathname}`);
        if (target.pathname.endsWith('.js')) await link(target);
    }
    for (const { name, target } of lazyNames(url, source)) {
        const exported = (await link(target)).namespace;
        if (!(name in exported)) throw new Error(`${url.pathname} takes ${name}, which ${target.pathname} lacks`);
        lazy++;
    }
}
console.log(JSON.stringify({ modules: entries.length, lazyNames: lazy }));
