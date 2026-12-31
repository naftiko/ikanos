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
package io.ikanos.cli;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Compose;
import org.snakeyaml.engine.v2.common.FlowStyle;
import org.snakeyaml.engine.v2.nodes.MappingNode;
import org.snakeyaml.engine.v2.nodes.Node;
import org.snakeyaml.engine.v2.nodes.NodeTuple;
import org.snakeyaml.engine.v2.nodes.ScalarNode;
import io.ikanos.engine.consumes.oauth2.SignInException;
import io.ikanos.engine.util.FileLocations;
import io.ikanos.spec.util.BindingSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Where {@code ikanos auth login} keeps a login: the file the adapter's {@code login} bind reads,
 * or the one {@code --output} names. Only that key changes; the file is replaced in one move and
 * is readable by its owner only, where the file system allows.
 */
final class LoginStore {

    private final Path file;
    private final String key;
    private final String afterwards;

    private LoginStore(Path file, String key, String afterwards) {
        this.file = file;
        this.key = key;
        this.afterwards = afterwards;
    }

    /**
     * @param reference the {@code login} field, exactly one {@code binds} reference
     * @param binds     the capability's binds, imports resolved
     * @param output    the file to use rather than the bind's, or {@code null}
     * @throws SignInException when no bind declares the key, or its source is not a local file and
     *                         no {@code output} is named
     */
    static LoginStore of(String reference, List<BindingSpec> binds, Path output) {
        String name = reference.substring(2, reference.length() - 2);
        BindingSpec bind = null;
        String key = null;
        for (BindingSpec candidate : binds) {
            Map<String, String> keys = candidate.getKeys() == null
                    || candidate.getKeys().getKeys() == null ? Map.of()
                            : candidate.getKeys().getKeys();
            String prefix = candidate.getNamespace() + ".";
            String declared = keys.containsKey(name) ? name
                    : name.startsWith(prefix) ? name.substring(prefix.length()) : null;
            if (declared != null && keys.containsKey(declared)) {
                // The last one, as {{KEY}} reads it
                bind = candidate;
                key = keys.get(declared);
            }
        }
        if (bind == null) {
            throw new SignInException("login: no bind declares " + reference);
        }
        String location = bind.getLocation() == null || bind.getLocation().isBlank() ? null
                : bind.getLocation();
        boolean local = location != null
                && location.toLowerCase(Locale.ROOT).startsWith("file:");
        String source = location == null ? "the environment variable " + key
                : "the key " + key + " of " + location;
        if (output == null && !local) {
            throw new SignInException("login: " + reference + " is read from " + source + ", which"
                    + " this command does not write. Name a file with --output, then put its "
                    + key + " value there");
        }
        return output == null
                ? new LoginStore(FileLocations.toPath(location), key, "")
                : new LoginStore(output, key, " " + reference + " is read from " + source
                        + ": put the value of " + key + " there, then delete the file.");
    }

    /** @return where the login is, and what is left to do; never the login */
    String describe() {
        return "The login is in " + file + ", under " + key + "." + afterwards;
    }

    /**
     * Does all that {@link #write} does but the last step, which replaces the file: a login that
     * cannot be kept is a lost one, so this comes before the user signs in.
     *
     * @return what the user should know of the file before it is replaced, or {@code null}
     * @throws SignInException saying why the key cannot be set
     */
    String check() throws IOException {
        Path target = target();
        if (!Files.isDirectory(target.getParent())) {
            throw new SignInException("no directory " + target.getParent() + " to keep the login"
                    + " in: create it first");
        }
        Path temporary = null;
        try {
            temporary = prepare(target, with(target, "{}"));
        } catch (FileSystemException e) {
            throw new SignInException("the login cannot be kept in " + target + " ("
                    + e.getClass().getSimpleName() + "): run this command as a user who can write"
                    + " in its directory, or name another file with --output");
        } finally {
            if (temporary != null) {
                Files.deleteIfExists(temporary);
            }
        }
        return Files.exists(target) && readByOthers(target) ? target + " can be read by others than"
                + " its owner now, and only by its owner once it holds the login. If the capability"
                + " runs as another user, name another file with --output" : null;
    }

    /** Sets the key to {@code value}, creating the file when there is none. */
    void write(String value) throws IOException {
        Path target = target();
        // Read now rather than before the user signed in: it may have changed since
        String after = with(target, value);
        Path temporary = prepare(target, after);
        try {
            move(temporary, target);
        } catch (FileSystemException e) {
            // A mounted or locked file, say. The temporary one stays: it has the only copy
            throw new SignInException(target + " could not be replaced ("
                    + e.getClass().getSimpleName() + "). Its new content, with the login, is in "
                    + temporary + ": put it in place, then delete that file");
        }
    }

    /** A new file beside {@code target} that holds {@code text}, for its owner only. */
    private static Path prepare(Path target, String text) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".ikanos-login", ".tmp");
        try {
            // Before the secret is written
            restrict(temporary, target);
            Files.writeString(temporary, text);
            return temporary;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temporary);
            throw e;
        }
    }

    /** Whether an account that is not its owner can read the file. */
    private static boolean readByOthers(Path file) throws IOException {
        if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
            return permissions.contains(PosixFilePermission.GROUP_READ)
                    || permissions.contains(PosixFilePermission.OTHERS_READ);
        }
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
        if (acl == null) {
            return false;
        }
        for (AclEntry entry : acl.getAcl()) {
            if (entry.type() == AclEntryType.ALLOW
                    && entry.permissions().contains(AclEntryPermission.READ_DATA)
                    && !entry.principal().equals(acl.getOwner())) {
                return true;
            }
        }
        return false;
    }

    /** The file itself, not a link to it, which the move would replace. */
    private Path target() throws IOException {
        return Files.exists(file) ? file.toRealPath() : file.toAbsolutePath().normalize();
    }

    /** The text of the file with the key set to {@code value}. */
    private String with(Path target, String value) throws IOException {
        String before = Files.exists(target) ? Files.readString(target) : null;
        return isYaml() ? yaml(before, value) : json(before, value);
    }

    private boolean isYaml() {
        String name = file.getFileName().toString();
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private String json(String before, String value) throws IOException {
        Map<String, Object> content = before == null || before.isBlank() ? new LinkedHashMap<>()
                : parsed(before, false);
        content.put(key, value);
        return IkanosMappers.json().writerWithDefaultPrettyPrinter().writeValueAsString(content)
                + "\n";
    }

    /** Edits the text, so that comments, order and style stay, and checks nothing else changed. */
    private String yaml(String before, String value) throws IOException {
        String scalar = "'" + value.replace("'", "''") + "'";
        String line = "'" + key.replace("'", "''") + "': " + scalar + "\n";
        if (before == null || before.isBlank()) {
            return line;
        }
        String after = null;
        Node root = null;
        try {
            root = new Compose(LoadSettings.builder().setUseMarks(true).build())
                    .composeString(before).orElse(null);
        } catch (RuntimeException e) {
            // Refused below, by the parser that names the place
        }
        if (root == null) {
            // Only comments
            after = parsed(before, true).isEmpty() ? withNewline(before) + line : null;
        } else if (root instanceof MappingNode mapping) {
            for (NodeTuple entry : mapping.getValue()) {
                if (entry.getKeyNode() instanceof ScalarNode name && name.getValue().equals(key)
                        && entry.getValueNode().getStartMark().isPresent()
                        && entry.getValueNode().getEndMark().isPresent()) {
                    // The marks count code points
                    int start = before.offsetByCodePoints(0,
                            entry.getValueNode().getStartMark().get().getIndex());
                    int end = before.offsetByCodePoints(0,
                            entry.getValueNode().getEndMark().get().getIndex());
                    String replaced = before.substring(start, end);
                    after = before.substring(0, start)
                            + (start > 0 && before.charAt(start - 1) == ':' ? " " : "") + scalar
                            + (replaced.endsWith("\n") ? "\n" : "") + before.substring(end);
                }
            }
            if (after == null && mapping.getFlowStyle() == FlowStyle.BLOCK) {
                after = withNewline(before) + line;
            }
        }
        Map<String, Object> expected = parsed(before, true);
        expected.put(key, value);
        try {
            if (after != null && Objects.equals(expected, parsed(after, true))) {
                return after;
            }
        } catch (IOException e) {
            // Refused below
        }
        throw new SignInException(file + " could not be changed without changing something else."
                + " Name another file with --output, then put its " + key + " value there");
    }

    private static String withNewline(String text) {
        return text.endsWith("\n") ? text : text + "\n";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parsed(String text, boolean yaml) throws IOException {
        try {
            ObjectMapper mapper = yaml ? IkanosMappers.yaml() : IkanosMappers.json();
            JsonNode content = mapper.readTree(text);
            if (content == null || content.isMissingNode() || content.isNull()) {
                // Nothing but comments, say
                return new LinkedHashMap<>();
            }
            if (content.isObject()) {
                return new LinkedHashMap<>(mapper.convertValue(content, Map.class));
            }
        } catch (JacksonException e) {
            // Without the cause, whose message may quote a secret of the file
        }
        throw new SignInException(file + " does not hold keys and values, in "
                + (yaml ? "YAML" : "JSON") + ": not changed");
    }

    /**
     * For its owner only, the one the replaced file had. On Windows, for that owner and the user
     * who runs this, who may differ from it.
     */
    private static void restrict(Path temporary, Path target) throws IOException {
        boolean exists = Files.exists(target);
        if (Files.getFileAttributeView(temporary, PosixFileAttributeView.class) != null) {
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"));
            if (exists && !Files.getOwner(target).equals(Files.getOwner(temporary))) {
                try {
                    Files.setOwner(temporary, Files.getOwner(target));
                } catch (FileSystemException e) {
                    throw new SignInException(target + " belongs to " + Files.getOwner(target)
                            + ", who could no longer read it: run this command as that user, or"
                            + " name another file with --output");
                }
            }
            return;
        }
        AclFileAttributeView acl =
                Files.getFileAttributeView(temporary, AclFileAttributeView.class);
        if (acl != null) {
            // Ours too, which the owner may be without: a file made as an administrator
            Set<UserPrincipal> readers = new LinkedHashSet<>(List.of(acl.getOwner()));
            if (exists) {
                readers.add(Files.getOwner(target));
            }
            String domain = System.getenv("USERDOMAIN");
            if (domain != null) {
                try {
                    // With its domain: a local account may have the same name
                    readers.add(temporary.getFileSystem().getUserPrincipalLookupService()
                            .lookupPrincipalByName(domain + "\\"
                                    + System.getProperty("user.name")));
                } catch (IOException e) {
                    // A service account, say: the new file's owner is then the account itself
                }
            }
            acl.setAcl(readers.stream().map(reader -> AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW).setPrincipal(reader)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()).toList());
        }
    }
}
