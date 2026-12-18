package vip.mate.agent;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import vip.mate.llm.model.AgentModelPin;

import java.sql.DriverManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentModelPinMigrationTest {
    @Test
    void preservesLegacyValuesAndStoresFullProviderAndModelIds() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:agent_pin;MODE=MySQL");
             var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE mate_agent (id BIGINT PRIMARY KEY, model_name VARCHAR(128))");
            sql.execute("INSERT INTO mate_agent VALUES (1, NULL), (2, 'vendor/model')");
            ScriptUtils.executeSqlScript(connection,
                    new ClassPathResource("db/migration/h2/V211__widen_agent_model_pin.sql"));

            String provider = "p".repeat(64);
            String model = "vendor/" + "x".repeat(121);
            try (var insert = connection.prepareStatement("INSERT INTO mate_agent VALUES (3, ?)")) {
                insert.setString(1, "@" + provider + "/" + model);
                insert.executeUpdate();
            }
            try (var rows = sql.executeQuery("SELECT model_name FROM mate_agent ORDER BY id")) {
                assertTrue(rows.next());
                assertNull(rows.getString(1));
                assertTrue(rows.next());
                assertEquals("vendor/model", rows.getString(1));
                assertTrue(rows.next());
                assertEquals(new AgentModelPin(provider, model), AgentModelPin.parse(rows.getString(1)));
            }
        }
    }
}
