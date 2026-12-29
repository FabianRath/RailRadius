package com.railradius.service;

import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.IntStream;

/**
 * The different words of the stations' names, sorted, and per word the ascending positions of the stations that have
 * it. A trigram index finds the words that contain a typed one, so not every word is looked at.
 */
record StationWordIndex(List<String> words, List<int[]> positions, Map<String, int[]> wordsByGram) {

    static final StationWordIndex EMPTY = new StationWordIndex(List.of(), List.of(), Map.of());
    private static final int GRAM_LENGTH = 3;

    /** How a typed word is looked for in the words of the names. */
    enum Match { WHOLE, START, INSIDE, WHOLE_WITH_ERROR, START_WITH_ERROR }

    /** @param wordsByPosition the words of each station's names */
    static StationWordIndex of(List<Set<String>> wordsByPosition) {
        Map<String, IntList> positionsByWord = new TreeMap<>();
        for (int position = 0; position < wordsByPosition.size(); position++) {
            for (String word : wordsByPosition.get(position)) {
                positionsByWord.computeIfAbsent(word, k -> new IntList()).add(position);
            }
        }
        List<String> words = List.copyOf(positionsByWord.keySet());
        List<int[]> positions = positionsByWord.values().stream().map(IntList::toArray).toList();
        return new StationWordIndex(words, positions, byGram(words));
    }

    private static Map<String, int[]> byGram(List<String> words) {
        Map<String, IntList> found = new HashMap<>();
        for (int i = 0; i < words.size(); i++) {
            String word = words.get(i);
            for (int start = 0; start + GRAM_LENGTH <= word.length(); start++) {
                IntList withGram = found.computeIfAbsent(word.substring(start, start + GRAM_LENGTH),
                        k -> new IntList());
                // The words' numbers only rise, so a word's repeated trigram is the last one added
                if (withGram.size() == 0 || withGram.get(withGram.size() - 1) != i) withGram.add(i);
            }
        }
        Map<String, int[]> wordsByGram = new HashMap<>(found.size() * 2);
        found.forEach((gram, list) -> wordsByGram.put(gram, list.toArray()));
        return wordsByGram;
    }

    /** The positions below the end of the stations that have every typed word, each matched so. */
    BitSet stationsWith(List<String> typed, Match match, int end) {
        BitSet stations = new BitSet(end);
        stations.set(0, end);
        boolean isOneOfSeveral = typed.size() > 1;
        for (String word : typed) {
            BitSet having = new BitSet(end);
            matching(word, match, isOneOfSeveral).forEach(i -> {
                for (int position : positions.get(i)) having.set(position);
            });
            stations.and(having);
            if (stations.isEmpty()) break;
        }
        return stations;
    }

    private IntStream matching(String typed, Match match, boolean isOneOfSeveral) {
        return switch (match) {
            case WHOLE -> beginningWith(typed).limit(1).filter(i -> words.get(i).equals(typed));
            case START -> beginningWith(typed);
            // One or two letters are inside most names, so beside other words they have to begin one
            case INSIDE -> isOneOfSeveral && typed.length() < GRAM_LENGTH ? beginningWith(typed)
                    : maybeContaining(typed).filter(i -> words.get(i).contains(typed));
            case WHOLE_WITH_ERROR -> beginningWithOrWithError(typed, true, isOneOfSeveral);
            case START_WITH_ERROR -> beginningWithOrWithError(typed, false, false);
        };
    }

    /** The words that begin so follow each other, the typed one itself first. */
    private IntStream beginningWith(String typed) {
        int found = Collections.binarySearch(words, typed);
        return IntStream.range(found < 0 ? -found - 1 : found, words.size())
                .takeWhile(i -> words.get(i).startsWith(typed));
    }

    private IntStream beginningWithOrWithError(String typed, boolean whole, boolean besideOthers) {
        if (!StationWords.mayHaveError(typed, besideOthers)) return beginningWith(typed);
        return IntStream.concat(beginningWith(typed), IntStream.range(0, words.size())
                .filter(i -> StationWords.isWithError(typed, words.get(i), whole)));
    }

    /** Every word containing the typed one contains each of its trigrams, so the rarest trigram's list suffices. */
    private IntStream maybeContaining(String typed) {
        if (typed.length() < GRAM_LENGTH) return IntStream.range(0, words.size());
        int[] rarest = null;
        for (int start = 0; start + GRAM_LENGTH <= typed.length(); start++) {
            int[] withGram = wordsByGram.get(typed.substring(start, start + GRAM_LENGTH));
            if (withGram == null) return IntStream.empty();
            if (rarest == null || withGram.length < rarest.length) rarest = withGram;
        }
        return IntStream.of(rarest);
    }
}
