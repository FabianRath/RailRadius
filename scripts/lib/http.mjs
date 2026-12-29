// HTTP for the data scripts that ask the public Overpass server for JSON.
// The public Overpass server answers 429 or 504 when busy and asks for backoff; a 4xx other than 429 is the query's
// fault, so it is not repeated
const TRIES = 6;
const FIRST_RETRY_PAUSE_MS = 15_000;
const TOO_MANY_REQUESTS = 429;
const SERVER_ERRORS = 500;
const USER_AGENT = 'railradius-data-scripts';
const OVERPASS_URL = 'https://overpass-api.de/api/interpreter';

/** The Overpass QL statement that names a country, by its ISO 3166-1 code, as the area .a. */
export const countryArea = country => `area["ISO3166-1"="${country}"][admin_level=2]->.a;`;

// A query that runs out of time or memory is answered with 200, a remark and only what was found until then
function complete(answer) {
  if (/runtime error/i.test(answer.remark ?? '')) throw new Error(`Overpass gave a partial answer: ${answer.remark}`);
  return answer;
}

/** The JSON answer to an Overpass QL query, retrying with doubling pauses while the server is busy. */
export async function overpass(query) {
  for (let attempt = 1, pauseMs = FIRST_RETRY_PAUSE_MS; ; attempt++, pauseMs *= 2) {
    const response = await fetch(OVERPASS_URL, {
      method: 'POST',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/x-www-form-urlencoded',
        'User-Agent': USER_AGENT,
      },
      body: new URLSearchParams({ data: query }),
    // Without an answer, e.g. after the 300 s that Node waits for one, the server counts as busy
    }).catch(error => ({ status: 0, reason: error.cause?.message ?? error.message }));
    if (response.ok) return complete(await response.json());
    const busy = !response.status || response.status === TOO_MANY_REQUESTS || response.status >= SERVER_ERRORS;
    const failure = response.status ? `HTTP ${response.status}` : response.reason;
    if (!busy || attempt >= TRIES) {
      throw new Error(`${failure} for ${OVERPASS_URL} after ${attempt} attempts`);
    }
    console.error(`  ${failure} for ${OVERPASS_URL}, retry ${attempt} in ${pauseMs / 1000} s`);
    await new Promise(resolve => setTimeout(resolve, pauseMs));
  }
}
