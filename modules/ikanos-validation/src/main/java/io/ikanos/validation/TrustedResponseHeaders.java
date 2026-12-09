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
package io.ikanos.validation;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;

/**
 * The response headers a forward-mode REST resource may list in {@code trustedResponseHeaders}
 * (#1002): the engine refuses at load a list that names a header it never relays.
 */
public final class TrustedResponseHeaders {

    /**
     * Headers that only make sense on one connection (RFC 9110 section 7.6.1), and
     * {@code Content-Length}, which the server connector computes. Never relayed.
     */
    public static final Set<String> HOP_BY_HOP = Set.of("connection", "keep-alive", "proxy-connection",
            "te", "trailer", "transfer-encoding", "upgrade", "proxy-authenticate",
            "proxy-authorization", "content-length");

    /**
     * The other headers Restlet models as properties: its server connector refuses them as raw
     * headers, and the engine does not relay them (the server sets its own {@code Server},
     * {@code Via}, {@code Warning} is obsolete (RFC 9111), CORS belongs to the
     * exposed adapter, and the rest are request headers).
     */
    public static final Set<String> NOT_RELAYABLE = Set.of("server", "via", "warning",
            "set-cookie2", "authentication-info", "access-control-allow-credentials",
            "access-control-allow-headers", "access-control-allow-methods",
            "access-control-allow-origin", "access-control-expose-headers",
            "access-control-max-age", "access-control-request-headers",
            "access-control-request-method", "accept", "accept-charset", "accept-encoding",
            "accept-language", "accept-patch", "authorization", "cookie", "expect", "from", "host",
            "if-match", "if-modified-since", "if-none-match", "if-range", "if-unmodified-since",
            "max-forwards", "range", "referer", "user-agent");

    private TrustedResponseHeaders() {
    }

    /**
     * Checks a {@code trustedResponseHeaders} list when the capability loads.
     *
     * @param names the listed header names, or {@code null}
     * @param where the resource the list belongs to, for the error message
     * @throws IllegalArgumentException when an entry is blank or names a header that can never be
     *         relayed
     */
    public static void validate(List<String> names, String where) {
        if (names == null) {
            return;
        }
        for (String name : names) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("trustedResponseHeaders of " + where
                        + " has a blank entry. List header names only.");
            }
            String key = name.trim().toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP.contains(key)) {
                throw new IllegalArgumentException("trustedResponseHeaders of " + where
                        + " lists '" + name + "', a hop-by-hop header that forward mode never "
                        + "relays.");
            }
            if (NOT_RELAYABLE.contains(key)) {
                throw new IllegalArgumentException("trustedResponseHeaders of " + where
                        + " lists '" + name + "', a standard header that forward mode cannot "
                        + "relay.");
            }
        }
    }

    /**
     * Checks the {@code trustedResponseHeaders} of every forward-mode REST resource of a spec,
     * without loading it, for {@code ikanos validate}. The same check runs when the capability
     * loads.
     *
     * @param spec the capability spec, may be null
     * @return one message per resource whose list is refused, in declaration order
     */
    public static List<String> findErrors(IkanosSpec spec) {
        List<String> errors = new ArrayList<>();
        if (spec == null) {
            return errors;
        }
        List<ServerSpec> servers = new ArrayList<>();
        if (spec.getExposes() != null) {
            servers.addAll(spec.getExposes());
        }
        if (spec.getCapability() != null && spec.getCapability().getExposes() != null) {
            servers.addAll(spec.getCapability().getExposes());
        }
        for (ServerSpec server : servers) {
            if (!(server instanceof RestServerSpec rest) || rest.getResources() == null) {
                continue;
            }
            for (RestServerResourceSpec resource : rest.getResources().values()) {
                if (resource.getForward() == null) {
                    continue;
                }
                try {
                    validate(resource.getForward().getTrustedResponseHeaders(), "REST resource '"
                            + resource.getPath() + "' in '" + rest.getNamespace() + "'");
                } catch (IllegalArgumentException e) {
                    errors.add(e.getMessage());
                }
            }
        }
        return errors;
    }
}
