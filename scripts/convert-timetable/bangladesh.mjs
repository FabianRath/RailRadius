// Bangladesh Railway's intercity timetable as its e-ticket service answers it (#245), without key or account, one train
// number at a time: the stops with their times and the weekdays the train leaves on. No kilometres, no positions, no
// dates, so the timetable counts from the day it was read.
import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const API_URL = 'https://railspaapi.shohoz.com/v1.0/web/train-routes';
// The numbers intercity trains have; mail and local trains are not sold online and have no answer
const FIRST_NUMBER = 701;
const LAST_NUMBER = 899;
const PAUSE_MS = 2000;
// Fewer trains than this means the service no longer answers as expected, not that they stopped running
const MIN_TRAINS = 80;
const TIMETABLE = 'trains.json';
// Monday first, as GTFS counts them
const DAY_NAMES = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
const CLOCK = /^(\d{2}):(\d{2}) (am|pm) BST$/;

export const bangladesh = {
  country: 'BD',
  // OSM writes a station's name in Bengali and its Latin spelling in name:en
  nameTags: ['name:en'],
  // No kilometres to check the stations against: no train is faster than this in a straight line between two stops
  maxKmh: 110,
  agency: { id: 'br', name: 'Bangladesh Railway', url: 'https://railway.gov.bd/', timezone: 'Asia/Dhaka', lang: 'en' },
  publisher: { name: 'Bangladesh Railway timetable from its e-ticket service, converted by RailRadius',
    url: 'https://eticket.railway.gov.bd/train-information' },
  // The service gives the timetable of the day it is asked, with no end date (as Vietnam's: owner's choice)
  currentDays: 90,

  /** Asks every train number's route, slowly, into the work dir when missing or on refresh; returns the folder. */
  async download(workDir, refresh) {
    const dir = join(workDir, 'source');
    const file = join(dir, TIMETABLE);
    if (existsSync(file) && !refresh) return dir;
    const date = new Date().toISOString().slice(0, 10);
    console.log(`Asking the e-ticket service for trains ${FIRST_NUMBER}–${LAST_NUMBER}, `
      + `${Math.ceil((LAST_NUMBER - FIRST_NUMBER) * PAUSE_MS / 60_000)} minutes`);
    const trains = [];
    for (let number = FIRST_NUMBER; number <= LAST_NUMBER; number++) {
      const train = await route(number, date);
      if (train) trains.push(train);
      await new Promise(resolve => setTimeout(resolve, PAUSE_MS));
    }
    if (trains.length < MIN_TRAINS) {
      throw new Error(`${API_URL} answered only ${trains.length} trains, expected at least ${MIN_TRAINS}`);
    }
    mkdirSync(dir, { recursive: true });
    writeFileSync(`${file}.part`, JSON.stringify({ date, trains }));
    renameSync(`${file}.part`, file);
    return dir;
  },

  /** The timetable of the folder: the day it was read and each train's answer. */
  read(dir) {
    const { date, trains } = JSON.parse(readFileSync(join(dir, TIMETABLE), 'utf8'));
    return { sourceDate: date, trains: trains.map(train => ({ number: train.number, days: parseDays(train),
      stops: train.routes.map(stop => readStop(stop)) })) };
  },
};

// The service's answer for the number, or null where no train has it
async function route(number, date) {
  const response = await fetch(API_URL, {
    method: 'POST',
    headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: String(number), departure_date_time: date }),
  });
  if (!response.ok) throw new Error(`${API_URL}: HTTP ${response.status} for train ${number}`);
  const { data } = await response.json();
  return data.routes.length > 0 ? { number: String(number), days: data.days, routes: data.routes } : null;
}

function parseDays({ number, days }) {
  const unknown = days.filter(day => !DAY_NAMES.includes(day));
  if (days.length === 0 || unknown.length > 0) throw new Error(`Train ${number} has the days ${JSON.stringify(days)}`);
  return DAY_NAMES.map(day => days.includes(day));
}

// A first stop has no arrival and a last one no departure, and some in between have only one of the two
function readStop({ city, arrival_time: arrival, departure_time: departure }) {
  return { name: stationName(city), arrival: clock(arrival ?? departure), departure: clock(departure ?? arrival) };
}

// The service writes '_' for spaces and a few names in capitals
function stationName(city) {
  const name = city.replace(/_/g, ' ').trim();
  return name === name.toUpperCase() ? name.toLowerCase().replace(/\b\p{L}/gu, letter => letter.toUpperCase()) : name;
}

// '12:05 am BST' as '00:05'
function clock(text) {
  const match = CLOCK.exec(text);
  if (!match) throw new Error(`Not a time: ${text}`);
  const hours = Number(match[1]) % 12 + (match[3] === 'pm' ? 12 : 0);
  return `${String(hours).padStart(2, '0')}:${match[2]}`;
}
