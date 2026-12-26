package com.railradius.service;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Numbers different byte strings from 0 on, so the fields of a file are found again without making Strings of them. */
final class ByteTable {

    private static final VarHandle LONGS = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long HASH_FACTOR = 0x9E3779B97F4A7C15L;
    private static final int MIN_SLOTS = 64;
    private static final int BYTES_PER_KEY = 16;

    // Open addressing: number + 1 of the key in each slot, 0 for none; at most half of the slots are taken
    private int[] slots;
    private int[] hashes;
    // Where each key ends in keyBytes; it starts where the one before ends
    private int[] ends;
    private byte[] keyBytes;
    private int size;

    ByteTable(int expectedKeys) {
        int capacity = Math.max(MIN_SLOTS / 2, expectedKeys);
        slots = new int[Integer.highestOneBit(capacity * 2 - 1) * 2];
        hashes = new int[capacity];
        ends = new int[capacity];
        keyBytes = new byte[capacity * BYTES_PER_KEY];
    }

    int size() {
        return size;
    }

    /** The number of the key in {@code bytes} from {@code from} to before {@code to}, or -1 if it has none. */
    int find(byte[] bytes, int from, int to) {
        int hash = hash(bytes, from, to);
        int mask = slots.length - 1;
        for (int slot = hash & mask; slots[slot] != 0; slot = (slot + 1) & mask) {
            int key = slots[slot] - 1;
            if (hashes[key] == hash && Arrays.equals(keyBytes, start(key), ends[key], bytes, from, to)) return key;
        }
        return -1;
    }

    /** The number of the key, a new one if it has none yet. */
    int findOrAdd(byte[] bytes, int from, int to) {
        int known = find(bytes, from, to);
        if (known >= 0) return known;
        if (size == hashes.length) grow();
        int start = size == 0 ? 0 : ends[size - 1];
        int end = start + to - from;
        if (end > keyBytes.length) keyBytes = Arrays.copyOf(keyBytes, Math.max(end, keyBytes.length * 2));
        System.arraycopy(bytes, from, keyBytes, start, to - from);
        hashes[size] = hash(bytes, from, to);
        ends[size] = end;
        putInSlot(size);
        return size++;
    }

    private int start(int key) {
        return key == 0 ? 0 : ends[key - 1];
    }

    private void grow() {
        hashes = Arrays.copyOf(hashes, size * 2);
        ends = Arrays.copyOf(ends, size * 2);
        slots = new int[slots.length * 2];
        for (int key = 0; key < size; key++) putInSlot(key);
    }

    private void putInSlot(int key) {
        int mask = slots.length - 1;
        int slot = hashes[key] & mask;
        while (slots[slot] != 0) slot = (slot + 1) & mask;
        slots[slot] = key + 1;
    }

    private static int hash(byte[] bytes, int from, int to) {
        long hash = to - from;
        int at = from;
        for (; at + Long.BYTES <= to; at += Long.BYTES) {
            hash = (hash ^ (long) LONGS.get(bytes, at)) * HASH_FACTOR;
            hash ^= hash >>> 32;
        }
        long rest = 0;
        for (; at < to; at++) rest = rest << Byte.SIZE | bytes[at] & 0xFF;
        hash = (hash ^ rest) * HASH_FACTOR;
        return (int) (hash >>> 32);
    }
}
