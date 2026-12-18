package com.ztraqto.openxross.core.eeob;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.TreeSet;

/**
 * Lists which JSON keys changed between two documents without revealing values.
 * Output entries look like {@code "+ discord.token"}, {@code "- editor.url"},
 * {@code "~ database.authToken"}. Arrays and nodes deeper than {@link #MAX_DEPTH}
 * are compared as a whole.
 */
final class EeobJsonDiff {
    static final int MAX_DEPTH = 4;
    static final int MAX_ENTRIES = 40;

    private EeobJsonDiff() {
    }

    static List<String> changedKeys(JsonNode before, JsonNode after) {
        TreeSet<String> changes = new TreeSet<>();
        compare(before, after, "", 0, changes);
        List<String> result = new ArrayList<>(changes);
        if (result.size() > MAX_ENTRIES) {
            int hidden = result.size() - MAX_ENTRIES;
            result = new ArrayList<>(result.subList(0, MAX_ENTRIES));
            result.add("... " + hidden + " more");
        }
        return result;
    }

    private static void compare(JsonNode before, JsonNode after, String path, int depth, TreeSet<String> changes) {
        boolean hadBefore = before != null && !before.isMissingNode();
        boolean hasAfter = after != null && !after.isMissingNode();
        String label = path.isEmpty() ? "(root)" : path;
        if (!hadBefore && hasAfter) {
            changes.add("+ " + label);
            return;
        }
        if (hadBefore && !hasAfter) {
            changes.add("- " + label);
            return;
        }
        if (!hadBefore) return;
        if (before.isObject() && after.isObject() && depth < MAX_DEPTH) {
            TreeSet<String> keys = new TreeSet<>();
            before.fieldNames().forEachRemaining(keys::add);
            after.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) {
                compare(before.path(key), after.path(key), path.isEmpty() ? key : path + "." + key, depth + 1, changes);
            }
            return;
        }
        if (!before.equals(after)) changes.add("~ " + label);
    }

    /** Top-level keys of an object, for the initial provisioning notice. */
    static List<String> topLevelKeys(JsonNode node) {
        List<String> keys = new ArrayList<>();
        if (node != null && node.isObject()) {
            for (Iterator<String> iterator = node.fieldNames(); iterator.hasNext() && keys.size() < MAX_ENTRIES; ) {
                keys.add(iterator.next());
            }
        }
        return keys;
    }
}
