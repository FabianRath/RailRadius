package com.railradius.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The tag filters of all copies {@link OsmExtractFilter} writes, looked up by string number: a block's strings are
 * compared with the rules' keys and values once, its objects' tags only by their numbers.
 */
final class OsmTagRules {

    // A rule takes one bit of an int
    private static final int MAX_RULES = Integer.SIZE;

    /** Matches a tag with one of the keys and one of the values, or any value when there are none. */
    private record Rule(OsmPbfSections.Type type, List<byte[]> keys, List<byte[]> values) {

        /** Reads osmium's form: n, w or r for the type of object, "/", keys and perhaps "=" and values, with commas. */
        static Rule parse(String expression) {
            OsmPbfSections.Type type = switch (expression.substring(0, Math.min(2, expression.length()))) {
                case "n/" -> OsmPbfSections.Type.NODE;
                case "w/" -> OsmPbfSections.Type.WAY;
                case "r/" -> OsmPbfSections.Type.RELATION;
                default -> throw new IllegalArgumentException("Not a filter for n/, w/ or r/: " + expression);
            };
            if (expression.contains("*") || expression.contains("!=")) {
                throw new IllegalArgumentException("Only key,key and key,key=value,value are supported: " + expression);
            }
            String[] parts = expression.substring(2).split("=", 2);
            return new Rule(type, list(parts[0]), parts.length == 1 ? List.of() : list(parts[1]));
        }

        private static List<byte[]> list(String words) {
            return Arrays.stream(words.split(",", -1)).map(w -> w.strip().getBytes(StandardCharsets.UTF_8)).toList();
        }
    }

    private final List<Rule> rules = new ArrayList<>();

    /** Adds one copy's filters and returns their bits by type of object. */
    int[] add(List<String> expressions) {
        int[] bitsByType = new int[OsmPbfSections.Type.values().length];
        for (String expression : expressions) {
            if (rules.size() == MAX_RULES) throw new IllegalArgumentException("More than " + MAX_RULES + " filters");
            Rule rule = Rule.parse(expression);
            bitsByType[rule.type().ordinal()] |= 1 << rules.size();
            rules.add(rule);
        }
        return bitsByType;
    }

    /** Sets the bit at every string of the block that is one of the words; whether there was one. */
    private static boolean mark(OsmPbfBlock block, List<byte[]> words, int[] rulesByString, int bit) {
        boolean found = false;
        for (int s = 0; s < rulesByString.length; s++) {
            for (byte[] word : words) {
                if (!block.stringEquals(s, word)) continue;
                rulesByString[s] |= bit;
                found = true;
            }
        }
        return found;
    }

    /** The rules a block's strings fit, by string number. */
    final class InBlock {
        private final int[] keyRules, valueRules;
        private final int possible;

        InBlock(OsmPbfBlock block) {
            keyRules = new int[block.stringCount()];
            valueRules = new int[block.stringCount()];
            int withKey = 0;
            int withValue = 0;
            for (int r = 0; r < rules.size(); r++) {
                Rule rule = rules.get(r);
                int bit = 1 << r;
                if (mark(block, rule.keys(), keyRules, bit)) withKey |= bit;
                if (rule.values().isEmpty()) {
                    for (int s = 0; s < valueRules.length; s++) valueRules[s] |= bit;
                    withValue |= bit;
                } else if (mark(block, rule.values(), valueRules, bit)) {
                    withValue |= bit;
                }
            }
            possible = withKey & withValue;
        }

        /** Rules that some object in the block may match. */
        int possible() {
            return possible;
        }

        /** Rules a tag matches. */
        int matching(int key, int value) {
            return keyRules[key] & valueRules[value];
        }
    }
}
