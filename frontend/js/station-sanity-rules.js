// DOM-free rules of the admin panel's Stations tab (#129): the lines of station-overrides.txt folded by the ## heading
// they stand under, so a few hundred hidden bus stops take one row until opened.

/**
 * The overrides without a group, then one folder per group in the order the file first names it, each with its
 * overrides and a count per action.
 */
export function groupOverrides(overrides) {
    const loose = [];
    const folders = new Map();
    for (const override of overrides) {
        if (override.group == null) {
            loose.push(override);
            continue;
        }
        if (!folders.has(override.group)) folders.set(override.group, { name: override.group, overrides: [] });
        folders.get(override.group).overrides.push(override);
    }
    return { loose, folders: [...folders.values()] };
}

/** "412 stops: 410 hide, 2 checked", actions by how often they occur. */
export function folderSummary(folder) {
    const counts = new Map();
    for (const override of folder.overrides) counts.set(override.action, (counts.get(override.action) ?? 0) + 1);
    const actions = [...counts].sort((a, b) => b[1] - a[1]).map(([action, count]) => `${count} ${action}`);
    const stops = folder.overrides.length === 1 ? 'stop' : 'stops';
    return `${folder.overrides.length} ${stops}: ${actions.join(', ')}`;
}
