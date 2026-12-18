package vip.mate.llm.chatmodel;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.repository.ModelConfigMapper;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.llm.service.ModelProviderService;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentModelPinTransportTest {
    @Test
    void duplicateModelIdsRouteToSelectedProviderWithoutSendingThePinPrefix() throws Exception {
        var db = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:pin_transport;MODE=MySQL", "sa", "");
        var config = new MybatisConfiguration(new Environment("pin", new JdbcTransactionFactory(), db));
        config.addMapper(ModelConfigMapper.class);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var receivedModel = new AtomicReference<String>();
        var json = new ObjectMapper();
        server.createContext("/chosen/v1/chat/completions", exchange -> {
            try (exchange) {
                receivedModel.set(json.readTree(exchange.getRequestBody()).path("model").asText());
                byte[] response = """
                        {"id":"r","object":"chat.completion","created":1,"model":"vendor/chat",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try (var session = new MybatisSqlSessionFactoryBuilder().build(config).openSession();
             var sql = session.getConnection().createStatement()) {
            sql.execute("""
                    CREATE TABLE mate_model_config (
                      id BIGINT PRIMARY KEY, name VARCHAR, provider VARCHAR, model_name VARCHAR,
                      description VARCHAR, temperature DOUBLE, max_tokens INT, max_input_tokens INT,
                      request_timeout_seconds INT, top_p DOUBLE, enable_search BOOLEAN, search_strategy VARCHAR,
                      builtin BOOLEAN, enabled BOOLEAN, is_default BOOLEAN, model_type VARCHAR, modalities VARCHAR,
                      create_time TIMESTAMP, update_time TIMESTAMP, deleted INT DEFAULT 0)
                    """);
            sql.execute("""
                    INSERT INTO mate_model_config (id, provider, model_name, enabled, model_type, is_default)
                    VALUES (1, 'first', 'vendor/chat', TRUE, 'chat', TRUE),
                           (2, 'chosen', 'vendor/chat', TRUE, 'chat', FALSE)
                    """);
            var providers = mock(ModelProviderService.class);
            var endpoint = new ModelProviderEntity();
            endpoint.setProviderId("chosen");
            endpoint.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/chosen");
            endpoint.setRequireApiKey(false);
            when(providers.getProviderConfig("chosen")).thenReturn(endpoint);
            when(providers.isProviderEnabledAndConfigured("chosen")).thenReturn(true);
            when(providers.isProviderConfigured("chosen")).thenReturn(true);
            when(providers.readProviderGenerateKwargs(endpoint)).thenReturn(Map.of());

            var models = new ModelConfigService(session.getMapper(ModelConfigMapper.class), null, null);
            ReflectionTestUtils.setField(models, "modelProviderService", providers);
            var model = models.resolveModel("@chosen/vendor/chat");
            assertEquals(2L, model.getId());
            var provider = providers.getProviderConfig(model.getProvider());
            var chat = new OpenAiCompatibleChatModelBuilder(providers, null, null, null).build(model, provider, null);
            assertEquals("ok", chat.call(new Prompt("ping")).getResult().getOutput().getText());
            assertEquals("vendor/chat", receivedModel.get());
        } finally {
            server.stop(0);
        }
    }
}
