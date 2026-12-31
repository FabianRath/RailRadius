import {
    defaultQuery, hasTimes, HORIZONS, MODES, parseQuery, QUERY_BOUNDS, waitHint, waitRangeIsValid
} from './query.js';
import { t } from './i18n.js';
import { attachTooltip } from './tooltip.js';
import { initDropdown } from './dropdown.js';

const transferInput = document.getElementById('transferInput');
const transferMinus = document.getElementById('transferMinus');
const transferPlus = document.getElementById('transferPlus');
const maxJourneyTimeInput = document.getElementById('maxJourneyTime');
const transferTimeToggle = document.getElementById('transferTimeToggle');
const transferTimeHint = document.getElementById('transferTimeToggleHint');
const transferTimeWrap = document.getElementById('transferTimeInputWrap');
const minTransferTimeInput = document.getElementById('minTransferTime');
const maxTransferTimeInput = document.getElementById('maxTransferTime');
const transferTimeError = document.getElementById('transferTimeError');
const modeInputs = document.querySelectorAll('input[name="networkMode"]');
const wholeTimetableInput = document.getElementById('wholeTimetable');
const wholeTimetableLabel = document.getElementById('wholeTimetableLabel');
const wholeTimetableUnused = document.getElementById('wholeTimetableUnused');
const areasToggle = document.getElementById('showMergedZones');
const optionsCell = document.querySelector('.board-options');
const optionsToggle = document.getElementById('optionsToggle');
const optionsPanel = document.getElementById('optionsPanel');
const waitSettings = document.getElementById('waitSettings');
const waitUnused = document.getElementById('waitUnused');
const networkCell = document.querySelector('.board-network');
const networkToggle = document.getElementById('networkToggle');
const networkPanel = document.getElementById('networkPanel');
const networkValue = document.getElementById('networkValue');

// Each mode's short name, as the Network cell shows it; its dropdown has the full names
const MODE_NAME_KEYS = {
    [MODES.live]: 'board.networkLive',
    [MODES.theoretical]: 'board.networkTheoretical',
    [MODES.network]: 'board.networkReach'
};

// Each query number's field
const FIELDS = {
    maxTransfers: transferInput,
    maxJourneyHours: maxJourneyTimeInput,
    minWaitMinutes: minTransferTimeInput,
    maxWaitMinutes: maxTransferTimeInput
};

let transferTimeLimitEnabled = defaultQuery().waitLimited;
// Not restored on reload: the mode lives in the link only (#280)
let mode = defaultQuery().mode;
// Set by initQueryForm: opens or closes the Wait cell's dropdown
let setOptionsOpen;
// Set by initQueryForm: called with each mode set
let onModeSet = () => {};

/**
 * onAreasToggle(visible) runs now and whenever the "areas" option changes; the browser may restore it on reload.
 * modeSet(mode) runs now and whenever a mode is chosen, also by a link.
 */
export function initQueryForm(onAreasToggle, modeSet) {
    onModeSet = modeSet;
    initFields();
    transferMinus.addEventListener('click', () => { transferInput.stepDown(); updateStepperButtons(); });
    transferPlus.addEventListener('click', () => { transferInput.stepUp(); updateStepperButtons(); });
    transferInput.addEventListener('input', updateStepperButtons);
    transferTimeToggle.addEventListener('click', () => setTransferTimeLimitEnabled(!transferTimeLimitEnabled));
    modeInputs.forEach(input => input.addEventListener('change', () => setMode(input.value)));
    setMode(mode);
    // Like the mode, the horizon lives in the link only (#274): a box the browser restores on reload is unticked
    wholeTimetableInput.checked = false;
    attachTooltip(wholeTimetableLabel,
        () => (wholeTimetableInput.disabled ? t('options.wholeTimetableUnused') : ''));
    [minTransferTimeInput, maxTransferTimeInput].forEach(input => input.addEventListener('input', () => {
        updateTransferTimeHint();
        clearWaitRangeErrorIfValid();
    }));
    areasToggle.addEventListener('change', () => onAreasToggle(areasToggle.checked));
    onAreasToggle(areasToggle.checked);
    setOptionsOpen = initDropdown(optionsCell, optionsToggle, optionsPanel);
    initDropdown(networkCell, networkToggle, networkPanel);
    updateStepperButtons();
    updateTransferTimeHint();
}

/** The query the form holds; typed values are clamped to their bounds. */
export function readQuery() {
    const texts = Object.fromEntries(Object.entries(FIELDS).map(([key, input]) => [key, input.value]));
    const horizon = wholeTimetableInput.checked ? HORIZONS.wholeTimetable : HORIZONS.fourWeeks;
    return parseQuery(texts, transferTimeLimitEnabled, mode, horizon);
}

/**
 * Whether readQuery() is a search the backend accepts. If not, opens the Wait panel at the message saying why, since
 * the backend would only answer with its validation error (B52).
 */
export function checkQuery() {
    const valid = waitRangeIsValid(readQuery());
    showWaitRangeError(!valid);
    if (!valid) setOptionsOpen(true);
    return valid;
}

/** Sets the fields and the switches to a query, e.g. a link's. */
export function applyQuery(query) {
    Object.entries(FIELDS).forEach(([key, input]) => { input.value = query[key] ?? ''; });
    setTransferTimeLimitEnabled(query.waitLimited);
    setMode(query.mode);
    wholeTimetableInput.checked = query.horizon === HORIZONS.wholeTimetable;
    updateStepperButtons();
}

// Sets the default rather than the value, so a value the browser restores on reload stays
function initFields() {
    const defaults = defaultQuery();
    Object.entries(FIELDS).forEach(([key, input]) => {
        input.min = QUERY_BOUNDS[key].min;
        input.max = QUERY_BOUNDS[key].max;
        input.defaultValue = defaults[key] ?? '';
    });
}

// stepUp()/stepDown() fire no input event, so the buttons call this themselves
function updateStepperButtons() {
    const transfers = readQuery().maxTransfers;
    transferMinus.disabled = transfers <= QUERY_BOUNDS.maxTransfers.min;
    transferPlus.disabled = transfers >= QUERY_BOUNDS.maxTransfers.max;
}

function showWaitRangeError(shown) {
    transferTimeError.hidden = !shown;
    [minTransferTimeInput, maxTransferTimeInput].forEach(input => {
        input.classList.toggle('is-invalid', shown);
        input.setAttribute('aria-invalid', String(shown));
    });
}

function clearWaitRangeErrorIfValid() {
    if (waitRangeIsValid(readQuery())) showWaitRangeError(false);
}

function setTransferTimeLimitEnabled(enabled) {
    transferTimeLimitEnabled = enabled;
    transferTimeToggle.classList.toggle('is-on', transferTimeLimitEnabled);
    transferTimeToggle.setAttribute('aria-checked', String(transferTimeLimitEnabled));
    transferTimeWrap.hidden = !transferTimeLimitEnabled;
    updateTransferTimeHint();
    clearWaitRangeErrorIfValid();
}

// Sets every radio, also at the start: the browser may restore another one on reload, which the mode doesn't follow
function setMode(newMode) {
    mode = newMode;
    onModeSet(mode);
    modeInputs.forEach(input => { input.checked = input.value === mode; });
    networkValue.textContent = t(MODE_NAME_KEYS[mode]);
    const timed = hasTimes(readQuery());
    waitSettings.hidden = !timed;
    waitUnused.hidden = timed;
    // The network reach has no days, so the horizon means nothing there; the switch keeps its state for the other
    // modes, and says why it is off beside it as well as in its tooltip (#274)
    wholeTimetableInput.disabled = !timed;
    wholeTimetableUnused.hidden = timed;
    updateTransferTimeHint();
    clearWaitRangeErrorIfValid();
}

// The network reach ignores the waits (#281), so its cell says so instead of showing a range it doesn't use
function updateTransferTimeHint() {
    const query = readQuery();
    const timed = hasTimes(query);
    transferTimeHint.classList.toggle('is-off', !timed || !transferTimeLimitEnabled);
    transferTimeHint.textContent = timed ? waitHint(query) : t('options.waitUnusedShort');
}
