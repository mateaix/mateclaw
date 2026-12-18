package vip.mate.observability;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import vip.mate.agent.model.AgentEntity;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.common.net.SsrfProperties;
import vip.mate.exception.MateClawException;
import vip.mate.observability.LangfuseSettings.Content;
import vip.mate.observability.LangfuseSettings.Request;
import vip.mate.observability.LangfuseSettings.Scope;
import vip.mate.system.model.SystemSettingEntity;
import vip.mate.system.repository.SystemSettingMapper;
import vip.mate.system.service.SettingCrypto;
import vip.mate.system.service.SystemSettingService;
import vip.mate.tool.browser.UrlSafetyChecker;
import vip.mate.workspace.core.repository.WorkspaceMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class LangfuseSettingsService {
    private final SystemSettingService settings;
    private final SystemSettingMapper mapper;
    private final WorkspaceMapper workspaces;
    private final AgentMapper agents;
    private final SettingCrypto crypto;
    private final ObjectMapper json;
    private final SsrfProperties network;
    private final Cache<Long, LangfuseSettings> current = Caffeine.newBuilder()
            .maximumSize(1024).expireAfterAccess(Duration.ofMinutes(30)).build();

    private static String key(long workspace) {
        return "langfuse.config.workspace." + workspace;
    }

    LangfuseSettings current(long workspace) {
        return current.get(workspace, this::load);
    }

    private LangfuseSettings load(long workspace) {
        var row = workspaces.selectById(workspace);
        if (row == null || Integer.valueOf(1).equals(row.getDeleted())) {
            throw new MateClawException(404, "Workspace unavailable");
        }
        String value = settings.getString(key(workspace), null);
        if (value == null) return LangfuseSettings.disabled(workspace);
        try {
            if (crypto.isEncrypted(value)) {
                var saved = json.readValue(crypto.decrypt(value), LangfuseSettings.class);
                if (saved.workspaceId() == workspace && saved.version() != null
                        && saved.content() != null && saved.agentIds() != null) return saved;
            }
        } catch (JsonProcessingException ignored) {
            // Never log deserialization errors containing the decrypted document.
        }
        throw new MateClawException(500, "Cannot read tracing configuration");
    }

    LangfuseSettings prepare(long workspace, Request request, boolean globalAdmin) {
        if (request.workspaceId() != workspace || workspace <= 0 || request.agentScope() == null
                || request.agentIds() == null || request.agentIds().size() > 1500
                || request.agentIds().stream().anyMatch(id -> id == null || id <= 0)) {
            throw new MateClawException(400, "Invalid workspace or agent selection");
        }
        var old = current(workspace);
        if (!old.version().equals(request.version())) {
            throw new MateClawException(409, "Tracing settings changed. Reload the page.");
        }
        Set<Long> ids = request.agentScope() == Scope.ALL ? Set.of() : Set.copyOf(request.agentIds());
        if (!ids.isEmpty()) {
            long count = agents.selectCount(Wrappers.<AgentEntity>lambdaQuery()
                    .eq(AgentEntity::getWorkspaceId, workspace).eq(AgentEntity::getDeleted, 0)
                    .in(AgentEntity::getId, ids));
            if (count != ids.size()) throw new MateClawException(400, "Invalid workspace agent selection");
        }
        String host = clean(request.host()).replaceFirst("/+$", "");
        String pk = clean(request.publicKey());
        String sk = clean(request.secretKey());
        boolean same = host.equals(old.host()) && pk.equals(old.publicKey());
        if (same && sk.isEmpty()) sk = old.secretKey();
        boolean privateHost = globalAdmin || same && old.privateHost() && sk.equals(old.secretKey());
        if (request.enabled() || !host.isEmpty() || !pk.isEmpty() || !sk.isEmpty()) {
            if (!pk.matches("[A-Za-z0-9._-]{1,256}") || pk.startsWith("sk-") || !sk.matches("[!-~]{1,2048}")) {
                throw new MateClawException(400, "Enter valid Langfuse project keys");
            }
            validateHost(host);
        }
        return new LangfuseSettings(workspace, UUID.randomUUID().toString(), request.enabled(), host,
                pk, sk, privateHost, request.agentScope(), ids, request.content() == null ? Content.NONE : request.content());
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    private static void validateHost(String host) {
        try {
            URI uri = URI.create(host);
            if (host.length() <= 512 && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null && uri.getQuery() == null
                    && uri.getFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535
                    && uri.getRawPath().matches("(/[a-zA-Z0-9_~-]+)*")) return;
        } catch (IllegalArgumentException ignored) {
            // Do not include a potentially credential-bearing URL in the response.
        }
        throw new MateClawException(400, "Invalid Langfuse base URL");
    }

    void checkDestination(LangfuseSettings config) {
        validateHost(config.host());
        try {
            String host = URI.create(config.host()).getHost();
            UrlSafetyChecker.check(config.host(), config.privateHost() ? List.of(host) : network.getSsrfAllowlist());
        } catch (SecurityException ex) {
            throw new MateClawException(400, "Langfuse host unavailable or restricted");
        }
    }

    LangfuseSettings save(long workspace, Request request, boolean globalAdmin) {
        var next = prepare(workspace, request, globalAdmin);
        if (next.enabled()) checkDestination(next);
        return persist(next, request.version());
    }

    // A single row is the commit unit. Publish the new revision only after a successful write.
    private synchronized LangfuseSettings persist(LangfuseSettings next, String expectedVersion) {
        long workspace = next.workspaceId();
        if (!load(workspace).version().equals(expectedVersion)) {
            current.invalidate(workspace);
            throw new MateClawException(409, "Tracing settings changed. Reload the page.");
        }
        try {
            String encrypted = crypto.encrypt(json.writeValueAsString(next));
            if (encrypted.getBytes(StandardCharsets.UTF_8).length > 65000) {
                throw new MateClawException(400, "Tracing configuration too large");
            }
            settings.saveString(key(workspace), encrypted, "Workspace Langfuse settings");
            current.put(workspace, next);
            return next;
        } catch (JsonProcessingException ex) {
            throw new MateClawException(500, "Cannot save tracing configuration");
        }
    }

    public synchronized void remove(long workspace) {
        mapper.delete(Wrappers.<SystemSettingEntity>lambdaQuery().eq(SystemSettingEntity::getSettingKey, key(workspace)));
        current.invalidate(workspace);
    }
}
