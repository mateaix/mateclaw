package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import vip.mate.agent.runtime.dsh.DshRuntimeService;
import vip.mate.config.ConversationWindowProperties;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.system.service.SettingCrypto;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real npm packages and SDK processes; all state stays beneath the explicitly disposable root. */
@EnabledIfEnvironmentVariable(named = "MATECLAW_DSH_DYNAMIC_ACCEPTANCE_ROOT", matches = ".+")
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class DshDynamicReleaseAcceptanceTest {
    private static final String BASELINE = "0.2.2-rc.5";
    private static final String ADDED = "0.2.3-alpha.3";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void unbundledReleaseInstallsChecksActivatesPersistsAndRollsBackWithRealSdk() throws Exception {
        Path supplied = Path.of(System.getenv("MATECLAW_DSH_DYNAMIC_ACCEPTANCE_ROOT")).toAbsolutePath().normalize();
        Files.createDirectories(supplied);
        Path root = Files.createTempDirectory(supplied, "dynamic-release-");
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path originalHomes = Files.createDirectory(root.resolve("original-homes"));
        Path originalHome = Files.createDirectories(originalHomes.resolve("w/a"));
        Files.createDirectory(originalHome.resolve("profiles"));
        Files.createDirectories(originalHomes.resolve("w/b/profiles"));
        Path marker = Files.writeString(originalHome.resolve("retained-marker"), "original-home-must-survive");
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", exchange -> replyOk(exchange, requests));
        server.start();
        try {
            var catalog = new DshReleaseCatalog(root.toString(), json);
            assertFalse(catalog.releases().stream().anyMatch(release -> ADDED.equals(release.version())));
            var installer = new DshPinnedInstaller(json, catalog);
            var baseline = installer.install(BASELINE, root.resolve("baseline-package"));
            var added = catalog.addVersion(ADDED);
            assertEquals("official-npm", added.source());
            assertFalse(added.prepared());
            assertEquals(added, new DshReleaseCatalog(root.toString(), json).release(ADDED));

            var configuration = new DshRuntimeConfiguration(baseline.executablePath(), "", workspace.toString(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), "dynamic-test", "local-test-only",
                    "sdk", List.of(), originalHomes.toString());
            var config = mock(DshRuntimeConfigService.class);
            when(config.resolve()).thenReturn(configuration);
            var models = mock(ModelConfigService.class);
            var model = new ModelConfigEntity();
            model.setModelName("dynamic-test");
            model.setMaxTokens(1000);
            model.setMaxInputTokens(128000);
            when(models.resolveModel(any())).thenReturn(model);
            var runtime = new DshRuntimeService(json, models, mock(ModelProviderService.class), config,
                    new ConversationWindowProperties());
            var store = new DshGenerationStore(root.toString(), json, new SettingCrypto("dynamic-test-only"));
            store.updateActiveValues(Map.ofEntries(Map.entry("dsh.runtime_version", BASELINE),
                    Map.entry("dsh.executable_path", baseline.executablePath()), Map.entry("dsh.home_root", originalHomes.toString()),
                    Map.entry("dsh.working_directory", workspace.toString()), Map.entry("dsh.base_url", configuration.baseUrl()),
                    Map.entry("dsh.model_name", "dynamic-test"), Map.entry("dsh.api_key", "local-test-only"),
                    Map.entry("dsh.profile", "sdk"), Map.entry("dsh.patch_paths", "[]"), Map.entry("dsh.cordis_config_path", "")));
            String previousGeneration = store.activeGeneration();
            String expectedRevision = store.revision();
            var upgrades = new DshUpgradeService(store, config, runtime, installer, json, Runnable::run);
            Map<String, String> upgraded = upgrades.upgrade(ADDED, expectedRevision, "dynamic-install");
            assertEquals("COMPLETED", upgraded.get("state"), upgraded.toString());
            assertEquals("PASSED", upgraded.get("handshakeStatus"));
            assertEquals("PASSED", upgraded.get("taskStatus"));
            assertEquals("2", upgraded.get("homesChecked"));
            assertEquals("2", upgraded.get("checkConcurrency"));
            assertEquals("PASSED", upgraded.get("precheckStatus"));
            assertFalse(upgraded.get("blockedAt").isBlank());
            assertFalse(upgraded.get("unblockedAt").isBlank());
            assertTrue(Long.parseLong(upgraded.get("blockedDurationMs")) >= 0);
            assertEquals(ADDED, store.activeValues().get("dsh.runtime_version"));
            assertNotEquals(previousGeneration, store.activeGeneration());
            assertEquals("original-home-must-survive", Files.readString(marker));
            assertEquals(upgraded.get("id"), upgrades.upgrade(ADDED, expectedRevision, "dynamic-install").get("id"));
            assertEquals(1, upgrades.history().size());
            assertTrue(new DshReleaseCatalog(root.toString(), json).release(ADDED).prepared());
            Path installedLock = Path.of(store.activeValues().get("dsh.executable_path")).getParent().getParent().resolve("package-lock.json");
            assertEquals(Files.readString(catalog.lockForRelease(ADDED)), Files.readString(installedLock));

            var restoredStore = new DshGenerationStore(root.toString(), json, new SettingCrypto("dynamic-test-only"));
            var restoredCatalog = new DshReleaseCatalog(root.toString(), json);
            var restored = new DshUpgradeService(restoredStore, config, runtime,
                    new DshPinnedInstaller(json, restoredCatalog), json, Runnable::run);
            assertEquals(upgraded.get("id"), restored.history().getFirst().get("id"));
            assertEquals("true", restored.history().getFirst().get("rollbackAvailable"));
            String rollbackRevision = restoredStore.revision();
            Map<String, String> rollback = restored.rollback(upgraded.get("id"), rollbackRevision, "dynamic-rollback");
            assertEquals("COMPLETED", rollback.get("state"), rollback.toString());
            assertEquals("PASSED", rollback.get("handshakeStatus"));
            assertEquals("PASSED", rollback.get("taskStatus"));
            assertEquals("PASSED", rollback.get("precheckStatus"));
            assertEquals("2", rollback.get("homesChecked"));
            assertTrue(Long.parseLong(rollback.get("blockedDurationMs")) >= 0);
            assertEquals(BASELINE, restoredStore.activeValues().get("dsh.runtime_version"));
            assertEquals("original-home-must-survive", Files.readString(marker));
            Path restoredMarker = Path.of(restoredStore.activeValues().get("dsh.home_root")).resolve("w/a/retained-marker");
            assertEquals(Files.readString(marker), Files.readString(restoredMarker));
            assertEquals(rollback.get("id"), restored.rollback(upgraded.get("id"), rollbackRevision, "dynamic-rollback").get("id"));
            assertEquals(2, restored.history().size());
            assertTrue(requests.size() >= 6, "Precheck and both copied homes must reach the local model on upgrade and rollback");
            assertTrue(requests.stream().allMatch(request -> request.path("model").asText().equals("dynamic-test")));
            System.out.println("DSH_DYNAMIC_ACCEPTANCE_OK root=" + root + " requests=" + requests.size());
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private void replyOk(HttpExchange exchange, List<JsonNode> requests) throws IOException {
        try (exchange) {
            requests.add(json.readTree(exchange.getRequestBody()));
            var events = List.of(
                    Map.of("type", "message_start", "message", Map.of("id", "dynamic-ok", "type", "message",
                            "role", "assistant", "model", "dynamic-test", "content", List.of(),
                            "usage", Map.of("input_tokens", 5, "output_tokens", 0))),
                    Map.of("type", "content_block_start", "index", 0, "content_block", Map.of("type", "text", "text", "")),
                    Map.of("type", "content_block_delta", "index", 0, "delta", Map.of("type", "text_delta", "text", "OK")),
                    Map.of("type", "content_block_stop", "index", 0),
                    Map.of("type", "message_delta", "delta", Map.of("stop_reason", "end_turn"), "usage", Map.of("output_tokens", 2)),
                    Map.of("type", "message_stop"));
            StringBuilder body = new StringBuilder();
            for (var event : events) body.append("event: ").append(event.get("type")).append("\ndata: ")
                    .append(json.writeValueAsString(event)).append("\n\n");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        }
    }
}
