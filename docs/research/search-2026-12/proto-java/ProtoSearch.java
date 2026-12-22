import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// The Rust prototype (proto-rs/src/main.rs) line for line in Java, to compare the languages on one algorithm.
// java ProtoSearch.java <dir> <startsFile> <outFile|-> <reps> [maxT]
public final class ProtoSearch {
    static final int MAX_WAIT = 180 * 60, MIN_WAIT = 0, DAY = 86400, NO_LEG = -1, ROUNDS = 6, PERIODS = 9;
    static final int IDX_BITS = 28, T_BITS = 18;
    // FL28 files (one bit per day of a 4-week horizon) have no Sundays or Mondays to wrap: a day later is m << 1
    static final int MAGIC_DAYS28 = 0x464c3238;
    final long sun, mon, all;

    static long sundays() {
        long m = 0;
        for (int p = 0; p < PERIODS; p++) m |= 1L << (p * 7 + 6);
        return m;
    }

    static long mondays() {
        long m = 0;
        for (int p = 0; p < PERIODS; p++) m |= 1L << (p * 7);
        return m;
    }

    long fwd(long m) {
        long s = m & sun;
        return (((m & ~sun) << 1) | (s >>> 6) | (s << 1)) & all;
    }

    long back(long m) {
        long x = m & mon;
        return ((m & ~mon) >>> 1) | (x << 6) | (x >>> 1);
    }

    static int clampDiff(int from, int to) {
        int m = (to - from) / 60;
        if (m < -60) m += 1440;
        return Math.max(m, 0) * 60;
    }

    // data
    final int ns, nt;
    final int[] tfe, evSt, dep, arr, evTrip, dstart, dtime, devent;
    final byte[] leave;
    final long[] tmask;

    ProtoSearch(byte[] bytes) {
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int[] h = ints(b, 4);
        boolean days28 = h[0] == MAGIC_DAYS28;
        sun = days28 ? 0 : sundays();
        mon = days28 ? 0 : mondays();
        all = days28 ? (1L << 28) - 1 : (1L << 63) - 1;
        ns = h[1];
        nt = h[2];
        int ne = h[3];
        tfe = ints(b, nt + 1);
        evSt = ints(b, ne);
        dep = ints(b, ne);
        arr = ints(b, ne);
        leave = new byte[ne];
        b.get(leave);
        tmask = new long[nt];
        b.asLongBuffer().get(tmask);
        evTrip = new int[ne];
        for (int t = 0; t < nt; t++) for (int e = tfe[t]; e < tfe[t + 1]; e++) evTrip[e] = t;
        int[] cnt = new int[ns + 1];
        for (int e = 0; e < ne; e++) if (ok(e)) cnt[evSt[e] + 1]++;
        for (int s = 0; s < ns; s++) cnt[s + 1] += cnt[s];
        dstart = cnt.clone();
        int[] fill = cnt;
        long[] key = new long[dstart[ns]];
        for (int e = 0; e < ne; e++) {
            if (ok(e)) key[fill[evSt[e]]++] = (long) Math.floorMod(dep[e], DAY) << 32 | e;
        }
        for (int s = 0; s < ns; s++) Arrays.sort(key, dstart[s], dstart[s + 1]);
        dtime = new int[key.length];
        devent = new int[key.length];
        for (int i = 0; i < key.length; i++) {
            dtime[i] = (int) (key[i] >>> 32);
            devent[i] = (int) key[i];
        }
    }

    private boolean ok(int e) {
        return dep[e] != NO_LEG && leave[e] != 0 && tmask[evTrip[e]] != 0;
    }

    private static int[] ints(ByteBuffer b, int n) {
        int[] a = new int[n];
        b.asIntBuffer().get(a);
        b.position(b.position() + 4 * n);
        return a;
    }

    static final class Arrs {
        int n;
        int[] st = new int[1024], t = new int[1024], d = new int[1024];
        long[] mask = new long[1024];

        void push(int s, int tt, int dd, long m) {
            if (n == st.length) {
                int c = n * 2;
                st = Arrays.copyOf(st, c);
                t = Arrays.copyOf(t, c);
                d = Arrays.copyOf(d, c);
                mask = Arrays.copyOf(mask, c);
            }
            st[n] = s;
            t[n] = tt;
            d[n] = dd;
            mask[n] = m;
            n++;
        }
    }

    // scratch
    int[] best;
    long[] reached;
    int[] touched = new int[1024];
    int touchedN;
    int[] res;
    int[] resTouched;
    int resTouchedN;
    Arrs cur = new Arrs(), next = new Arrs();
    long[] keys = new long[1024];
    int[] win = new int[64];
    long statsRides, statsArrs;

    void initScratch() {
        best = new int[dep.length];
        Arrays.fill(best, Integer.MAX_VALUE);
        reached = new long[dep.length];
        res = new int[ns * ROUNDS];
        Arrays.fill(res, Integer.MAX_VALUE);
        resTouched = new int[ns];
    }

    void reset() {
        for (int i = 0; i < touchedN; i++) {
            best[touched[i]] = Integer.MAX_VALUE;
            reached[touched[i]] = 0;
        }
        touchedN = 0;
        for (int i = 0; i < resTouchedN; i++) Arrays.fill(res, resTouched[i] * ROUNDS, resTouched[i] * ROUNDS + ROUNDS,
                Integer.MAX_VALUE);
        resTouchedN = 0;
        statsRides = 0;
        statsArrs = 0;
    }

    private void touch(int e) {
        if (touchedN == touched.length) touched = Arrays.copyOf(touched, touchedN * 2);
        touched[touchedN++] = e;
    }

    void ride(int start, int e, int d0, long mask, int k) {
        if (d0 >= best[e] && (mask & ~reached[e]) == 0) return;
        if (best[e] == Integer.MAX_VALUE) touch(e);
        if (d0 < best[e]) best[e] = d0;
        reached[e] |= mask;
        statsRides++;
        int end = tfe[evTrip[e] + 1];
        int dep0 = dep[e];
        int dur = d0;
        for (int j = e + 1; j < end; j++) {
            if (arr[j] == NO_LEG) break;
            dur += clampDiff(dep[j - 1], arr[j]);
            if (dur >= best[j] && (mask & ~reached[j]) == 0) break;
            if (best[j] == Integer.MAX_VALUE) touch(j);
            if (dur < best[j]) best[j] = dur;
            reached[j] |= mask;
            int st = evSt[j];
            if (st != start) {
                int a = dep0 + (dur - d0);
                long cm = mask;
                for (int x = Math.floorDiv(a, DAY); x > 0; x--) cm = fwd(cm);
                next.push(st, Math.floorMod(a, DAY), dur, cm);
                int r = st * ROUNDS;
                if (res[r + ROUNDS - 1] == Integer.MAX_VALUE && allMax(r)) resTouched[resTouchedN++] = st;
                if (dur < res[r + k]) res[r + k] = dur;
            }
            if (dep[j] == NO_LEG || leave[j] == 0) break;
            dur += clampDiff(arr[j], dep[j]);
        }
    }

    private boolean allMax(int r) {
        for (int i = 0; i < ROUNDS; i++) if (res[r + i] != Integer.MAX_VALUE) return false;
        return true;
    }

    void search(int start, int maxT) {
        reset();
        next.n = 0;
        for (int p = dstart[start]; p < dstart[start + 1]; p++) {
            int e = devent[p];
            ride(start, e, 0, tmask[evTrip[e]], 0);
        }
        for (int k = 1; k <= maxT; k++) {
            Arrs sw = cur;
            cur = next;
            next = sw;
            next.n = 0;
            statsArrs += cur.n;
            int n = cur.n;
            for (int i = 0; i < n; i++) {
                if (cur.t[i] >= DAY - MAX_WAIT) cur.push(cur.st[i], cur.t[i] - DAY, cur.d[i], fwd(cur.mask[i]));
            }
            if (keys.length < cur.n) keys = new long[cur.n * 2];
            for (int i = 0; i < cur.n; i++) {
                keys[i] = (long) cur.st[i] << (T_BITS + IDX_BITS) | (long) (cur.t[i] + DAY) << IDX_BITS | i;
            }
            Arrays.sort(keys, 0, cur.n);
            int i = 0;
            while (i < cur.n) {
                long st = keys[i] >>> (T_BITS + IDX_BITS);
                int z = i;
                while (z < cur.n && keys[z] >>> (T_BITS + IDX_BITS) == st) z++;
                transfer(start, i, z, (int) st, k);
                i = z;
            }
        }
    }

    void transfer(int start, int g0, int g1, int s, int k) {
        int a0 = dstart[s], a1 = dstart[s + 1];
        if (a0 == a1) return;
        long idxMask = (1L << IDX_BITS) - 1;
        // locals: Java can't prove that writes to win don't change cur's arrays, so it would reload them
        final int[] ct = cur.t, cd = cur.d;
        final long[] cmask = cur.mask;
        final long[] ks = keys;
        int[] wn = win;
        int n = 0;
        int hi = g0;
        for (int p = a0; p < a1; p++) {
            int dt = dtime[p];
            while (hi < g1 && ct[(int) (ks[hi] & idxMask)] <= dt - MIN_WAIT) {
                int a = (int) (ks[hi] & idxMask);
                int sa = ct[a] - cd[a];
                long ma = cmask[a];
                int w = 0;
                for (int x = 0; x < n; x++) {
                    int m = wn[x];
                    if (!(ct[m] - cd[m] <= sa && (cmask[m] & ~ma) == 0)) wn[w++] = m;
                }
                n = w;
                if (n == wn.length) wn = Arrays.copyOf(wn, n * 2);
                wn[n++] = a;
                hi++;
            }
            int w = 0;
            for (int x = 0; x < n; x++) if (ct[wn[x]] >= dt - MAX_WAIT) wn[w++] = wn[x];
            n = w;
            if (n == 0) continue;
            int e = devent[p];
            int t = evTrip[e];
            int off = Math.floorDiv(dep[e], DAY);
            long cal = tmask[t];
            for (int x = 0; x < off; x++) cal = fwd(cal);
            long covered = 0;
            while (true) {
                int bi = -1;
                int bs = Integer.MIN_VALUE;
                for (int x = 0; x < n; x++) {
                    int m = wn[x];
                    int sm = ct[m] - cd[m];
                    if ((cmask[m] & cal & ~covered) != 0 && sm > bs) {
                        bs = sm;
                        bi = m;
                    }
                }
                if (bi < 0) break;
                long bm = cmask[bi] & cal & ~covered;
                covered |= bm;
                long tm = bm;
                for (int x = 0; x < off; x++) tm = back(tm);
                tm &= tmask[t];
                if (tm != 0) ride(start, e, cd[bi] + (dt - ct[bi]), tm, k);
            }
        }
        win = wn;
    }

    List<String> resultLines(List<String> ids) {
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < resTouchedN; i++) {
            int st = resTouched[i];
            StringBuilder line = new StringBuilder(ids.get(st));
            int prev = Integer.MAX_VALUE;
            for (int k = 0; k < ROUNDS; k++) {
                int v = res[st * ROUNDS + k];
                if (v < prev) {
                    line.append(' ').append(k).append(':').append(v / 60);
                    prev = v;
                }
            }
            rows.add(line.toString());
        }
        rows.sort(null);
        return rows;
    }

    public static void main(String[] args) throws IOException {
        long t0 = System.nanoTime();
        ProtoSearch p = new ProtoSearch(Files.readAllBytes(Path.of(args[0], "flat.bin")));
        List<String> ids = Files.readAllLines(Path.of(args[0], "stations.txt"), StandardCharsets.UTF_8);
        Map<String, Integer> byId = new HashMap<>();
        for (int i = 0; i < ids.size(); i++) byId.put(ids.get(i), i);
        System.err.printf("load ms %d%n", (System.nanoTime() - t0) / 1_000_000);
        List<String> starts = Files.readAllLines(Path.of(args[1]), StandardCharsets.UTF_8).stream()
                .filter(l -> !l.isEmpty()).toList();
        int reps = Integer.parseInt(args[3]);
        int maxT = args.length > 4 ? Integer.parseInt(args[4]) : 5;
        p.initScratch();
        BufferedWriter out = args[2].equals("-") ? null : Files.newBufferedWriter(Path.of(args[2]));
        double[] best = new double[starts.size()];
        Arrays.fill(best, Double.MAX_VALUE);
        for (int r = 0; r < reps; r++) {
            for (int i = 0; i < starts.size(); i++) {
                long n0 = System.nanoTime();
                p.search(byId.get(starts.get(i)), maxT);
                double ms = (System.nanoTime() - n0) / 1e6;
                best[i] = Math.min(best[i], ms);
                if (r == 0) {
                    if (out != null) {
                        out.write("## " + starts.get(i) + "\n");
                        for (String line : p.resultLines(ids)) out.write(line + "\n");
                    }
                    System.err.printf("%s ms %.1f rides %d arrs %d stations %d%n", starts.get(i), ms, p.statsRides,
                            p.statsArrs, p.resTouchedN);
                }
            }
        }
        if (out != null) out.close();
        double[] b = best.clone();
        Arrays.sort(b);
        System.out.printf("p50 %.1f p95 %.1f sum %.1f%n", b[b.length / 2], b[(int) Math.ceil(b.length * 0.95) - 1],
                Arrays.stream(b).sum());
    }
}
