// The running days of converted trains that don't run every day, from running-days.txt (#245): sources without days
// give none, so a train runs daily unless a line there, checked against the operator's announcements, says otherwise.
// A line may cover only the part of a train up to a station: a train whose through coaches run on some days only
// (VNR's MR1 runs to Nanning every day and on to Beijing on Tuesdays and Fridays) is then a trip for its whole run
// and one for that part, each on its own days.
import { ruleLines, slugOf } from './stations.mjs';

const DAY_NAMES = ['Mo', 'Tu', 'We', 'Th', 'Fr', 'Sa', 'Su'];

/**
 * The source's lines of the file: [{ number, days: [7 booleans, Monday first], lastStop? }].
 * Format: source;train;days[;last station], days as Mo,We,Fr or ranges such as Mo-Fr.
 */
export function readRunningDays(file, source) {
  const rules = [];
  for (const { line, fields } of ruleLines(file)) {
    const [lineSource, number, days, lastStop, ...rest] = fields;
    if (!days || rest.length > 0) throw new Error(`Bad line in ${file}: ${line}`);
    if (lineSource === source) rules.push({ number, days: parseDays(days, line), lastStop: lastStop || undefined });
  }
  return rules;
}

/**
 * The timetable with the rules applied: a train's days set, and for a rule with a last station a trip of the train
 * up to there added after it, with the ID <train>~<station's stop ID>. A rule naming a train or station the
 * timetable lacks fails, and so does a part that runs on a day its whole train (daily without a rule) or another of
 * its parts runs too, which would run it twice.
 */
export function applyRunningDays(timetable, rules) {
  const trains = timetable.trains.map(train => ({ ...train }));
  const byNumber = new Map(trains.map(train => [train.number, train]));
  const parts = [];
  for (const rule of rules) {
    const train = byNumber.get(rule.number);
    if (!train) throw new Error(`running-days.txt names ${rule.number}, which the timetable lacks`);
    if (!rule.lastStop) {
      train.days = rule.days;
      continue;
    }
    const end = train.stops.findIndex(stop => stop.name === rule.lastStop);
    if (end < 1) throw new Error(`running-days.txt: ${rule.number} has no stop ${rule.lastStop} after its first`);
    parts.push({ ...train, id: `${train.number}~${slugOf(rule.lastStop)}`, days: rule.days,
      stops: train.stops.slice(0, end + 1) });
  }
  for (const [i, part] of parts.entries()) {
    const others = [byNumber.get(part.number), ...parts.slice(0, i).filter(other => other.number === part.number)];
    if (part.days.some((runs, day) => runs && others.some(other => other.days?.[day] ?? true))) {
      throw new Error(`running-days.txt: ${part.id} runs on a day ${part.number} runs too`);
    }
  }
  return { ...timetable, trains: [...trains, ...parts] };
}

function parseDays(text, line) {
  const days = DAY_NAMES.map(() => false);
  for (const item of text.split(',').map(field => field.trim())) {
    const [from, to = from] = item.split('-').map(name => DAY_NAMES.indexOf(name));
    if (from < 0 || to < from) throw new Error(`Bad days in running-days.txt: ${line}`);
    for (let day = from; day <= to; day++) days[day] = true;
  }
  return days;
}
