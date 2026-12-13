# compare.py oracle proto : station sets, fewest transfers and minutes of a prototype's results against the server's
import gzip, re, sys

PATH = re.compile(r"\d+:\d+")
from collections import Counter


def read(path):
    op = gzip.open if path.endswith(".gz") else open
    res, cur = {}, None
    with op(path, "rt", encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line.startswith("## "):
                cur = res.setdefault(line[3:], {})
                continue
            parts = line.split(" ")
            n = len(parts)
            while n > 1 and PATH.fullmatch(parts[n - 1]):
                n -= 1
            paths = [tuple(int(x) for x in p.split(":")) for p in parts[n:]]
            if paths:
                cur[" ".join(parts[:n])] = paths
    return res


o, p = read(sys.argv[1]), read(sys.argv[2])
tot = Counter()
dk = Counter()
first_diff = Counter()
fast_diff = Counter()
for start in o:
    if start not in p:
        continue
    os_, ps = o[start], p[start]
    tot["starts"] += 1
    tot["oracle"] += len(os_)
    tot["proto"] += len(ps)
    for st, paths in os_.items():
        if st not in ps:
            tot["missing"] += 1
            continue
        q = ps[st]
        dk[q[0][0] - paths[0][0]] += 1
        if q[0][0] == paths[0][0]:
            diff = q[0][1] - paths[0][1]
            first_diff["=" if diff == 0 else min(max(diff, -61), 61) // 5 * 5] += 1
        diff = min(x[1] for x in q) - min(x[1] for x in paths)
        fast_diff[0 if diff == 0 else ("<-30" if diff < -30 else "-30..-1" if diff < 0 else "1..30" if diff <= 30 else ">30")] += 1
    for st in ps:
        if st not in os_:
            tot["extra"] += 1
n = tot["oracle"]
print(f"starts {tot['starts']} oracle stations {n} proto {tot['proto']} missing {tot['missing']} ({100*tot['missing']/max(n,1):.3f} %) extra {tot['extra']} ({100*tot['extra']/max(n,1):.3f} %)")
print("fewest transfers proto-oracle:", dict(sorted(dk.items())))
same = sum(first_diff.values())
print(f"minutes of fewest-transfer path, same k ({same}): equal {100*first_diff['=']/max(same,1):.2f} %, buckets", dict(sorted(first_diff.items(), key=lambda kv: (-999 if kv[0] == '=' else kv[0]))))
print("fastest path minutes proto-oracle:", dict(fast_diff))
