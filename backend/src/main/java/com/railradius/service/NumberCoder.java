package com.railradius.service;

import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * Packs numbers into few bytes: each is a few yes/no decisions, each predicted from what followed the same contexts
 * before. The packing half of {@code frontend/js/table-coder.js}, which unpacks: both compute the same doubles, so
 * neither may change alone.
 */
final class NumberCoder {

    private static final double LIMIT = 11;
    private static final int STEPS = 4096;
    private static final int MOST_SEEN = 250;
    private static final int MOST_LESSONS = 1000;
    private static final int SETS = 1 << 16;
    private static final int SECOND_SET = 1 << 15;
    private static final int MOST_CONTEXTS = 16;
    private static final double LEAST_ODDS = 0.0005;
    private static final double MOST_ODDS = 0.9995;
    private static final double LEAST_SENT = 0.0004;
    private static final double MOST_SENT = 0.9996;
    private static final double[] SQUASHED = new double[STEPS + 1];
    private static final double[] STRETCHED = new double[STEPS];
    private static final double[] RATE = new double[256];
    private static final double[] SURE = new double[256];

    static {
        for (int i = 0; i <= STEPS; i++) SQUASHED[i] = 1 / (1 + exp(-((double) i / STEPS * 2 - 1) * LIMIT));
        for (int i = 0, at = 0; i < STEPS; i++) {
            // The inverse of the table above
            while (at < STEPS && SQUASHED[at + 1] < (i + 0.5) / STEPS) at++;
            STRETCHED[i] = ((double) at / STEPS * 2 - 1) * LIMIT;
        }
        for (int times = 0; times < RATE.length; times++) {
            RATE[times] = 1 / (times + 1.6);
            SURE[times] = 4.0 * times / (times + 1.5);
        }
    }

    private final int tableBits;
    private final float[] odds;
    private final byte[] times;
    private final byte[] checks;
    // Where each set's weights begin, 0 for none yet; the count of its lessons follows them
    private final int[] sets;
    private double[] weights;
    private int weightsEnd;
    private final int[] slots = new int[MOST_CONTEXTS];
    private final double[] inputs = new double[2 * MOST_CONTEXTS + 1];
    private byte[] bytes = new byte[256];
    private int length;
    private long low;
    private long high = 0xFFFFFFFFL;

    /** @param tableBits how many contexts it keeps apart, the same for the coder that unpacks */
    NumberCoder(int tableBits) {
        this.tableBits = tableBits;
        this.odds = new float[1 << tableBits];
        Arrays.fill(odds, 0.5f);
        this.times = new byte[1 << tableBits];
        this.checks = new byte[1 << tableBits];
        this.sets = new int[SETS];
        this.weights = new double[1 << 12];
        this.weightsEnd = 1;
    }

    private NumberCoder(NumberCoder other) {
        this.tableBits = other.tableBits;
        this.odds = other.odds.clone();
        this.times = other.times.clone();
        this.checks = other.checks.clone();
        this.sets = other.sets.clone();
        this.weights = other.weights.clone();
        this.weightsEnd = other.weightsEnd;
    }

    /** Another coder that knows what this one learnt. */
    NumberCoder branch() {
        return new NumberCoder(this);
    }

    static int hash(int a, int b) {
        int mixed = (a ^ (b << 16 | b >>> 16)) * 0x9E3779B1 ^ b * 0x85EBCA6B;
        return (mixed ^ mixed >>> 15) * 0xC2B2AE35;
    }

    /** The bytes with their CRC-32 behind them, by which the page tells a damaged or cut file from a whole one. */
    static byte[] sealed(byte[] content) {
        CRC32 crc = new CRC32();
        crc.update(content);
        byte[] sealed = Arrays.copyOf(content, content.length + Integer.BYTES);
        int value = (int) crc.getValue();
        for (int i = 0; i < Integer.BYTES; i++) {
            sealed[content.length + i] = (byte) (value >>> 24 - 8 * i);
        }
        return sealed;
    }

    /** What was packed since the start or the last call; the coder keeps what it learnt. */
    byte[] finish() {
        // The fewest bytes that tell the range: zeros follow the end
        for (int count = 1; count <= 4; count++) {
            long unit = 1L << 32 - 8 * count;
            long value = (low + unit - 1) / unit * unit;
            if (value > high) continue;
            for (int i = 0; i < count; i++) write((int) (value >> 24 - 8 * i));
            break;
        }
        while (length > 0 && bytes[length - 1] == 0) length--;
        byte[] packed = Arrays.copyOf(bytes, length);
        length = 0;
        low = 0;
        high = 0xFFFFFFFFL;
        return packed;
    }

    /** A decision whose chance of being true is given, and teaches nothing. */
    void bit(boolean bit, double one) {
        long middle = low + (long) Math.floor((high - low) * one);
        if (bit) high = middle; else low = middle + 1;
        while (((low ^ high) & 0xFF000000L) == 0) {
            write((int) (high >>> 24));
            low = low << 8 & 0xFFFFFFFFL;
            high = (high << 8 | 255) & 0xFFFFFFFFL;
        }
    }

    /**
     * One decision: kind (below 8) and node tell which, contexts what may predict it, choice (below 64) picks a set of
     * weights.
     */
    void decide(int kind, int node, boolean bit, int choice, int... contexts) {
        int count = contexts.length;
        int used = 2 * count + 1;
        int known = 0;
        for (int i = 0; i < count; i++) {
            int hashed = hash(contexts[i] + i * 0x1F357BD1, node << 5 | kind);
            int slot = hashed >>> 32 - tableBits;
            byte check = (byte) hashed;
            slots[i] = slot;
            if (checks[slot] != check) {
                checks[slot] = check;
                odds[slot] = 0.5f;
                times[slot] = 0;
            }
            int seen = times[slot] & 0xFF;
            double one = odds[slot];
            inputs[2 * i] = seen == 0 ? 0 : STRETCHED[(int) (one * STEPS)];
            inputs[2 * i + 1] = seen == 0 ? 0 : (one * 2 - 1) * SURE[seen];
            if (seen > 0) known = i + 1;
        }
        inputs[used - 1] = 0.4;
        int place = kind << 12 | Math.min(node, 63);
        int first = set(place | choice << 6, used);
        int second = set(SECOND_SET | place | known << 6, used);
        double sum = 0;
        for (int i = 0; i < used; i++) sum += (weights[first + i] + weights[second + i]) * inputs[i];
        double predicted = squash(sum);
        bit(bit, Math.min(Math.max(predicted, LEAST_SENT), MOST_SENT));
        learn(first, used, bit, predicted);
        learn(second, used, bit, predicted);
        for (int i = 0; i < count; i++) {
            int slot = slots[i];
            int seen = times[slot] & 0xFF;
            // Doubles until stored, as JavaScript computes
            double before = odds[slot];
            double one = before + ((bit ? 1 : 0) - before) * RATE[seen];
            odds[slot] = (float) Math.min(Math.max(one, LEAST_ODDS), MOST_ODDS);
            if (seen < MOST_SEEN) times[slot]++;
        }
    }

    /** A number, 0 and up: its count of digits, then those after the first. */
    void number(int kind, int number, int choice, int... contexts) {
        int value = number + 1;
        int digits = 32 - Integer.numberOfLeadingZeros(value);
        for (int digit = 1; digit <= digits; digit++) decide(kind, digit, digit < digits, choice, contexts);
        int read = 1;
        for (int digit = digits - 2; digit >= 0; digit--) {
            boolean bit = (value >> digit & 1) == 1;
            decide(kind, 32 + (digits << 7 | Math.min(read, 63)), bit, choice, contexts);
            read = read * 2 + (bit ? 1 : 0);
        }
    }

    /** A number below count, each as likely as the others. */
    void even(int value, int count) {
        int from = 0;
        while (count > 1) {
            int half = count / 2;
            boolean inFirst = value < from + half;
            bit(inFirst, (double) half / count);
            if (!inFirst) from += half;
            count = inFirst ? half : count - half;
        }
    }

    private void learn(int set, int used, boolean bit, double predicted) {
        double lessons = weights[set + used];
        double step = ((bit ? 1 : 0) - predicted) * (0.002 + 0.02 / (1 + lessons * 0.05));
        if (lessons < MOST_LESSONS) weights[set + used] = lessons + 1;
        for (int i = 0; i < used; i++) weights[set + i] += step * inputs[i];
    }

    /** A set belongs to one count of inputs. */
    private int set(int key, int used) {
        if (sets[key] == 0) {
            if (weightsEnd + used + 1 > weights.length) weights = Arrays.copyOf(weights, weights.length * 2);
            Arrays.fill(weights, weightsEnd, weightsEnd + used - 1, 0.6 / (used - 1));
            sets[key] = weightsEnd;
            weightsEnd += used + 1;
        }
        return sets[key];
    }

    private void write(int value) {
        if (length == bytes.length) bytes = Arrays.copyOf(bytes, length * 2);
        bytes[length++] = (byte) value;
    }

    private static double squash(double x) {
        return SQUASHED[(int) Math.round((Math.min(Math.max(x, -LIMIT), LIMIT) / LIMIT + 1) * (STEPS / 2.0))];
    }

    /** e^x of basic arithmetic, which every browser rounds alike. */
    private static double exp(double x) {
        double term = 1;
        double sum = 1;
        double part = x / 1024;
        for (int i = 1; i < 12; i++) {
            term *= part / i;
            sum += term;
        }
        for (int i = 0; i < 10; i++) sum *= sum;
        return sum;
    }
}
