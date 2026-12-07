package vip.mate.agent.runtime.dsh.management;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Read-only local prerequisites; never prepares or installs a release. */
@Component
public class DshInstallDiagnostics {
    public record Report(String targetVersion, String checkedAt, boolean ready, List<Check> checks) {}
    public record Check(String id, String status, String code, String actual, String required,
                        String message, String remediation) {}
    record CommandResult(int exitCode, String output, boolean timedOut) {}
    @FunctionalInterface interface CommandRunner {
        CommandResult run(List<String> command) throws IOException, InterruptedException;
    }
    private static final Pattern VERSION = Pattern.compile("v?(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)");
    private static final long SPACE_WARNING_BYTES = 512L * 1024 * 1024;
    // npm 11.16.0 introduced allowScripts: https://docs.npmjs.com/cli/v11/using-npm/changelog/
    private static final String NPM_RANGE = ">=11.16.0";
    private final CommandRunner runner;
    private final String os;
    private final String arch;

    public DshInstallDiagnostics() {
        this(DshInstallDiagnostics::runCommand, System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }
    DshInstallDiagnostics(CommandRunner runner, String os, String arch) {
        this.runner = runner;
        this.os = os;
        this.arch = arch;
    }

    public Report inspect(DshReleaseCatalog.Release release, Path installRoot) {
        List<Check> checks = new ArrayList<>();
        checks.add(tool("node", release.nodeRange()));
        checks.add(tool("npm", NPM_RANGE));
        String platform;
        try { platform = DshPinnedInstaller.platform(os, arch); }
        catch (IllegalArgumentException error) { platform = "unsupported"; }
        boolean supported = release.platforms() != null && release.platforms().contains(platform);
        checks.add(new Check("platform", supported ? "PASS" : "FAIL", supported ? "dsh.platform_supported" : "dsh.unsupported_platform",
                platform, release.platforms() == null ? "supported release platform" : String.join(", ", release.platforms()),
                supported ? "Platform is supported." : "This release does not support this platform.",
                supported ? "" : "Use a supported platform or configure an external SDK runtime."));
        storage(installRoot, checks);
        return new Report(release.version(), Instant.now().toString(), checks.stream().allMatch(check -> check.status().equals("PASS") || check.status().equals("WARN")), List.copyOf(checks));
    }

    private Check tool(String name, String range) {
        String repair = name.equals("node") ? "Install a stable Node.js version matching the release requirement and restart the backend with it on PATH."
                : "Install npm 11.16.0 or newer (allowScripts support) and restart the backend with it on PATH.";
        CommandResult result;
        try { result = runner.run(List.of(name, "--version")); }
        catch (IOException error) { return new Check(name, "FAIL", "dsh." + name + "_missing", "unavailable", range, "Could not start " + name + " from the backend PATH.", repair); }
        catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("dsh.diagnostics_interrupted");
        }
        if (result.timedOut()) return new Check(name, "UNKNOWN", "dsh." + name + "_timeout", "unavailable", range, "Version check timed out.", repair);
        String value = result.output() == null ? "" : result.output().trim();
        if (result.exitCode() != 0 || value.length() > 100 || !VERSION.matcher(value).matches()) {
            return new Check(name, "UNKNOWN", "dsh." + name + "_version_unverified", "unverified", range, "Could not verify a stable version.", repair);
        }
        Boolean compatible = matches(value, range);
        if (compatible == null) return new Check(name, "UNKNOWN", "dsh." + name + "_range_unsupported", value, range, "The release version requirement cannot be evaluated safely.", "Use a release with a supported Node.js requirement or update MateClaw.");
        return new Check(name, compatible ? "PASS" : "FAIL", "dsh." + name + (compatible ? "_version_supported" : "_version_unsupported"), value, range,
                compatible ? "Version meets the requirement." : "Version does not meet the requirement.", compatible ? "" : repair);
    }

    private static Boolean matches(String actual, String range) {
        if (range == null || range.isBlank()) return null;
        boolean match = false;
        int[] version = parts(actual);
        for (String alternative : range.split("\\|\\|", -1)) {
            String term = alternative.trim();
            String minimum = term.startsWith("^") ? term.substring(1).trim() : term.startsWith(">=") ? term.substring(2).trim() : "";
            if (!VERSION.matcher(minimum).matches() || minimum.startsWith("v")) return null;
            int[] lower = parts(minimum);
            if (lower == null || version == null) return null;
            boolean above = compare(version, lower) >= 0;
            boolean below = true;
            if (term.startsWith("^")) {
                int index = lower[0] != 0 ? 0 : lower[1] != 0 ? 1 : 2;
                int[] upper = lower.clone();
                if (upper[index] == Integer.MAX_VALUE) return null;
                upper[index]++;
                for (int next = index + 1; next < 3; next++) upper[next] = 0;
                below = compare(version, upper) < 0;
            }
            match |= above && below;
        }
        return match;
    }
    private static int[] parts(String version) {
        try {
            String[] values = version.replaceFirst("^v", "").split("\\.");
            return new int[]{Integer.parseInt(values[0]), Integer.parseInt(values[1]), Integer.parseInt(values[2])};
        } catch (NumberFormatException error) { return null; }
    }
    private static int compare(int[] first, int[] second) {
        for (int index = 0; index < 3; index++) {
            int comparison = Integer.compare(first[index], second[index]);
            if (comparison != 0) return comparison;
        }
        return 0;
    }

    private static void storage(Path root, List<Check> checks) {
        Path ancestor = root.toAbsolutePath().normalize();
        try {
            while (ancestor != null && !Files.exists(ancestor)) ancestor = ancestor.getParent();
            boolean writable = ancestor != null && Files.isDirectory(ancestor) && Files.isWritable(ancestor);
            checks.add(new Check("writable", writable ? "PASS" : "FAIL", writable ? "dsh.install_root_writable" : "dsh.install_root_unwritable",
                    writable ? "writable ancestor" : "unwritable ancestor", "writable directory ancestor", writable ? "Install directory ancestor is writable." : "Install directory cannot be written.",
                    writable ? "" : "Choose an install directory writable by the backend user and restart the backend."));
            long usable = ancestor == null ? -1 : Files.getFileStore(ancestor).getUsableSpace();
            checks.add(new Check("disk", usable < SPACE_WARNING_BYTES ? "WARN" : "PASS", usable < SPACE_WARNING_BYTES ? "dsh.disk_space_low" : "dsh.disk_space_available",
                    usable < 0 ? "unknown" : Long.toString(usable), "512 MiB recommended; actual install size varies", "Available disk space is an estimate, not a reservation.",
                    usable < SPACE_WARNING_BYTES ? "Free disk space before installing the SDK." : ""));
        } catch (IOException | SecurityException error) {
            if (checks.stream().noneMatch(check -> check.id().equals("writable"))) checks.add(new Check("writable", "UNKNOWN", "dsh.install_root_unverified", "unknown", "writable directory ancestor", "Could not inspect the install directory.", "Check backend filesystem permissions."));
            checks.add(new Check("disk", "WARN", "dsh.disk_space_unverified", "unknown", "available disk space", "Could not inspect free disk space.", "Check available disk space before installation."));
        }
    }

    private static CommandResult runCommand(List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        FutureTask<byte[]> output = new FutureTask<>(() -> process.getInputStream().readNBytes(4097));
        Thread reader = new Thread(output, "dsh-version-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) return new CommandResult(-1, "", true);
            byte[] bytes = output.get(200, TimeUnit.MILLISECONDS);
            return new CommandResult(process.exitValue(), bytes.length > 4096 ? "" : new String(bytes, StandardCharsets.UTF_8), false);
        } catch (TimeoutException error) {
            return new CommandResult(-1, "", true);
        } catch (ExecutionException error) {
            return new CommandResult(-1, "", false);
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            output.cancel(true);
            try { process.getInputStream().close(); } catch (IOException ignored) { /* Best-effort pipe cleanup. */ }
        }
    }
}
