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
package io.ikanos.spec.consumes;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * The rules every local contract file of a consumed adapter follows: the descriptor set of
 * {@code grpc}, the SDL schema of {@code graphql}, the model of {@code smithy}, the OpenAPI
 * document of {@code oas} and the files its {@code $ref}s name. A contract is a regular file inside
 * the capability's directory, named by a relative path: an absolute path, a {@code ..} that leaves
 * the directory and a symbolic link that points outside it are refused, and so is a file larger
 * than {@link #MAX_CONTRACT_BYTES}.
 */
public final class ContractFiles {

    /** Largest contract file read. */
    public static final long MAX_CONTRACT_BYTES = 16L * 1024 * 1024;

    private ContractFiles() {
    }

    /**
     * Resolves {@code path} against {@code from}, which must lie inside {@code base}.
     *
     * @param base the capability's directory, absolute and normalized
     * @param from the directory a relative path is resolved against ({@code base}, or the
     *        directory of the file holding a reference)
     * @param path the relative path, already free of placeholders and of any {@code file:} prefix
     * @param what the field, for messages ({@code Consumed gRPC adapter 'x' descriptorSet})
     * @return the resolved, normalized path
     * @throws IllegalArgumentException for a path that is absolute, leaves {@code base} or links
     *         outside it
     */
    public static Path contained(Path base, Path from, String path, String what) {
        String outside = what + " '" + path
                + "' must be a relative path inside the capability's directory";
        Path file;
        try {
            file = Path.of(path);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException(outside, e);
        }
        if (file.isAbsolute() || file.getRoot() != null || path.startsWith("/")
                || path.startsWith("\\")) {
            throw new IllegalArgumentException(outside);
        }
        Path resolved = from.resolve(file).normalize();
        if (!resolved.startsWith(base)) {
            throw new IllegalArgumentException(outside);
        }
        if (Files.exists(resolved)) {
            try {
                if (!resolved.toRealPath().startsWith(base.toRealPath())) {
                    throw new IllegalArgumentException(outside
                            + ": it links outside the directory");
                }
            } catch (IOException e) {
                throw new IllegalArgumentException(what + " cannot read '" + resolved + "': "
                        + e.getMessage(), e);
            }
        }
        return resolved;
    }

    /**
     * Reads a contract file resolved by {@link #contained}.
     *
     * @throws IllegalArgumentException when it is not a regular file, is larger than
     *         {@link #MAX_CONTRACT_BYTES} or cannot be read
     */
    public static byte[] read(Path file, String what) {
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException(what + " cannot read '" + file
                    + "': not a regular file");
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] bytes = in.readNBytes((int) MAX_CONTRACT_BYTES + 1);
            if (bytes.length > MAX_CONTRACT_BYTES) {
                throw new IllegalArgumentException(what + " is more than " + MAX_CONTRACT_BYTES
                        + " bytes");
            }
            return bytes;
        } catch (IOException e) {
            throw new IllegalArgumentException(what + " cannot read '" + file + "': "
                    + e.getMessage(), e);
        }
    }
}
