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
package io.ikanos.engine.exposes;

import java.util.Map;
import io.ikanos.engine.events.AgentSchedules;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.ObjectWriter;

/**
 * Who owns the schedules a caller creates at run time (#1558), for any adapter that exposes
 * operations on them: what {@code list} and {@code cancel} compare, and what
 * {@code maxPerPrincipal} counts.
 *
 * <p>The owner is a key made of tagged parts, so that two callers never get the same one:</p>
 *
 * <ul>
 * <li>{@code ["issuer", <iss>, "sub", <sub>]}: a validated token that names its issuer and a
 * subject. The key does not name the adapter: the caller is one owner on every adapter of the
 * capability.</li>
 * <li>{@code ["adapter", <namespace>, "sub", <iss or null>, <sub>]}: a subject whose issuer is
 * not known, which says nothing of the same subject on another adapter.</li>
 * <li>{@code ["adapter", <namespace>, "client_id", <iss or null>, <client_id>]}: a token without
 * a subject. It names a client, not the person who may be behind it, so it never spans
 * adapters, and a client is never the subject spelled like it.</li>
 * <li>{@code ["adapter", <namespace>, "forwarded", <identity>]}: the identity a trusted gateway
 * forwarded, which comes with no issuer.</li>
 * <li>{@code ["adapter", <namespace>, "shared"]}: every caller of an adapter that opted in to
 * one shared owner ({@code schedules.sharedOwner}).</li>
 * </ul>
 *
 * <p>The key is a JSON array: its strings are quoted and escaped, so no value can be read as two
 * parts, or two as one. It is written in ASCII, so a store keeps apart two values that differ
 * only in characters its encoding would replace.</p>
 *
 * <p>Any other caller is refused. The owner of a task is another one, which always names the
 * adapter ({@code AgentIdentityResolver.ownerOf}).</p>
 */
public final class ScheduleOwners {

    private static final String ISSUER = "issuer";
    private static final String ADAPTER = "adapter";
    private static final String SUBJECT = "sub";
    private static final String CLIENT = "client_id";
    private static final String FORWARDED = "forwarded";
    private static final String SHARED = "shared";

    private static final ObjectWriter ASCII = IkanosMappers.json().writer()
            .with(JsonWriteFeature.ESCAPE_NON_ASCII);

    private ScheduleOwners() {
    }

    /**
     * What an adapter knows of who is calling.
     *
     * @param guest whether the request was let through without a credential
     *        ({@code authentication.required: false})
     * @param claims the claims of the caller's validated token, or {@code null} without one
     * @param forwarded the identity a trusted gateway forwarded, or {@code null}
     */
    public record Caller(boolean guest, Map<String, Object> claims, String forwarded) {
    }

    /**
     * The principal schedules are created, listed and cancelled as.
     *
     * @param namespace the namespace of the adapter serving the request
     * @param sharedOwner whether the adapter declares that all its callers are one owner
     * @param caller who is calling
     * @throws AgentSchedules.RefusedException for a caller no schedule can belong to: one without
     *         a credential, one whose token names neither a subject nor a client, or one nothing
     *         names on an adapter that did not opt in to a shared owner
     */
    public static AgentSchedules.Principal resolve(String namespace, boolean sharedOwner,
            Caller caller) {
        if (caller.guest()) {
            throw new AgentSchedules.RefusedException("Schedules need a caller: this request"
                    + " carries no credential");
        }
        Map<String, Object> claims = caller.claims();
        String subject = claims == null ? null : text(claims.get(SUBJECT));
        String clientId = claims == null ? null : text(claims.get(CLIENT));
        if (sharedOwner) {
            return new AgentSchedules.Principal(key(ADAPTER, namespace, SHARED), subject,
                    clientId);
        }
        if (claims != null) {
            String issuer = text(claims.get("iss"));
            if (subject != null) {
                return new AgentSchedules.Principal(issuer != null
                        ? key(ISSUER, issuer, SUBJECT, subject)
                        : key(ADAPTER, namespace, SUBJECT, null, subject), subject, clientId);
            }
            if (clientId != null) {
                return new AgentSchedules.Principal(
                        key(ADAPTER, namespace, CLIENT, issuer, clientId), null, clientId);
            }
            throw new AgentSchedules.RefusedException("Schedules need a caller that outlives"
                    + " its token: this token names neither a subject (sub) nor a client"
                    + " (client_id)");
        }
        if (caller.forwarded() != null && !caller.forwarded().isBlank()) {
            return new AgentSchedules.Principal(
                    key(ADAPTER, namespace, FORWARDED, caller.forwarded()), caller.forwarded(),
                    null);
        }
        throw new AgentSchedules.RefusedException("Schedules need a caller: nothing in this"
                + " request says who is calling");
    }

    private static String text(Object claim) {
        return claim instanceof String value && !value.isBlank() ? value : null;
    }

    private static String key(String... parts) {
        return ASCII.writeValueAsString(parts);
    }
}
