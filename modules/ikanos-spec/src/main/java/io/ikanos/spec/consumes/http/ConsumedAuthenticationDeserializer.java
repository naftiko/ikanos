/**
 * Copyright 2025-2026 Naftiko
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.ikanos.spec.consumes.http;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.jsontype.TypeDeserializer;

/**
 * Reads the {@code authentication} of a consumed HTTP, MCP, gRPC, GraphQL or Smithy adapter
 * (#1217, #1295).
 *
 * <p>{@code type: oauth2} means a different thing on each side: an exposed adapter validates the
 * tokens callers send ({@link OAuth2AuthenticationSpec}), a consumed adapter fetches its own
 * ({@link ConsumedOAuth2AuthenticationSpec}). The schema tells them apart by parent, but
 * {@link AuthenticationSpec}'s subtypes can map a name to one class only. This deserializer picks
 * the consumed class for {@code oauth2} and leaves every other type to {@link AuthenticationSpec}.</p>
 */
public class ConsumedAuthenticationDeserializer extends ValueDeserializer<AuthenticationSpec> {

    @Override
    public AuthenticationSpec deserialize(JsonParser parser, DeserializationContext ctx) {
        JsonNode node = parser.objectReadContext().readTree(parser);
        if (node == null || node.isNull()) {
            return null;
        }
        JsonNode type = node.get("type");
        if (type != null && ConsumedOAuth2AuthenticationSpec.TYPE.equals(type.asString())) {
            return ctx.readTreeAsValue(node, ConsumedOAuth2AuthenticationSpec.class);
        }
        if (node.has("lazy")) {
            // Ignored as an unknown field, it would send the credential it says to hold back
            return ctx.reportInputMismatch(AuthenticationSpec.class, "lazy is for a consumed"
                    + " authentication of type oauth2, not " + (type == null ? "this one"
                            : type.asString()));
        }
        if (node.has("propagation") || node.has("tokenExchange")) {
            // Ignored as unknown fields, they would send one credential for every caller (#1631)
            return ctx.reportInputMismatch(AuthenticationSpec.class, "propagation and"
                    + " tokenExchange are for a consumed authentication of type oauth2, not "
                    + (type == null ? "this one" : type.asString()));
        }
        return ctx.readTreeAsValue(node, AuthenticationSpec.class);
    }

    /**
     * The property is polymorphic, so Jackson calls this rather than {@link #deserialize}; the
     * type is resolved above, not by {@link AuthenticationSpec}'s subtypes.
     */
    @Override
    public Object deserializeWithType(JsonParser parser, DeserializationContext ctx,
            TypeDeserializer typeDeserializer) {
        return deserialize(parser, ctx);
    }

}
