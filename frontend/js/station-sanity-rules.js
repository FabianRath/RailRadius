// DOM-free rules of the admin panel's Stations tab (#129): its rows folded by the ## heading of station-overrides.txt
// or not-rail.txt they stand under, so a few hundred stops take one row until opened.

/** The items without a group, then one folder per group in the order the items first name it. */
export function groupByFolder(items) {
    const loose = [];
    const folders = new Map();
    for (const item of items) {
        if (item.group == null) {
            loose.push(item);
            continue;
        }
        if (!folders.has(item.group)) folders.set(item.group, { name: item.group, items: [] });
        folders.get(item.group).items.push(item);
    }
    return { loose, folders: [...folders.values()] };
}

/** "412 stops: 410 hide, 2 checked", counted by keyOf(item), the most frequent first. */
export function folderSummary(folder, keyOf) {
    const counts = new Map();
    for (const item of folder.items) counts.set(keyOf(item), (counts.get(keyOf(item)) ?? 0) + 1);
    const parts = [...counts].sort((a, b) => b[1] - a[1]).map(([key, count]) => `${count} ${key}`);
    const stops = folder.items.length === 1 ? 'stop' : 'stops';
    return `${folder.items.length} ${stops}: ${parts.join(', ')}`;
}
