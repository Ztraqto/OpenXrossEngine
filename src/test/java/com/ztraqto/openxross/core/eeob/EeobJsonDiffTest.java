package com.ztraqto.openxross.core.eeob;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class EeobJsonDiffTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void reportsKeyPathsWithoutValues() throws Exception {
        var before = mapper.readTree("{\"discord\":{\"token\":\"old-secret\",\"administratorIds\":[\"1\"]},\"editor\":{\"url\":\"a\"}}");
        var after = mapper.readTree("{\"discord\":{\"token\":\"new-secret\",\"administratorIds\":[\"1\"]},\"database\":{\"authToken\":\"x\"}}");

        List<String> changes = EeobJsonDiff.changedKeys(before, after);

        assertEquals(List.of("+ database", "- editor", "~ discord.token"), changes);
        assertFalse(String.join(",", changes).contains("secret"));
    }

    @Test
    void identicalDocumentsHaveNoChanges() throws Exception {
        var node = mapper.readTree("{\"a\":{\"b\":[1,2]}}");
        assertEquals(List.of(), EeobJsonDiff.changedKeys(node, node.deepCopy()));
    }
}
