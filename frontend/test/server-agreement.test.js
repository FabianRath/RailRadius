// Rules that exist once per language, held together: nothing else fails when only one side of one changes
import assert from 'node:assert/strict';
import { readdir, readFile } from 'node:fs/promises';
import test from 'node:test';

import { LEVELS } from '../js/landscape-field.js';
import { HORIZONS, MODES, QUERY_BOUNDS } from '../js/query.js';
import { MAX_TRANSFER_LEVEL } from '../js/util.js';

const read = path => readFile(new URL(`../../${path}`, import.meta.url), 'utf8');

/** The sources of a tree, so that a file can move within it. */
async function sources(folder, ending) {
    const names = await readdir(new URL(`../../${folder}/`, import.meta.url), { recursive: true });
    return Promise.all(names.filter(name => name.endsWith(ending))
        .map(name => read(`${folder}/${name.replaceAll('\\', '/')}`)));
}

const java = await sources('backend/src/main/java', '.java');
const rust = await sources('engine/src', '.rs');

/** What the one match of a declaration captures, wherever among the texts it is. */
function declared(texts, pattern) {
    const found = texts.flatMap(text => [...text.matchAll(new RegExp(pattern, 'g'))]);
    assert.equal(found.length, 1, `expected one declaration like /${pattern.source}/, found ${found.length}: `
        + 'if it was renamed or is gone, this test has to follow');
    return found[0][1];
}

const javaNumber = name => Number(declared(java, new RegExp(`static final (?:int|long|double) ${name} = ([\\d.]+);`)));
// public: other classes have private bounds of their own under the same name
const searchBound = name => Number(declared(java, new RegExp(`public static final int ${name} = (\\d+);`)));
const engineNumber = name => Number(declared(rust, new RegExp(`\\nconst ${name}: i32 = (\\d+);`)));

/** The numbers N that `pattern` finds in a text, sorted. */
const indices = (text, pattern) => [...text.matchAll(pattern)].map(match => Number(match[1])).sort((a, b) => a - b);
const upTo = count => Array.from({ length: count }, (_, index) => index);

test('the form, the server and the engine allow the same changes, waits and journey times', () => {
    const changes = searchBound('MAX_TRANSFERS');
    const wait = searchBound('MAX_TRANSFER_WAIT_MINUTES');

    assert.deepEqual([QUERY_BOUNDS.maxTransfers.max, engineNumber('MAX_TRANSFERS')], [changes, changes]);
    assert.deepEqual([QUERY_BOUNDS.minWaitMinutes.max, QUERY_BOUNDS.maxWaitMinutes.max,
        engineNumber('MAX_TRANSFER_WAIT_MINUTES')], [wait, wait, wait]);
    assert.deepEqual(QUERY_BOUNDS.maxJourneyHours,
        { min: javaNumber('MIN_JOURNEY_HOURS'), max: javaNumber('MAX_JOURNEY_HOURS') });
});

test('the page, server and engine agree on the four weeks and on the clock that says what today is', async () => {
    const page = [await read('frontend/js/running-days.js')];
    const days = javaNumber('FOUR_WEEKS_DAYS');

    assert.equal(Number(declared(page, /const FOUR_WEEKS_DAYS = (\d+);/)), days);
    assert.equal(Number(declared(rust, /pub const HORIZON_DAYS: i32 = (\d+);/)), days);
    assert.equal(declared(page, /const TIMETABLE_TIME_ZONE = '([^']+)';/),
        declared(java, /ZoneId REFERENCE_ZONE = ZoneId\.of\("([^"]+)"\);/));
});

test('the server reads the mode and horizon names the page sends', () => {
    for (const [type, names] of [['NetworkMode', MODES], ['SearchHorizon', HORIZONS]]) {
        const source = declared(java, new RegExp(`^([\\s\\S]*\\benum ${type} \\{[\\s\\S]*)$`));
        const accepted = [...source.matchAll(/case "([^"]+)" ->/g)].map(match => match[1]);

        assert.deepEqual(accepted.sort(), Object.values(names).sort(), type);
    }
});

test('the page has words for every reason the server refuses or fails a search with', async () => {
    const reasons = [...declared(java, /enum Reason \{([^;]+);/).matchAll(/\b([A-Z_]+)\(/g)].map(match => match[1]);
    reasons.push(declared(java, /String FAILED_REASON = "([A-Z_]+)";/));
    const english = await read('frontend/js/i18n/en.js');

    assert.deepEqual(reasons.filter(reason => !english.includes(`'refusal.${reason}':`)), []);
});

test('every change level has a dot size and every change and landscape level a colour in both themes', async () => {
    const [map, tokens, css] = await Promise.all(
        ['js/map-stations.js', 'css/tokens.css', 'css/app.css'].map(file => read(`frontend/${file}`)));
    const levels = upTo(MAX_TRANSFER_LEVEL + 1);

    assert.equal(declared([map], /const DOT_RADIUS_BY_LEVEL_PX = \[([^\]]+)\]/).split(',').length, levels.length);
    assert.deepEqual(indices(tokens, /--transfer-(\d+):/g), levels.flatMap(level => [level, level]));
    assert.deepEqual(indices(css, /\.level-(\d+) \{/g), levels);
    assert.deepEqual(indices(tokens, /--landscape-(\d+):/g), upTo(LEVELS.length).flatMap(level => [level, level]));
    assert.deepEqual(indices(css, /\.landscape-swatch-(\d+) \{/g), upTo(LEVELS.length));
});

test('an address is forgotten within the time the privacy policy names', async () => {
    const limit = javaNumber('MAX_KEPT_SECONDS');
    const yml = [await read('backend/src/main/resources/application.yml')];
    const capacity = Number(declared(yml, /\n {6}capacity: (\d+)/));
    const refillPerSecond = Number(declared(yml, /\n {6}refill-per-second: ([\d.]+)/));

    assert.equal(Number(declared([await read('frontend/legal.html')], /at the latest (\d+)\s+seconds/)), limit);
    assert.equal(Number(declared([await read('frontend/legal-de.html')], /spätestens (\d+)\s+Sekunden/)), limit);
    // The rate limiter keeps an address until its budget is full again
    assert.ok(capacity / refillPerSecond <= limit, `the rate limit keeps an address ${capacity / refillPerSecond} s`);
});

// A new key needs the owner's OK and new privacy texts first
test('the page writes no localStorage key beyond theme, language, hint and data version', async () => {
    const page = await sources('frontend/js', '.js');
    // What each write names as its key: a constant of the same file by its text, a function by its name
    const written = page.flatMap(text => [...text.matchAll(
        /(?<!function )(?:\bstore|localStorage\.setItem)\(([^,()]+(?:\([^()]*\))?),/g)]
        .map(([, key]) => text.match(new RegExp(`const ${key.replace(/\W/g, '\\$&')} = '([^']+)';`))?.[1]
            ?? key.replace(/\(.*/, '')));

    assert.deepEqual(written.sort(), [
        'key', // store() of util.js itself
        'railradius.introHintDismissed', 'railradius.language', 'railradius.theme', 'versionKey']);
    assert.equal(declared(page, /const VERSION_KEY_PREFIX = '([^']+)';/), 'railradius.browserDataVersion');
});

// data-refresh.sh shows the owner why a step failed by grepping the log for these messages; its test stubs java
test('the messages data-refresh.sh greps out of the log are the ones the server writes', async () => {
    const script = await read('scripts/data-refresh.sh');
    const stepFailed = new RegExp(declared([script], /grep -oE '(Data refresh failed[^']*)'/));
    const listFailed = new RegExp(declared([script], /grep -oE '(Invalid [^']*)'/));

    for (const alternative of stepFailed.source.split('|')) {
        declared(java, new RegExp(`log\\.(?:error|warn)\\("[^"]*(${alternative.replace('.*', '')})`));
    }
    const registry = declared(java, /^([\s\S]*String named\(String line\) \{[\s\S]*)$/);
    const namedStart = declared([registry], /return "([^"]*)" \+ line\.split/);
    const messages = [...registry.matchAll(/new IllegalStateException\("([^"]*)"( \+ named\(line\))?/g)]
        .map(([, text, named]) => named ? `${text}${namedStart}feed` : text);

    assert.ok(messages.length > 0);
    assert.deepEqual(messages.filter(message => !listFailed.test(message)), []);
});
