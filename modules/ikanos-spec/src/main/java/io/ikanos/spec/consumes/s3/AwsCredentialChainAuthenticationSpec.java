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
package io.ikanos.spec.consumes.s3;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.ikanos.spec.consumes.http.AuthenticationSpec;

/**
 * The standard AWS credential chain ({@code authentication: {type: awsCredentialChain}}) of a
 * {@code type: s3} entry: Java system properties, {@code AWS_*} environment variables, web
 * identity (EKS service accounts), the shared credentials and config files ({@code AWS_PROFILE}),
 * ECS container credentials and the EC2 instance metadata service, in that order. The credentials
 * come from where the engine runs, never from the capability.
 *
 * <p>Only the S3 entry reads it ({@link S3AuthenticationDeserializer}); it is not a subtype of
 * {@link AuthenticationSpec}'s polymorphic {@code type}, so the other consumed adapters never
 * accept it.</p>
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NONE) // read by S3AuthenticationDeserializer, not by name
public class AwsCredentialChainAuthenticationSpec extends AuthenticationSpec {

    /** Value of {@code type} for this credential. */
    public static final String TYPE = "awsCredentialChain";

    public AwsCredentialChainAuthenticationSpec() {
        super(TYPE);
    }
}
