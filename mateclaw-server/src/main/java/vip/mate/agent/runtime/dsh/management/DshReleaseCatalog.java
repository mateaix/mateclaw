package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.nio.file.FileAlreadyExistsException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Official npm metadata and durable immutable dependency snapshots for managed SDKs. */
@Component
public class DshReleaseCatalog {
    public record Release(String version, String channel, String integrity, String nodeRange,
                          boolean managedPatch, String source, boolean prepared, String profile,
                          List<String> platforms) {}
    private static final Pattern EXACT_VERSION = Pattern.compile("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(?:-(?:0|[1-9][0-9]*|[0-9]*[A-Za-z-][0-9A-Za-z-]*)(?:\\.(?:0|[1-9][0-9]*|[0-9]*[A-Za-z-][0-9A-Za-z-]*))*)?(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?");
    private static final String PACKAGE = "@deepseek-ai/dsh";
    private static final String REGISTRY = "https://registry.npmjs.org/";
    private static final long MAX_LOCK_BYTES = 16 * 1024 * 1024;
    private final ObjectMapper mapper;
    private final Path root;

    public DshReleaseCatalog(@Value("${mateclaw.agent.runtime.dsh.install-root:${user.home}/.mateclaw/runtimes/deepseek-harness}") String root,
                             ObjectMapper mapper) {
        this.root = Path.of(root).toAbsolutePath().normalize().resolve("catalog");
        this.mapper = mapper;
    }

    public static List<Release> bootstrapReleases() {
        try {
            ObjectMapper mapper = new ObjectMapper();
            List<Release> releases = new ArrayList<>();
            bootstrap().path("releases").forEach(value -> releases.add(mapper.convertValue(value, Release.class)));
            return List.copyOf(releases);
        } catch (RuntimeException error) { throw new IllegalStateException("dsh.catalog_unavailable", error); }
    }

    private static JsonNode bootstrap() {
        try (var input = new ClassPathResource("dsh/release-catalog.json").getInputStream()) {
            return new ObjectMapper().readTree(input);
        } catch (IOException error) { throw new IllegalStateException("dsh.catalog_unavailable", error); }
    }

    public String recommendedVersion() { return bootstrap().path("recommendedVersion").asText(); }

    public synchronized List<Release> releases() {
        try {
            initialize();
            List<Release> releases = new ArrayList<>();
            Set<String> seen = new TreeSet<>();
            for (Release bootstrap : bootstrapReleases()) {
                releases.add(readRelease(bootstrap.version()));
                seen.add(bootstrap.version());
            }
            try (var paths = Files.list(root)) {
                for (Path path : paths.filter(path -> path.getFileName().toString().endsWith(".release.json")).sorted(Comparator.comparing(Path::toString)).toList()) {
                    Release release = mapper.readValue(readBounded(path), Release.class);
                    if (seen.add(release.version())) releases.add(readRelease(release.version()));
                }
            }
            return List.copyOf(releases);
        } catch (IOException error) { throw new IllegalStateException("dsh.catalog_unavailable", error); }
    }

    /** Metadata lookup for preflight never initializes or repairs the on-disk catalog. */
    public synchronized Release readOnlyRelease(String version) {
        exactVersion(version);
        try {
            if (Files.isSymbolicLink(root)) throw new IOException("dsh.catalog_symlink");
            if (Files.exists(descriptor(version))) return readRelease(version);
            return bootstrapReleases().stream().filter(release -> release.version().equals(version)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("dsh.unsupported_version"));
        } catch (IOException error) { throw new IllegalStateException("dsh.catalog_unavailable", error); }
    }

    public synchronized Release release(String version) {
        exactVersion(version);
        try {
            initialize();
            if (!Files.isRegularFile(descriptor(version))) throw new IllegalArgumentException("dsh.unsupported_version: add an exact official npm version first");
            return readRelease(version);
        } catch (IOException error) { throw new IllegalStateException("dsh.catalog_unavailable", error); }
    }

    /** Fetches metadata only; dependency resolution and scripts never run on the request thread. */
    public Release addVersion(String version) throws Exception {
        exactVersion(version);
        return addVersions(List.of(version)).getFirst();
    }

    /** Validates all remote metadata before publishing any new immutable descriptor. */
    public List<Release> addVersions(List<String> versions) throws Exception {
        if (versions == null || versions.size() > 8) throw new IllegalArgumentException("dsh.catalog_batch_invalid");
        List<String> requested = new ArrayList<>(versions);
        requested.forEach(DshReleaseCatalog::exactVersion);
        initialize();
        List<Release> staged = new ArrayList<>();
        for (String version : requested) {
            staged.add(Files.isRegularFile(descriptor(version)) ? readRelease(version)
                    : validatedMetadata(version, mapper.readTree(fetchMetadata(version))));
        }
        // Remote failure publishes nothing. A filesystem failure can leave additive verified entries.
        // Each individual descriptor is still durable and immutable, and old entries are never replaced.
        for (Release release : staged) {
            if (!Files.exists(descriptor(release.version()))) {
                write(descriptor(release.version()), mapper.writeValueAsBytes(release));
            }
        }
        List<Release> published = new ArrayList<>();
        for (String version : requested) published.add(readRelease(version));
        return List.copyOf(published);
    }

    private Release validatedMetadata(String version, JsonNode metadata) {
        String integrity = metadata.path("dist").path("integrity").asText();
        if (!PACKAGE.equals(metadata.path("name").asText()) || !version.equals(metadata.path("version").asText())
                || !officialTarball(metadata.path("dist").path("tarball").asText()) || !validIntegrity(integrity))
            throw new IllegalArgumentException("dsh.official_release_metadata_invalid");
        String nodeRange = metadata.path("engines").path("node").asText(">=24.9.0");
        if (nodeRange.isBlank() || nodeRange.length() > 200) throw new IllegalArgumentException("dsh.node_range_invalid");
        return new Release(version, version.contains("-") ? "prerelease" : "stable", integrity,
                nodeRange, true, "official-npm", false, "sdk", List.of("linux-x64", "darwin-arm64"));
    }

    protected String fetchMetadata(String version) throws Exception {
        return fetchOfficial("@deepseek-ai%2fdsh/" + version.replace("+", "%2B"));
    }

    /** Uses the same bounded transport as exact metadata, with no redirects or credentials. */
    protected String fetchDistributionTags() throws Exception {
        return fetchOfficial("-/package/@deepseek-ai%2fdsh/dist-tags");
    }

    private String fetchOfficial(String endpoint) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(REGISTRY + endpoint))
                .timeout(Duration.ofSeconds(20)).header("Accept", "application/json").GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var input = response.body()) {
            if (response.statusCode() != 200) throw new IOException("dsh.official_registry_unavailable: HTTP " + response.statusCode());
            FutureTask<byte[]> body = new FutureTask<>(() -> input.readNBytes(1024 * 1024 + 1));
            Thread reader = Thread.ofVirtual().name("dsh-registry-metadata").start(body);
            try {
                byte[] bytes = body.get(20, TimeUnit.SECONDS);
                if (bytes.length > 1024 * 1024) throw new IOException("dsh.official_metadata_too_large");
                return new String(bytes, StandardCharsets.UTF_8);
            } finally {
                body.cancel(true);
                reader.interrupt();
            }
        }
    }

    /** Resolves with scripts disabled, validates every artifact, then atomically freezes the lock. */
    public Path prepare(String version) throws Exception {
        Release release = release(version);
        Path lock = lockPath(version);
        if (Files.isRegularFile(lock)) {
            validateReleaseLock(release, mapper.readTree(readBounded(lock)));
            return lock;
        }
        Path staging = Files.createTempDirectory(root, ".resolve-");
        try {
            mapper.writeValue(staging.resolve("package.json").toFile(), manifest(release));
            resolveLock(staging);
            Path resolved = staging.resolve("package-lock.json");
            byte[] bytes = readBounded(resolved);
            validateReleaseLock(release, mapper.readTree(bytes));
            // Another process may have frozen a lock while this resolver was running. Never replace it.
            if (!Files.exists(lock)) {
                try { publish(resolved, lock); }
                catch (FileAlreadyExistsException ignored) { /* Keep the first frozen dependency graph. */ }
            }
            validateReleaseLock(release, mapper.readTree(readBounded(lock)));
            return lock;
        } finally {
            try (var paths = Files.walk(staging)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    protected void resolveLock(Path staging) throws Exception {
        DshPinnedInstaller.execute(List.of("npm", "install", "--package-lock-only", "--ignore-scripts", "--engine-strict",
                "--registry=" + REGISTRY, "--no-audit", "--no-fund"), staging, staging.resolve("resolve.log"), Duration.ofMinutes(3));
    }

    public Path lockForRelease(String version) throws Exception { return prepare(version); }

    static Map<String, Object> manifest(Release release) {
        return Map.of("name", "mateclaw-dsh-runtime", "version", "1.0.0", "private", true,
                "dependencies", Map.of(PACKAGE, release.version()), "engines", Map.of("node", release.nodeRange()));
    }

    public void validateLock(JsonNode lock) {
        JsonNode packages = lock.path("packages");
        if (!packages.isObject() || packages.size() < 2) throw new IllegalArgumentException("dsh.lock_invalid");
        Set<String> allowed = new TreeSet<>();
        bootstrap().path("allowedInstallScripts").forEach(value -> allowed.add(value.asText()));
        packages.fields().forEachRemaining(entry -> {
            if (entry.getKey().isEmpty()) return;
            JsonNode value = entry.getValue();
            if (!entry.getKey().startsWith("node_modules/") || entry.getKey().contains("../") || entry.getKey().contains("\\"))
                throw new IllegalArgumentException("dsh.lock_package_path_invalid");
            if (!officialTarball(value.path("resolved").asText()) || !validIntegrity(value.path("integrity").asText()))
                throw new IllegalArgumentException("dsh.lock_untrusted_artifact: " + entry.getKey());
            String name = entry.getKey().substring(entry.getKey().lastIndexOf("node_modules/") + "node_modules/".length());
            if (value.path("hasInstallScript").asBoolean(false) && !allowed.contains(name))
                throw new IllegalArgumentException("dsh.install_script_policy_required: " + name);
        });
    }

    private void validateReleaseLock(Release release, JsonNode lock) {
        validateLock(lock);
        JsonNode sdk = lock.path("packages").path("node_modules/" + PACKAGE);
        if (!release.version().equals(sdk.path("version").asText()) || !release.integrity().equals(sdk.path("integrity").asText())
                || !release.version().equals(lock.path("packages").path("").path("dependencies").path(PACKAGE).asText()))
            throw new IllegalArgumentException("dsh.catalog_integrity_mismatch");
    }

    private void initialize() throws IOException {
        if (Files.isSymbolicLink(root)) throw new IOException("dsh.catalog_symlink");
        Files.createDirectories(root);
        for (Release release : bootstrapReleases()) {
            if (!Files.exists(descriptor(release.version()))) write(descriptor(release.version()), mapper.writeValueAsBytes(release));
            if (!Files.exists(lockPath(release.version()))) {
                try (var input = new ClassPathResource("dsh/locks/" + release.version() + ".json").getInputStream()) {
                    write(lockPath(release.version()), input.readAllBytes());
                }
            }
        }
    }

    private Release readRelease(String version) throws IOException {
        Release value = mapper.readValue(readBounded(descriptor(version)), Release.class);
        if (!version.equals(value.version())) throw new IOException("dsh.catalog_version_mismatch");
        return new Release(value.version(), value.channel(), value.integrity(), value.nodeRange(), value.managedPatch(),
                value.source(), Files.isRegularFile(lockPath(version)), value.profile(), value.platforms());
    }

    private Path descriptor(String version) { return root.resolve(version + ".release.json"); }
    private Path lockPath(String version) { return root.resolve(version + ".lock.json"); }
    private static byte[] readBounded(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || Files.size(path) > MAX_LOCK_BYTES) throw new IOException("dsh.catalog_file_invalid");
        return Files.readAllBytes(path);
    }
    private static void write(Path target, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".catalog-", ".json");
        try {
            Files.write(temp, bytes);
            try { publish(temp, target); }
            catch (FileAlreadyExistsException ignored) { /* Immutable entries use the first published snapshot. */ }
        } finally { Files.deleteIfExists(temp); }
    }
    private static void publish(Path source, Path target) throws IOException {
        try (var file = FileChannel.open(source, StandardOpenOption.WRITE)) { file.force(true); }
        Files.createLink(target, source);
        try (var directory = FileChannel.open(target.getParent(), StandardOpenOption.READ)) { directory.force(true); }
        catch (UnsupportedOperationException ignored) { /* Directory fsync is unavailable on some filesystems. */ }
    }

    public static void exactVersion(String version) {
        if (version == null || version.length() > 120 || !EXACT_VERSION.matcher(version).matches())
            throw new IllegalArgumentException("dsh.exact_version_required");
    }
    private static boolean validIntegrity(String value) { return value.matches("sha512-[A-Za-z0-9+/]{86}=="); }
    private static boolean officialTarball(String value) { return value.startsWith(REGISTRY) && !value.contains("#") && !value.contains("?"); }
}
