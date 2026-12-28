package vip.mate.agentgraph;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentGraphMigrationTest {
    @Test
    void allDialectsDefineTheSameColumnsKeysAndIndexes() throws IOException {
        String expected = definition("kingbase");
        assertEquals(expected, definition("h2"));
        assertEquals(expected, definition("mysql"));
    }

    private String definition(String dialect) throws IOException {
        var file = new ClassPathResource("db/migration/" + dialect + "/V212__agent_graph_foundations.sql");
        var api = new ClassPathResource("db/migration/" + dialect + "/V213__agent_graph_open_api.sql");
        return (file.getContentAsString(StandardCharsets.UTF_8) + api.getContentAsString(StandardCharsets.UTF_8)).replace("\r\n", "\n")
                .replace("CLOB", "TEXT").replace("LONGTEXT", "TEXT")
                .replace("DATETIME(6)", "TIMESTAMP").replace("CURRENT_TIMESTAMP(6)", "CURRENT_TIMESTAMP")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin", "");
    }

    @Test
    void h2() {
        for (boolean upgrade : List.of(false, true)) {
            String url = "jdbc:h2:mem:" + UUID.randomUUID()
                    + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1";
            verify("h2", new DriverManagerDataSource(url, "sa", ""), upgrade);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AG_P1_MYSQL_NEW_URL", matches = ".+")
    void mysql() {
        verifyExternal("mysql", "AG_P1_MYSQL_");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AG_P1_KINGBASE_NEW_URL", matches = ".+")
    void kingbaseMigrationDialect() {
        verifyExternal("kingbase", "AG_P1_KINGBASE_");
    }

    private void verifyExternal(String dialect, String prefix) {
        for (boolean upgrade : List.of(false, true)) {
            String url = System.getenv(prefix + (upgrade ? "UPGRADE_URL" : "NEW_URL"));
            verify(dialect, new DriverManagerDataSource(url, System.getenv(prefix + "USER"),
                    System.getenv(prefix + "PASSWORD")), upgrade);
        }
    }

    private Flyway migrations(DriverManagerDataSource ds, String dialect, String version) {
        return Flyway.configure().dataSource(ds).locations("classpath:db/migration/" + dialect)
                .target(version).placeholderReplacement(false).cleanDisabled(true).load();
    }

    private void verify(String dialect, DriverManagerDataSource ds, boolean upgrade) {
        var db = new JdbcTemplate(ds);
        String schema = dialect.equals("mysql") ? "database()" : "current_schema()";
        String tables = "select table_name from information_schema.tables where table_schema=" + schema;
        assertTrue(db.queryForList(tables, String.class).isEmpty(), "Only use an empty dedicated test database");
        String columns = "select table_name, column_name, data_type, is_nullable, ordinal_position "
                + "from information_schema.columns where table_schema=" + schema
                + " and table_name not like 'mate_agent_graph%' order by table_name, ordinal_position";
        if (upgrade) {
            migrations(ds, dialect, "211").migrate();
            db.update("insert into mate_workflow(id,workspace_id,name,draft_json,create_time,update_time) "
                    + "values(9001,7,'p1-legacy','{}',current_timestamp,current_timestamp)");
            db.update("insert into mate_conversation(id,conversation_id,workspace_id,username,create_time,update_time) "
                    + "values(9001,'p1-chat',7,'alice',current_timestamp,current_timestamp)");
            db.update("insert into mate_message(id,conversation_id,role,content,create_time,update_time) "
                    + "values(9001,'p1-chat','user','preserve',current_timestamp,current_timestamp)");
        }
        var previous = db.queryForList(columns);
        var migration = migrations(ds, dialect, "213").migrate();
        if (upgrade) {
            assertEquals(2, migration.migrationsExecuted);
            assertEquals(previous, db.queryForList(columns));
            assertEquals("{}", db.queryForObject("select draft_json from mate_workflow where id=9001", String.class));
            assertEquals("alice", db.queryForObject("select username from mate_conversation where id=9001", String.class));
            assertEquals("preserve", db.queryForObject("select content from mate_message where id=9001", String.class));
        }
        var restart = migrations(ds, dialect, "213");
        restart.validate();
        assertEquals(0, restart.migrate().migrationsExecuted);
        assertEquals(11, db.queryForList(tables, String.class).stream()
                .filter(name -> name.startsWith("mate_agent_graph")).count());
        db.update("insert into mate_agent_graph(id,workspace_id,name,created_by) values(1,7,'g',1)");
        String revision = "insert into mate_agent_graph_revision"
                + "(id,workspace_id,graph_id,revision,definition_json,created_by) values(?,?,1,1,'{}',1)";
        db.update(revision, 2, 7);
        assertThrows(DataIntegrityViolationException.class, () -> db.update(revision, 3, 7));
        assertThrows(DataIntegrityViolationException.class, () -> db.update(revision, 4, 8));
        db.update("update mate_agent_graph set latest_revision_id=2 where id=1");
        var failure = assertThrows(DataAccessException.class, () -> db.update(
                "insert into mate_agent_graph_environment(id,workspace_id,name,value_type,sensitive_flag,plain_value,created_by)"
                        + " values(5,7,'secret','String',true,'unsafe',1)"));
        // MySQL reports CHECK violations as HY000, outside the SQL integrity exception class.
        if (dialect.equals("mysql")) {
            assertEquals(3819, assertInstanceOf(SQLException.class, failure.getRootCause()).getErrorCode());
        } else {
            assertInstanceOf(DataIntegrityViolationException.class, failure);
        }
        assertEquals(0, db.queryForObject("select count(*) from mate_agent_graph_environment", Integer.class));
    }
}
