// Makes the files the map draws its label letters from (frontend/js/map-glyphs.js), into frontend/vendor/v2/glyphs-1/:
// core.bin with the characters of characters.txt, which are those the labels showed when it was last written, more.bin
// with all other letters of the Latin, Vietnamese and punctuation ranges, and cyrillic.bin.
//
// The font is Noto Sans Regular 1.06 (SIL OFL 1.1) as OpenMapTiles has it, which the map host's letters were made from
// too. Fetch it outside the repository, then run the script with its path:
//   curl -Lo NotoSans-Regular.ttf https://raw.githubusercontent.com/openmaptiles/fonts/d48c5fce2fc58b55c98d353558d807cac45e7262/noto-sans/NotoSans-Regular.ttf
//   node scripts/glyphs/build.mjs NotoSans-Regular.ttf
//
// Browsers keep what is under vendor/ for a year, so a build that changes a file goes into a new folder, glyphs-2 and
// so on, named in frontend/js/glyph-worker.js too.
import crypto from 'node:crypto';
import fs from 'node:fs';
import { readFont } from './outlines.mjs';
import { packGlyphs } from './pack.mjs';

const FONT_SHA256 = '371924e7480d3d01807fdc1bd30442d0a6651e6b5ea546482f5883d613cf0419';
const OUT = new URL('../../frontend/vendor/v2/glyphs-1/', import.meta.url);
// Ranges of 256 characters, as MapLibre asks for them, by their first: the files hold every letter the font has of a
// range map-glyphs.js serves, as a letter missing from an answered range is not drawn at all
const LATIN_RANGES = [0, 256, 512, 7680, 8192];
const CYRILLIC_RANGES = [1024];

const bytes = fs.readFileSync(process.argv[2]);
const sha256 = crypto.createHash('sha256').update(bytes).digest('hex');
if (sha256 !== FONT_SHA256) throw new Error(`Not the expected font: SHA-256 ${sha256}`);
const font = readFont(bytes);
const text = fs.readFileSync(new URL('characters.txt', import.meta.url), 'utf8');
const shown = new Set([...text, ...text.toUpperCase()].map(character => character.codePointAt(0)));
const lettersOf = ranges => ranges.flatMap(start => Array.from({ length: 256 }, (_, i) => start + i))
    .filter(code => font.characters.has(code));
const latin = lettersOf(LATIN_RANGES);
const files = {
    core: latin.filter(code => shown.has(code)),
    more: latin.filter(code => !shown.has(code)),
    cyrillic: lettersOf(CYRILLIC_RANGES),
};
for (const [name, codes] of Object.entries(files)) {
    const packed = packGlyphs(font, codes);
    fs.writeFileSync(new URL(`${name}.bin`, OUT), packed);
    console.log(`${name}.bin: ${codes.length} characters, ${packed.length} bytes`);
}
