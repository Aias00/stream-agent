package org.streamagent.worker.skills;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.context.TextTerms;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Startup-only content loading. Runtime selection operates on immutable, bounded snapshots. */
final class SkillPackages {
    private static final int MAX_FILE_BYTES = 16_384, MAX_TOTAL_BYTES = 2_097_152;

    private SkillPackages() {}

    record Resource(String id, List<String> keywords, String text, String sha256) {
        Resource {
            keywords = List.copyOf(keywords);
        }

        boolean matches(String query) {
            return keywords.stream().anyMatch(query::contains);
        }
    }

    record Loaded(
            WorkerSkills.Definition definition,
            List<Resource> resources,
            int maxReferences,
            String packageSha256) {
        Loaded {
            resources = List.copyOf(resources);
        }

        static Loaded legacy(WorkerSkills.Definition definition) {
            return new Loaded(definition, List.of(), 0, "");
        }

        Map<String, Object> payload(String query) {
            var body = new LinkedHashMap<String, Object>();
            body.put("id", definition.id());
            body.put("revision", definition.revision());
            body.put("name", definition.name());
            body.put("instructions", definition.instructions());
            if (!packageSha256.isEmpty()) {
                String normalized = normalize(query == null ? "" : query);
                body.put("package_sha256", packageSha256);
                body.put(
                        "references",
                        resources.stream()
                                .filter(resource -> resource.matches(normalized))
                                .limit(maxReferences)
                                .map(
                                        resource ->
                                                Map.of(
                                                        "id",
                                                        resource.id(),
                                                        "sha256",
                                                        resource.sha256(),
                                                        "text",
                                                        resource.text()))
                                .toList());
            }
            return body;
        }
    }

    private record Catalog(int version, List<String> packages) {}

    private record Manifest(
            String id,
            long revision,
            String name,
            boolean enabled,
            List<String> allowedAgents,
            List<String> requiredTools,
            List<String> requiredPermissions,
            Integer maxReferences,
            List<Reference> references) {}

    private record Reference(String id, String path, List<String> keywords) {}

    static ObjectMapper reader(ObjectMapper json) {
        var reader =
                json.copy()
                        .enable(
                                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                                DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .enable(
                                com.fasterxml.jackson.core.JsonParser.Feature
                                        .STRICT_DUPLICATE_DETECTION);
        reader.getFactory()
                .setStreamReadConstraints(
                        com.fasterxml.jackson.core.StreamReadConstraints.builder()
                                .maxNestingDepth(24)
                                .build());
        return reader;
    }

    static List<Loaded> load(Path configured, ObjectMapper json) throws IOException {
        if (Files.isSymbolicLink(configured))
            throw new IllegalArgumentException("skill package root cannot be a symbolic link");
        // Open children relative to an anchored directory descriptor. NOFOLLOW_LINKS applies
        // at every directory and file, so a swapped child symlink cannot escape the package.
        Path canonicalRoot = configured.toRealPath();
        try (DirectoryStream<Path> directory = Files.newDirectoryStream(canonicalRoot)) {
            var loader =
                    new Loader(
                            directory instanceof SecureDirectoryStream<Path> root ? root : null,
                            canonicalRoot,
                            reader(json));
            var catalog =
                    loader.json.readValue(loader.read("catalog.json", 131_072), Catalog.class);
            if (catalog.version() != 1
                    || catalog.packages() == null
                    || catalog.packages().size() > 32
                    || new HashSet<>(catalog.packages()).size() != catalog.packages().size())
                throw new IllegalArgumentException("invalid skill package catalog");
            var loaded = new ArrayList<Loaded>();
            var ids = new HashSet<String>();
            for (String folder : catalog.packages()) {
                if (folder == null || !folder.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"))
                    throw new IllegalArgumentException("invalid skill package directory");
                Manifest manifest =
                        loader.json.readValue(
                                loader.read(folder + "/manifest.json", MAX_FILE_BYTES),
                                Manifest.class);
                var definition =
                        new WorkerSkills.Definition(
                                manifest.id(),
                                manifest.revision(),
                                manifest.name(),
                                loader.text(folder + "/SKILL.md"),
                                manifest.enabled(),
                                manifest.allowedAgents(),
                                manifest.requiredTools(),
                                manifest.requiredPermissions());
                if (!ids.add(definition.id()))
                    throw new IllegalArgumentException("duplicate skill package id");
                int limit = manifest.maxReferences() == null ? 2 : manifest.maxReferences();
                if (limit < 0
                        || limit > 4
                        || manifest.references() == null
                        || manifest.references().size() > 8)
                    throw new IllegalArgumentException("invalid skill reference budget");
                var resources = new ArrayList<Resource>();
                var referenceIds = new HashSet<String>();
                var paths = new HashSet<String>();
                for (Reference reference : manifest.references()) {
                    if (reference == null
                            || reference.id() == null
                            || !reference.id().matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                            || !referenceIds.add(reference.id())
                            || reference.path() == null
                            || !reference
                                    .path()
                                    .matches(
                                            "references/[A-Za-z0-9][A-Za-z0-9_.-]{0,63}\\.(md|txt)")
                            || !paths.add(reference.path())
                            || reference.keywords() == null
                            || reference.keywords().isEmpty()
                            || reference.keywords().size() > 16)
                        throw new IllegalArgumentException("invalid skill reference");
                    var keywords = new ArrayList<String>();
                    for (String keyword : reference.keywords()) {
                        if (keyword == null
                                || keyword.isBlank()
                                || TextTerms.characters(keyword) > 64)
                            throw new IllegalArgumentException("invalid skill reference keyword");
                        String normalized = normalize(keyword);
                        if (normalized.isBlank()
                                || TextTerms.characters(normalized) > 64
                                || keywords.contains(normalized))
                            throw new IllegalArgumentException("invalid skill reference keyword");
                        keywords.add(normalized);
                    }
                    String text = loader.text(folder + "/" + reference.path());
                    resources.add(
                            new Resource(reference.id(), keywords, text, TextTerms.hash(text)));
                }
                var snapshot = new LinkedHashMap<String, Object>();
                snapshot.put("definition", definition);
                snapshot.put("maxReferences", limit);
                snapshot.put("references", resources);
                snapshot.put("format", "skill-package-v1");
                loaded.add(
                        new Loaded(
                                definition,
                                resources,
                                limit,
                                TextTerms.hash(loader.json.writeValueAsString(snapshot))));
            }
            loader.verifySnapshot();
            return List.copyOf(loaded);
        }
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static final class Loader {
        private final SecureDirectoryStream<Path> root;
        private final Path canonicalRoot;
        private final ObjectMapper json;
        private final Map<Path, BasicFileAttributes> observed = new LinkedHashMap<>();
        private int totalBytes;

        Loader(SecureDirectoryStream<Path> root, Path canonicalRoot, ObjectMapper json) {
            this.root = root;
            this.canonicalRoot = canonicalRoot;
            this.json = json;
        }

        String text(String path) throws IOException {
            String value =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(read(path, MAX_FILE_BYTES)))
                            .toString();
            if (value.isBlank() || value.indexOf('\0') >= 0 || TextTerms.characters(value) > 4000)
                throw new IllegalArgumentException("invalid skill resource text");
            return value;
        }

        byte[] read(String relative, int maxBytes) throws IOException {
            return root == null
                    ? readPortable(relative, maxBytes)
                    : read(root, relative.split("/"), 0, maxBytes);
        }

        // macOS's JDK provider lacks SecureDirectoryStream. This fallback is for
        // operator-owned read-only deployment content; it rejects links and detectable
        // changes, but does not turn an attacker-writable mount into a sandbox.
        private byte[] readPortable(String relative, int maxBytes) throws IOException {
            Path candidate = canonicalRoot;
            observe(candidate, true);
            String[] components = relative.split("/");
            for (int i = 0; i < components.length; i++) {
                String component = components[i];
                validateComponent(component);
                candidate = candidate.resolve(component);
                observe(candidate, i < components.length - 1);
            }
            if (!candidate.toRealPath().equals(candidate) || !candidate.startsWith(canonicalRoot))
                throw new IllegalArgumentException("skill resource escapes package");
            if (observed.get(candidate).size() > maxBytes)
                throw new IllegalArgumentException("invalid skill resource file");
            byte[] bytes;
            try (var channel =
                    Files.newByteChannel(
                            candidate,
                            Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                bytes = readChannel(channel, maxBytes);
            }
            verifySnapshot();
            return bytes;
        }

        private void observe(Path path, boolean directory) throws IOException {
            var attributes =
                    Files.readAttributes(
                            path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink()
                    || (directory ? !attributes.isDirectory() : !attributes.isRegularFile())
                    || attributes.fileKey() == null)
                throw new IllegalArgumentException("invalid skill package path");
            var prior = observed.putIfAbsent(path, attributes);
            if (prior != null && !same(prior, attributes))
                throw new IllegalArgumentException("skill package changed during loading");
        }

        private static boolean same(BasicFileAttributes left, BasicFileAttributes right) {
            return !right.isSymbolicLink()
                    && left.isDirectory() == right.isDirectory()
                    && left.isRegularFile() == right.isRegularFile()
                    && Objects.equals(left.fileKey(), right.fileKey())
                    && left.size() == right.size()
                    && left.lastModifiedTime().equals(right.lastModifiedTime());
        }

        void verifySnapshot() throws IOException {
            for (var entry : observed.entrySet())
                if (!same(
                                entry.getValue(),
                                Files.readAttributes(
                                        entry.getKey(),
                                        BasicFileAttributes.class,
                                        LinkOption.NOFOLLOW_LINKS))
                        || !entry.getKey().toRealPath().equals(entry.getKey()))
                    throw new IllegalArgumentException("skill package changed during loading");
        }

        private static void validateComponent(String component) {
            if (component.equals(".")
                    || component.equals("..")
                    || !component.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,80}"))
                throw new IllegalArgumentException("invalid skill resource path");
        }

        private byte[] read(
                SecureDirectoryStream<Path> directory, String[] components, int at, int maxBytes)
                throws IOException {
            String component = components[at];
            validateComponent(component);
            Path name = Path.of(component);
            if (at < components.length - 1)
                try (var child = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                    return read(child, components, at + 1, maxBytes);
                }
            var attributes =
                    directory
                            .getFileAttributeView(
                                    name,
                                    java.nio.file.attribute.BasicFileAttributeView.class,
                                    LinkOption.NOFOLLOW_LINKS)
                            .readAttributes();
            if (!attributes.isRegularFile() || attributes.size() > maxBytes)
                throw new IllegalArgumentException("invalid skill resource file");
            try (var channel =
                    directory.newByteChannel(
                            name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                return readChannel(channel, maxBytes);
            }
        }

        private byte[] readChannel(java.nio.channels.SeekableByteChannel channel, int maxBytes)
                throws IOException {
            var bytes = new ByteArrayOutputStream();
            var buffer = ByteBuffer.allocate(4096);
            while (channel.read(buffer) != -1) {
                buffer.flip();
                int count = buffer.remaining();
                if (bytes.size() + count > maxBytes || totalBytes + count > MAX_TOTAL_BYTES)
                    throw new IllegalArgumentException("skill package byte budget exceeded");
                bytes.write(buffer.array(), 0, count);
                totalBytes += count;
                buffer.clear();
            }
            return bytes.toByteArray();
        }
    }
}
