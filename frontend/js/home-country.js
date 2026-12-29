// The visitor's likely country, guessed from what the browser already knows, so the first view and the example
// station start near them. Time zone and language never leave the browser and need no permission, unlike an IP
// lookup or the Geolocation API.

/** IANA time zone → ISO 3166-1 alpha-2 code, for the zones of the countries in country-bounds.js. */
const COUNTRY_BY_TIME_ZONE = {
    'Africa/Casablanca': 'MA',
    'Africa/Ceuta': 'ES',
    'America/Chicago': 'US',
    'America/Costa_Rica': 'CR',
    'America/Denver': 'US',
    'America/Detroit': 'US',
    'America/Edmonton': 'CA',
    'America/Halifax': 'CA',
    'America/Los_Angeles': 'US',
    'America/New_York': 'US',
    'America/Phoenix': 'US',
    'America/Regina': 'CA',
    'America/Sao_Paulo': 'BR',
    'America/Toronto': 'CA',
    'America/Vancouver': 'CA',
    'America/Winnipeg': 'CA',
    'Arctic/Longyearbyen': 'NO',
    'Asia/Bangkok': 'TH',
    'Asia/Chongqing': 'CN',
    'Asia/Harbin': 'CN',
    'Asia/Ho_Chi_Minh': 'VN',
    'Asia/Jakarta': 'ID',
    'Asia/Jerusalem': 'IL',
    'Asia/Kuala_Lumpur': 'MY',
    // Browsers report the zone under either name
    'Asia/Saigon': 'VN',
    'Asia/Seoul': 'KR',
    'Asia/Shanghai': 'CN',
    'Asia/Tbilisi': 'GE',
    'Asia/Tokyo': 'JP',
    'Asia/Urumqi': 'CN',
    'Asia/Yerevan': 'AM',
    'Atlantic/Azores': 'PT',
    'Atlantic/Canary': 'ES',
    'Atlantic/Faroe': 'FO',
    'Atlantic/Madeira': 'PT',
    'Atlantic/Reykjavik': 'IS',
    'Australia/Adelaide': 'AU',
    'Australia/Brisbane': 'AU',
    'Australia/Broken_Hill': 'AU',
    'Australia/Darwin': 'AU',
    'Australia/Hobart': 'AU',
    'Australia/Lindeman': 'AU',
    'Australia/Melbourne': 'AU',
    'Australia/Perth': 'AU',
    'Australia/Sydney': 'AU',
    'Europe/Amsterdam': 'NL',
    'Europe/Andorra': 'AD',
    'Europe/Athens': 'GR',
    'Europe/Belfast': 'GB',
    'Europe/Belgrade': 'RS',
    'Europe/Berlin': 'DE',
    'Europe/Bratislava': 'SK',
    'Europe/Brussels': 'BE',
    'Europe/Bucharest': 'RO',
    'Europe/Budapest': 'HU',
    'Europe/Busingen': 'DE',
    'Europe/Chisinau': 'MD',
    'Europe/Copenhagen': 'DK',
    'Europe/Dublin': 'IE',
    'Europe/Gibraltar': 'GI',
    'Europe/Guernsey': 'GG',
    'Europe/Helsinki': 'FI',
    'Europe/Isle_of_Man': 'IM',
    'Europe/Istanbul': 'TR',
    'Europe/Jersey': 'JE',
    'Europe/Kaliningrad': 'RU',
    'Europe/Kiev': 'UA',
    'Europe/Kyiv': 'UA',
    'Europe/Lisbon': 'PT',
    'Europe/Ljubljana': 'SI',
    'Europe/London': 'GB',
    'Europe/Luxembourg': 'LU',
    'Europe/Madrid': 'ES',
    'Europe/Malta': 'MT',
    'Europe/Mariehamn': 'AX',
    'Europe/Minsk': 'BY',
    'Europe/Monaco': 'MC',
    'Europe/Moscow': 'RU',
    'Europe/Oslo': 'NO',
    'Europe/Paris': 'FR',
    'Europe/Podgorica': 'ME',
    'Europe/Prague': 'CZ',
    'Europe/Riga': 'LV',
    'Europe/Rome': 'IT',
    'Europe/San_Marino': 'SM',
    'Europe/Sarajevo': 'BA',
    'Europe/Skopje': 'MK',
    'Europe/Sofia': 'BG',
    'Europe/Stockholm': 'SE',
    'Europe/Tallinn': 'EE',
    'Europe/Tirane': 'AL',
    'Europe/Tiraspol': 'MD',
    'Europe/Uzhgorod': 'UA',
    'Europe/Vaduz': 'LI',
    'Europe/Vatican': 'VA',
    'Europe/Vienna': 'AT',
    'Europe/Vilnius': 'LT',
    'Europe/Warsaw': 'PL',
    'Europe/Zagreb': 'HR',
    'Europe/Zaporozhye': 'UA',
    'Europe/Zurich': 'CH',
    'Pacific/Auckland': 'NZ',
};

// Places whose 1-transfer search reaches about 500 stations on the full data (or the most a small network gives), so
// the first map isn't cluttered (decisions.md, F27). Apart from Krems Bahnhof they are search text, matched by the
// country's best-connected station found for it, so each must be specific enough that stations of other countries
// don't fill the search's results ("Bar" does) and in a script the search knows the station by (Macedonian names
// only by their English translation).
const EXAMPLE_STATION_NAMES = {
    AM: 'Yerevan',
    AT: 'Krems Bahnhof',
    AU: 'Albury',
    BA: 'Doboj',
    BE: 'Hasselt',
    BG: 'Пловдив',
    BR: 'Brás',
    CA: 'Sudbury',
    CH: 'Delémont',
    CN: '苏州',
    CR: 'Estación Atlántico',
    CZ: 'Český Krumlov',
    DE: 'Cuxhaven',
    DK: 'Esbjerg',
    EE: 'Tallinn',
    ES: 'Valladolid',
    FI: 'Tampere',
    FR: 'Brive',
    GB: 'Aberystwyth',
    GE: 'Tbilisi Central Station',
    GR: 'Λάρισα',
    HR: 'Karlovac',
    HU: 'Szombathely',
    ID: 'Manggarai',
    IE: 'Athlone',
    IL: 'Tel Aviv Center',
    IT: 'Sulmona',
    JP: 'Kochi',
    KR: 'Andong',
    LT: 'Šiauliai',
    LU: 'Ettelbruck',
    LV: 'Jelgava',
    MA: 'Casa Voyageurs',
    MD: 'Ungheni',
    ME: 'Podgorica',
    MK: 'Veles',
    MY: 'Taiping',
    NL: 'Zwolle',
    NO: 'Hamar',
    NZ: 'Papakura',
    PL: 'Hajnówka',
    PT: 'Coimbra',
    RO: 'Constanța',
    RS: 'Нови Сад',
    SE: 'Uppsala',
    SI: 'Maribor',
    SK: 'Zvolen',
    TH: 'Rangsit',
    TR: 'Eskişehir',
    UA: 'Ковель',
    US: 'Galesburg',
    VN: 'Đà Nẵng',
    XK: 'Prishtinë',
};

const DEFAULT_EXAMPLE_COUNTRY = 'AT';

/**
 * The visitor's likely country as an ISO code: from the time zone, which says where the device is, else from the
 * first language with a region ("de-AT"), which is often a preference rather than a place; null if neither tells.
 */
export function guessHomeCountry(timeZone, languages) {
    if (Object.hasOwn(COUNTRY_BY_TIME_ZONE, timeZone)) return COUNTRY_BY_TIME_ZONE[timeZone];
    // Headless browsers on Linux name a language "en-US@posix", which Intl.Locale refuses
    const region = languages.map(language => new Intl.Locale(language.split('@')[0]).region).find(Boolean);
    return region ?? null;
}

/** The home country if the timetables cover it, else null: the first view and the example then stay general. */
export function coveredHomeCountry(coveredCountries, homeCountry) {
    return coveredCountries.includes(homeCountry) ? homeCountry : null;
}

/** The example station to pre-fill as { name, country }: the home country's, else the default one. */
export function exampleStation(homeCountry) {
    const country = Object.hasOwn(EXAMPLE_STATION_NAMES, homeCountry) ? homeCountry : DEFAULT_EXAMPLE_COUNTRY;
    return { name: EXAMPLE_STATION_NAMES[country], country };
}

/**
 * The search result to pre-fill for the example: the one in its country with exactly its name, else the first in
 * its country (results come best-connected first); null if none is in its country.
 */
export function pickExampleStation(results, example) {
    const inCountry = results.filter(station => station.country === example.country);
    return inCountry.find(station => station.name === example.name) ?? inCountry[0] ?? null;
}
