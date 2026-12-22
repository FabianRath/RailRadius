// The notice that reached stations can be clicked (#251), after the first search that reaches any. Held in page memory
// only, so it comes back on the next visit and no storage key is written.
const hint = document.getElementById('clickHint');
let offered = false;

export function initClickHint() {
    document.getElementById('clickHintClose').addEventListener('click', dismissClickHint);
}

/** Shows the notice the first time it is offered in this page visit, never again after. */
export function offerClickHint() {
    if (offered) return;
    offered = true;
    hint.hidden = false;
}

/** Closed by its button or by a station's details opening: either way the visitor found out. */
export function dismissClickHint() {
    hint.hidden = true;
}
