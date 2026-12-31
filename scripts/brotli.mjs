// Writes a .br beside each text, WebAssembly and binary data file under a folder, which the server sends in its place to
// browsers that take Brotli (#476): node scripts/brotli.mjs <folder>, run by scripts/deploy.sh frontend. No .gz: the
// server would send those in place of compressing for the others itself.
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

// The rest is compressed already (fonts, pictures). .bin: files such as the label letters, which Tomcat sends as
// they are
const COMPRESSIBLE = /\.(bin|css|html|js|json|mjs|svg|txt|wasm|xml)$/;
const folder = process.argv[2];

for (const name of fs.readdirSync(folder, { recursive: true }).filter(name => COMPRESSIBLE.test(name))) {
    const file = path.join(folder, name);
    const content = fs.readFileSync(file);
    // The strongest setting: a file is compressed once per deploy and sent to every visitor
    fs.writeFileSync(`${file}.br`, zlib.brotliCompressSync(content, { params: {
        [zlib.constants.BROTLI_PARAM_QUALITY]: zlib.constants.BROTLI_MAX_QUALITY,
        [zlib.constants.BROTLI_PARAM_SIZE_HINT]: content.length
    } }));
}
