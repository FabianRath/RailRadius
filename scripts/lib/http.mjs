// HTTP for the data scripts that ask public query services (Overpass, Wikidata) for JSON.
// The public Overpass server answers 429 or 504 when busy and asks for backoff; a 4xx other than 429 is the query's
// fault, so it is not repeated
const TRIES = 6;
const FIRST_RETRY_PAUSE_MS = 15_000;
const TOO_MANY_REQUESTS = 429;
const SERVER_ERRORS = 500;
const USER_AGENT = 'railradius-data-scripts';

/** POSTs the fields form-encoded and returns the JSON answer, retrying with doubling pauses while the server is busy. */
export async function postForm(url, fields, accept) {
  for (let attempt = 1, pauseMs = FIRST_RETRY_PAUSE_MS; ; attempt++, pauseMs *= 2) {
    const response = await fetch(url, {
      method: 'POST',
      headers: {
        Accept: accept,
        'Content-Type': 'application/x-www-form-urlencoded',
        'User-Agent': USER_AGENT,
      },
      body: new URLSearchParams(fields),
    });
    if (response.ok) return response.json();
    const busy = response.status === TOO_MANY_REQUESTS || response.status >= SERVER_ERRORS;
    if (!busy || attempt >= TRIES) throw new Error(`HTTP ${response.status} for ${url} after ${attempt} attempts`);
    console.error(`  HTTP ${response.status} for ${url}, retry ${attempt} in ${pauseMs / 1000} s`);
    await new Promise(resolve => setTimeout(resolve, pauseMs));
  }
}

const OVERPASS_URL = 'https://overpass-api.de/api/interpreter';

/** The public Overpass server's JSON answer to an Overpass QL query. */
export function overpass(query) {
  return postForm(OVERPASS_URL, { data: query }, 'application/json');
}
