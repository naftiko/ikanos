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
package io.ikanos.spec.consumes.sql;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.ikanos.spec.consumes.s3.AwsCredentialChainAuthenticationSpec;

/**
 * Cloud login of a {@code consumes: type: sql} entry ({@code connection.authentication}): the
 * engine asks the cloud it runs in for a short-lived token and signs in with it in place of a
 * password. The credential comes from where the engine runs, never from the capability.
 *
 * <p>{@code region} and {@code clientId} may hold {@code {{…}}} placeholders, resolved from the
 * capability bindings like the other values of the connection.</p>
 */
public class SqlAuthenticationSpec {

    /** Amazon RDS and Aurora, with the standard AWS credential chain. */
    public static final String AWS = AwsCredentialChainAuthenticationSpec.TYPE;

    /** Google Cloud SQL and AlloyDB, with the application default credentials. */
    public static final String GCP = "gcpIam";

    /** Azure databases, with a Microsoft Entra workload or managed identity. */
    public static final String AZURE = "azureEntra";

    /** The accepted values of {@code type}. */
    public static final List<String> TYPES = List.of(AWS, GCP, AZURE);

    /** {@code service: cloudSql}, the default of {@code gcpIam}. */
    public static final String SERVICE_CLOUD_SQL = "cloudSql";

    /** {@code service: alloyDb}. */
    public static final String SERVICE_ALLOY_DB = "alloyDb";

    private final AtomicReference<String> type = new AtomicReference<>();
    private final AtomicReference<String> region = new AtomicReference<>();
    private final AtomicReference<String> service = new AtomicReference<>();
    private final AtomicReference<String> clientId = new AtomicReference<>();

    public SqlAuthenticationSpec() {
    }

    public SqlAuthenticationSpec(String type) {
        this.type.set(type);
    }

    /** @return {@code awsCredentialChain}, {@code gcpIam} or {@code azureEntra} */
    public String getType() {
        return type.get();
    }

    public void setType(String type) {
        this.type.set(type);
    }

    /** @return the AWS region of the database, or {@code null} to read it in the host name */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getRegion() {
        return region.get();
    }

    public void setRegion(String region) {
        this.region.set(region);
    }

    /** @return {@code cloudSql} or {@code alloyDb}, or {@code null} for {@code cloudSql} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getService() {
        return service.get();
    }

    public void setService(String service) {
        this.service.set(service);
    }

    /** @return the client ID of a user-assigned Azure identity, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientId() {
        return clientId.get();
    }

    public void setClientId(String clientId) {
        this.clientId.set(clientId);
    }
}
