// Vietnam Railways' passenger timetables as compiled by elpwc (github.com/elpwc/VietnamRailwayData, CC BY 4.0) from
// VNR's journey information (#245): one CSV per train (station, km, arrival, departure), no running days, no dates
// beyond the day the compiler last updated them, no positions. The Hanoi–Beijing train's Chinese stations are in
// China's time, as China Railway publishes them (they match the China feed's Z6 within a minute).
import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, readdirSync, renameSync, rmSync,
  writeFileSync } from 'node:fs';
import { basename, join } from 'node:path';

const ARCHIVE_URL = 'https://codeload.github.com/elpwc/VietnamRailwayData/zip/refs/heads/main';
const TIMETABLES = ['VietnamRailwayData-main', 'VNR', 'timetables'];
const README = 'readme.md';
const LAST_UPDATE = /Last Update:\s*(\d{4})-(\d{1,2})-(\d{1,2})/;
const HEADER = ['station', 'distance', 'arrive', 'depart'];

export const vietnam = {
  country: 'VN',
  nameTags: ['name:vi'],
  agency: { id: 'vnr', name: 'Vietnam Railways', url: 'https://dsvn.vn/', timezone: 'Asia/Ho_Chi_Minh', lang: 'vi' },
  publisher: { name: 'Vietnam Railways timetables compiled by elpwc (CC BY 4.0), converted by RailRadius',
    url: 'https://github.com/elpwc/VietnamRailwayData' },
  // VNR changes its timetable a few times a year (around Tết, in summer) without a published end date; after this
  // many days without an update of the compilation its trains count as expired (owner's choice)
  currentDays: 90,

  /** Downloads the compilation into the work dir when missing or on refresh; returns its timetable folder. */
  async download(workDir, refresh) {
    const dir = join(workDir, 'source');
    const timetables = join(dir, ...TIMETABLES);
    if (existsSync(timetables) && !refresh) return timetables;
    console.log('Downloading elpwc/VietnamRailwayData');
    const response = await fetch(ARCHIVE_URL);
    if (!response.ok) throw new Error(`${ARCHIVE_URL}: HTTP ${response.status}`);
    // Unpacked aside and then renamed: an unzip that was cut off must not be taken for the source next time
    const part = `${dir}.part`;
    rmSync(dir, { recursive: true, force: true });
    rmSync(part, { recursive: true, force: true });
    mkdirSync(part, { recursive: true });
    const archive = join(part, 'archive.zip');
    writeFileSync(archive, Buffer.from(await response.arrayBuffer()));
    execFileSync('unzip', ['-q', '-o', archive, '-d', part]);
    renameSync(part, dir);
    return timetables;
  },

  /** The timetable of the folder: its readme's update day and every train's CSV, the file name being the train. */
  read(dir) {
    const date = LAST_UPDATE.exec(readFileSync(join(dir, README), 'utf8'));
    if (!date) throw new Error(`${join(dir, README)} has no "Last Update: <date>"`);
    const sourceDate = `${date[1]}-${date[2].padStart(2, '0')}-${date[3].padStart(2, '0')}`;
    const trains = readdirSync(dir).filter(file => file.endsWith('.csv')).sort()
      .map(file => ({ number: basename(file, '.csv').normalize('NFC'), stops: readStops(join(dir, file)) }));
    return { sourceDate, trains };
  },
};

function readStops(file) {
  // The fields are trimmed, which also takes a BOM off the first
  const [header, ...rows] = readFileSync(file, 'utf8').replace(/\r/g, '').split('\n')
    .filter(line => line.trim() !== '').map(line => line.split(',').map(field => field.trim()));
  if (header.join(',') !== HEADER.join(',')) throw new Error(`${file}: header is not ${HEADER.join(',')}`);
  return rows.map(([name, km, arrival, departure]) => ({ name: name.normalize('NFC'), km: Number(km), arrival,
    departure }));
}
