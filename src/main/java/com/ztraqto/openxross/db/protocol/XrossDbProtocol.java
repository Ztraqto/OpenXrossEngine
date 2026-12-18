package com.ztraqto.openxross.db.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.util.StdConverter;
import com.ztraqto.openxross.api.database.XrossDbKey;
import com.ztraqto.openxross.api.database.XrossDbMutation;

import java.util.List;

public final class XrossDbProtocol {

    public static final int VERSION = 1;

    private XrossDbProtocol() {
    }

    public record KeyRequest(String namespace, String collection, String key) {
    }

    public record WriteRequest(
            String namespace,
            String collection,
            String key,
            JsonNode payload,
            long expectedRevision
    ) {
    }

    public record DeleteRequest(
            String namespace,
            String collection,
            String key,
            long expectedRevision
    ) {
    }

    public record ScanRequest(String namespace, String collection, String afterKey, int limit) {
    }

    public record BatchRequest(@JsonDeserialize(contentConverter = MutationConverter.class) List<XrossDbMutation> mutations) {
    }

    private record WireMutation(XrossDbMutation.Operation operation, XrossDbKey key, JsonNode payload, long expectedRevision) {
    }

    private static final class MutationConverter extends StdConverter<WireMutation, XrossDbMutation> {
        @Override
        public XrossDbMutation convert(WireMutation input) {
            // Jackson decodes an explicit JSON null as NullNode, but DELETE requires an absent payload.
            JsonNode payload = input.payload();
            if (input.operation() == XrossDbMutation.Operation.DELETE && payload != null && payload.isNull()) {
                payload = null;
            }
            return new XrossDbMutation(input.operation(), input.key(), payload, input.expectedRevision());
        }
    }

    public record DeleteResponse(boolean deleted) {
    }

    public record HealthResponse(String status, int protocolVersion) {
    }

    public record ErrorResponse(String code, String message) {
    }
}
