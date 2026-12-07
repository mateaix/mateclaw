package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Small administrator policy; reads never create directories or change runtime revisions. */
@Component
public class DshManagementPolicy {
    public record Values(boolean refreshEnabled, int refreshIntervalMinutes, int checkConcurrency) {}
    private final Path file;
    private final ObjectMapper mapper;

    public DshManagementPolicy(@Value("${mateclaw.agent.runtime.dsh.install-root:${user.home}/.mateclaw/runtimes/deepseek-harness}") String root,
                               ObjectMapper mapper) {
        this.file = Path.of(root).toAbsolutePath().normalize().resolve("management-policy.json");
        this.mapper = mapper;
    }

    public synchronized Values values() {
        if (!Files.exists(file)) return new Values(true, 60, 2);
        try {
            if (Files.isSymbolicLink(file) || Files.size(file) > 4096) throw new IOException("invalid policy");
            Values values = mapper.readValue(file.toFile(), Values.class);
            validate(values);
            return values;
        } catch (IOException | IllegalArgumentException error) {
            throw new IllegalStateException("dsh.management_policy_invalid");
        }
    }

    public synchronized Values update(Values values) {
        validate(values);
        Path temporary = null;
        try {
            Files.createDirectories(file.getParent());
            temporary = Files.createTempFile(file.getParent(), ".management-policy-", ".json");
            mapper.writeValue(temporary.toFile(), values);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return values;
        } catch (IOException error) {
            throw new IllegalStateException("dsh.management_policy_unwritable");
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { /* Keep the committed policy intact. */ }
        }
    }

    private static void validate(Values values) {
        if (values == null || values.refreshIntervalMinutes() < 5 || values.refreshIntervalMinutes() > 1440
                || values.checkConcurrency() < 1 || values.checkConcurrency() > 4) {
            throw new IllegalArgumentException("dsh.management_policy_invalid");
        }
    }
}
