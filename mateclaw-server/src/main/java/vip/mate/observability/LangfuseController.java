package vip.mate.observability;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.audit.service.AuditEventService;
import vip.mate.auth.service.AuthService;
import vip.mate.common.result.R;
import vip.mate.exception.MateClawException;
import vip.mate.observability.LangfuseSettings.Request;
import vip.mate.observability.LangfuseSettings.View;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/settings/tracing")
public class LangfuseController {
    private final LangfuseSettingsService settings;
    private final AuthService auth;
    private final AuditEventService audit;

    @GetMapping
    @RequireWorkspaceRole("admin")
    public R<View> get(@RequestHeader("X-Workspace-Id") String header, @RequestParam long workspaceId) {
        return R.ok(settings.current(checkedWorkspace(header, workspaceId)).view());
    }

    private static long checkedWorkspace(String header, long workspaceId) {
        if (workspaceId <= 0 || !Long.toString(workspaceId).equals(header)) {
            throw new MateClawException(400, "Workspace mismatch");
        }
        return workspaceId;
    }

    @PutMapping
    @RequireWorkspaceRole("admin")
    public R<View> save(@RequestHeader("X-Workspace-Id") String header, @RequestBody Request request,
                        Authentication principal) {
        long workspace = checkedWorkspace(header, request.workspaceId());
        var saved = settings.save(workspace, request, globalAdmin(principal));
        audit.record("UPDATE", "LANGFUSE", String.valueOf(workspace), "Tracing",
                "{\"enabled\":" + saved.enabled() + "}", workspace);
        return R.ok(saved.view());
    }

    public record Probe(boolean success, int status, int elapsedMs) {}

    @PostMapping("/test")
    @RequireWorkspaceRole("admin")
    public R<Probe> test(@RequestHeader("X-Workspace-Id") String header, @RequestBody Request request,
                         Authentication principal) {
        long workspace = checkedWorkspace(header, request.workspaceId());
        var config = settings.prepare(workspace, request, globalAdmin(principal));
        settings.checkDestination(config);
        // An empty protobuf ExportTraceServiceRequest checks ingestion without sending user data.
        var builder = HttpRequest.newBuilder(URI.create(config.endpoint())).timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/x-protobuf");
        config.headers().forEach(builder::header);
        var probe = builder.POST(HttpRequest.BodyPublishers.noBody()).build();
        long start = System.nanoTime();
        int status = 0;
        try (var client = LangfuseHttpSender.newClient(Duration.ofSeconds(4))) {
            status = client.send(probe, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // Do not echo transport exceptions or remote response bodies.
        }
        return R.ok(new Probe(status == 200, status, (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
    }

    private boolean globalAdmin(Authentication principal) {
        var user = auth.findByUsername(principal.getName());
        return user != null && "admin".equalsIgnoreCase(user.getRole());
    }
}
