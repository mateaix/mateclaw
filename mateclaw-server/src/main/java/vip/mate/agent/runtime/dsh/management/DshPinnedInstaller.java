package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Installs exact SDK packages into a candidate prefix without touching global npm state. */
@Component
public class DshPinnedInstaller {
    public record Release(String version, String channel, String integrity) {}
    public record Installation(String version, String platform, String executablePath, String integrity) {}
    private final ThreadLocal<Consumer<String>> progress = new ThreadLocal<>();

    public final class ProgressScope implements AutoCloseable {
        private final Consumer<String> previous;
        private ProgressScope(Consumer<String> previous) { this.previous = previous; }
        @Override public void close() { if (previous == null) progress.remove(); else progress.set(previous); }
    }

    /** Scoped to the installing thread; legacy install callers need no observer. */
    public ProgressScope trackProgress(Consumer<String> observer) {
        Consumer<String> previous = progress.get();
        progress.set(observer);
        return new ProgressScope(previous);
    }

    void installStage(String stage) {
        Consumer<String> observer = progress.get();
        if (observer != null) observer.accept(stage);
    }

    private final ObjectMapper mapper;
    private final DshReleaseCatalog catalog;
    private final DshInstallDiagnostics diagnostics;

    @Autowired
    public DshPinnedInstaller(ObjectMapper mapper, DshReleaseCatalog catalog, DshInstallDiagnostics diagnostics) {
        this.diagnostics = diagnostics;
        this.mapper = mapper;
        this.catalog = catalog;
    }

    public DshPinnedInstaller(ObjectMapper mapper, DshReleaseCatalog catalog) {
        this(mapper, catalog, new DshInstallDiagnostics());
    }

    public DshPinnedInstaller(ObjectMapper mapper) {
        this(mapper, new DshReleaseCatalog(System.getProperty("user.home") + "/.mateclaw/runtimes/deepseek-harness", mapper));
    }

    public static Release release(String version) {
        return DshReleaseCatalog.bootstrapReleases().stream().filter(value -> value.version().equals(version))
                .map(value -> new Release(value.version(), value.channel(), value.integrity())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("dsh.unsupported_version: select an exact catalog version"));
    }

    public static List<Release> catalog() {
        return DshReleaseCatalog.bootstrapReleases().stream()
                .map(value -> new Release(value.version(), value.channel(), value.integrity())).toList();
    }

    public List<DshReleaseCatalog.Release> releases() { return catalog.releases(); }
    public String recommendedVersion() { return catalog.recommendedVersion(); }
    public DshReleaseCatalog.Release addVersion(String version) throws Exception { return catalog.addVersion(version); }
    public void validateTarget(String version) { catalog.readOnlyRelease(version); }
    public String profileForVersion(String version) { return catalog.release(version).profile(); }

    public static String platform(String os, String arch) {
        if (os.toLowerCase().contains("linux") && (arch.equals("amd64") || arch.equals("x86_64"))) return "linux-x64";
        if (os.toLowerCase().contains("mac") && (arch.equals("aarch64") || arch.equals("arm64"))) return "darwin-arm64";
        throw new IllegalArgumentException("dsh.unsupported_platform: managed install supports Linux x64 and macOS arm64 candidates");
    }

    public DshInstallDiagnostics.Report diagnostics(String version, Path root) {
        return diagnostics.inspect(catalog.readOnlyRelease(version), root);
    }

    public Installation install(String version, Path prefix) throws Exception {
        DshReleaseCatalog.Release release = catalog.readOnlyRelease(version);
        installStage("DIAGNOSING");
        var report = diagnostics.inspect(release, prefix);
        if (!report.ready()) {
            String code = report.checks().stream().filter(check -> "FAIL".equals(check.status()) || "UNKNOWN".equals(check.status()))
                    .map(DshInstallDiagnostics.Check::code).findFirst().orElse("dsh.environment_check_failed");
            throw new IllegalStateException(code);
        }
        String platform = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (Files.exists(prefix)) throw new IllegalArgumentException("dsh.candidate_directory_exists");
        installStage("RESOLVING");
        Path frozenLock = catalog.prepare(version);
        Files.createDirectories(prefix);
        Path log = prefix.resolve("install.log");
        // Resolution finished with scripts disabled; only the frozen graph reaches npm ci.
        Files.copy(frozenLock, prefix.resolve("package-lock.json"));
        JsonNode trusted = mapper.readTree(prefix.resolve("package-lock.json").toFile());
        if (!release.integrity().equals(trusted.path("packages").path("node_modules/@deepseek-ai/dsh").path("integrity").asText())) {
            throw new IllegalStateException("dsh.catalog_integrity_mismatch");
        }
        Map<String, Object> manifest = new HashMap<>(DshReleaseCatalog.manifest(release));
        manifest.put("allowScripts", installScripts(trusted.path("packages")));
        mapper.writeValue(prefix.resolve("package.json").toFile(), manifest);
        installStage("INSTALLING");
        execute(List.of("npm", "ci", "--prefix", prefix.toString(), "--registry=https://registry.npmjs.org",
                "--engine-strict", "--no-audit", "--no-fund"), prefix, log, Duration.ofMinutes(5));
        installStage("VERIFYING");
        if (!Arrays.equals(Files.readAllBytes(frozenLock), Files.readAllBytes(prefix.resolve("package-lock.json"))))
            throw new IllegalStateException("dsh.frozen_lock_changed");
        JsonNode lock = mapper.readTree(prefix.resolve("package-lock.json").toFile());
        JsonNode installed = lock.path("packages").path("node_modules/@deepseek-ai/dsh");
        if (!version.equals(installed.path("version").asText()) || !release.integrity().equals(installed.path("integrity").asText())) {
            throw new IllegalStateException("dsh.package_integrity_mismatch");
        }
        Path executable = prefix.resolve("node_modules/.bin/dsh");
        if (!Files.isExecutable(executable)) throw new IllegalStateException("dsh.executable_missing");
        JsonNode packageJson = mapper.readTree(prefix.resolve("node_modules/@deepseek-ai/dsh/package.json").toFile());
        if (!version.equals(packageJson.path("version").asText())) throw new IllegalStateException("dsh.package_version_mismatch");
        return new Installation(version, platform, managedExecutable(prefix, release.managedPatch()).toString(), release.integrity());
    }

    /** npm's script policy is scoped to packages with scripts in the reviewed lock. */
    static Map<String, Boolean> installScripts(JsonNode packages) {
        Map<String, Boolean> scripts = new TreeMap<>();
        packages.fields().forEachRemaining(entry -> {
            if (entry.getValue().path("hasInstallScript").asBoolean(false)) {
                String path = entry.getKey();
                int index = path.lastIndexOf("node_modules/");
                if (index >= 0) scripts.put(path.substring(index + "node_modules/".length()), true);
            }
        });
        return scripts;
    }

    /** Legacy bootstrap validation derives its vetted LTS ranges from the resource catalog. */
    static void requireNodeVersion(String version, String node) {
        var descriptor = bootstrapRelease(version);
        var match = Pattern.compile("v([0-9]+)\\.([0-9]+)\\.([0-9]+)").matcher(node);
        boolean valid = false;
        if (match.matches()) {
            for (String range : descriptor.nodeRange().split(" \\|\\| ")) {
                var minimum = Pattern.compile("\\^([0-9]+)\\.([0-9]+)\\.([0-9]+)").matcher(range);
                if (minimum.matches() && match.group(1).equals(minimum.group(1))) {
                    long minor = Long.parseLong(match.group(2));
                    long patch = Long.parseLong(match.group(3));
                    valid |= minor > Long.parseLong(minimum.group(2))
                            || minor == Long.parseLong(minimum.group(2)) && patch >= Long.parseLong(minimum.group(3));
                }
            }
        }
        if (!valid) throw new IllegalStateException("dsh.node_version_unverified: " + version + " requires Node.js " + descriptor.nodeRange());
    }

    private static DshReleaseCatalog.Release bootstrapRelease(String version) {
        return DshReleaseCatalog.bootstrapReleases().stream().filter(value -> value.version().equals(version)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("dsh.unsupported_version"));
    }

    static boolean usesManagedPatch(String version) { return bootstrapRelease(version).managedPatch(); }

    /** Keep the package untouched; a generation-owned launcher supplies reviewed defaults. */
    static Path managedExecutable(Path prefix, String version) throws IOException {
        return managedExecutable(prefix, usesManagedPatch(version));
    }

    static Path managedExecutable(Path prefix, boolean managedPatch) throws IOException {
        Path upstream = prefix.resolve("node_modules/.bin/dsh");
        if (!managedPatch) return upstream;
        try (var input = new ClassPathResource("dsh/mateclaw-sdk.patch.yml").getInputStream()) {
            Files.copy(input, prefix.resolve("mateclaw-sdk.patch.yml"));
        }
        Path executable = Files.createDirectories(prefix.resolve("bin")).resolve("dsh");
        try (var input = new ClassPathResource("dsh/mateclaw-sdk-launcher.sh").getInputStream()) {
            Files.copy(input, executable);
        }
        if (!executable.toFile().setExecutable(true, true)) throw new IOException("dsh.executable_unavailable");
        return executable;
    }

    static String execute(List<String> argv, Path cwd, Path log, Duration timeout) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(argv).directory(cwd.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile());
        Process process = builder.start();
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) throw new IllegalStateException("dsh.install_timeout");
            if (process.exitValue() != 0) throw new IllegalStateException("dsh.install_failed: inspect the protected candidate install log");
            try (RandomAccessFile output = new RandomAccessFile(log.toFile(), "r")) {
                output.seek(Math.max(0, output.length() - 65536));
                byte[] tail = new byte[(int) Math.min(65536, output.length())];
                output.readFully(tail);
                return new String(tail, StandardCharsets.UTF_8);
            }
        } finally {
            process.descendants().forEach(child -> { child.destroy(); if (child.isAlive()) child.destroyForcibly(); });
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
