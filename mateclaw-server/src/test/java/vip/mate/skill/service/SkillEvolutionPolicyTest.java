package vip.mate.skill.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import vip.mate.skill.repository.SkillMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SkillEvolutionPolicyTest {
    private SkillEvolutionPolicy policy;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setup() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:skill_lock_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE mate_skill(id BIGINT PRIMARY KEY,name VARCHAR(64),workspace_id BIGINT,builtin BOOLEAN,origin VARCHAR(16),deleted INT DEFAULT 0,skill_content TEXT)");
        jdbc.execute("INSERT INTO mate_skill(id,name,workspace_id,builtin,origin,skill_content) VALUES(1,'sample',1,FALSE,'agent','before')");
        jdbc.execute(Files.readString(Path.of("src/main/resources/db/migration/h2/V207__controlled_skill_evolution.sql")));
        MybatisConfiguration config = new MybatisConfiguration();
        config.addMapper(SkillMapper.class);
        config.addMapper(vip.mate.workspace.core.repository.WorkspaceMapper.class);
        jdbc.execute("CREATE TABLE mate_workspace(id BIGINT PRIMARY KEY,deleted INT DEFAULT 0)");
        jdbc.execute("INSERT INTO mate_workspace(id) VALUES(1),(2)");
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        var session = new SqlSessionTemplate(factory.getObject());
        policy = new SkillEvolutionPolicy(session.getMapper(SkillMapper.class), new DataSourceTransactionManager(source));
        policy.configureLearningBudget(new vip.mate.skill.lifecycle.SkillLifecycleProperties(),
                session.getMapper(vip.mate.workspace.core.repository.WorkspaceMapper.class),
                org.mockito.Mockito.mock(vip.mate.audit.repository.AuditEventMapper.class));
    }

    @Test
    void diskIngestReadsFreshLockStateBeforeCallingSystemBackfill() {
        AtomicBoolean ran=new AtomicBoolean();
        policy.setLocked(1L,1L,true);
        assertEquals("protected",policy.executeDiskIngest(1L,skill->{ran.set(true);return "ingested";},skill->"protected"));
        assertFalse(ran.get());
        policy.setLocked(1L,1L,false);
        assertEquals("ingested",policy.executeDiskIngest(1L,skill->{ran.set(true);return "ingested";},skill->"protected"));
        assertTrue(ran.get());
    }

    @Test
    void unlockedBuiltinLessonsRemainAllowedAcrossWorkspacesWhileCanonicalEditsStayProtected() {
        jdbc.update("UPDATE mate_skill SET builtin=TRUE WHERE id=1");
        assertEquals("sample", policy.executeLessonWrite("sample", 2L, skill -> skill.getName()));
        assertThrows(SkillEvolutionPolicy.Denied.class, () -> policy.executeProtected(1L, 1L, false, skill -> null));
        policy.setLocked(1L, 1L, true);
        assertThrows(SkillEvolutionPolicy.Denied.class, () -> policy.executeLessonWrite("sample", 2L, skill -> null));
    }

    @Test
    void lockMigrationDefaultsExistingRowsToUnlockedAcrossDialects() throws Exception {
        for (String dialect : new String[]{"h2", "mysql", "kingbase"}) {
            String mode = dialect.equals("kingbase") ? "PostgreSQL" : "MySQL";
            try (var connection = java.sql.DriverManager.getConnection("jdbc:h2:mem:lock_migration_" + dialect + ";MODE=" + mode);
                 var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE mate_skill(id BIGINT PRIMARY KEY)");
                statement.execute("INSERT INTO mate_skill VALUES(1)");
                statement.execute(Files.readString(Path.of("src/main/resources/db/migration", dialect, "V207__controlled_skill_evolution.sql")));
                try (var row = statement.executeQuery("SELECT locked FROM mate_skill WHERE id=1")) {
                    assertTrue(row.next()); assertFalse(row.getBoolean(1)); assertFalse(row.wasNull());
                }
                statement.execute("INSERT INTO mate_skill(id) VALUES(2)");
                assertThrows(java.sql.SQLException.class, () -> statement.execute("UPDATE mate_skill SET locked=NULL WHERE id=1"));
            }
        }
    }

    @Test
    void rowLockOrdersInFlightWriteBeforeLockAndRejectsLaterWrites() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch locking = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> write = executor.submit(() -> policy.executeProtected(1L, 1L, true, skill -> {
                writing.countDown();
                try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                jdbc.update("UPDATE mate_skill SET skill_content='after' WHERE id=1");
                return null;
            }));
            assertTrue(writing.await(3, TimeUnit.SECONDS));
            Future<?> lock = executor.submit(() -> { locking.countDown(); return policy.setLocked(1L, 1L, true); });
            assertTrue(locking.await(3, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> lock.get(150, TimeUnit.MILLISECONDS));
            release.countDown();
            write.get(3, TimeUnit.SECONDS);
            lock.get(3, TimeUnit.SECONDS);
            AtomicBoolean ran = new AtomicBoolean();
            assertThrows(SkillEvolutionPolicy.Denied.class,
                    () -> policy.executeProtected(1L, 1L, false, skill -> { ran.set(true); return null; }));
            assertFalse(ran.get());
            assertEquals("after", jdbc.queryForObject("SELECT skill_content FROM mate_skill WHERE id=1", String.class));
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test
    void freshStateAndWorkspaceAreCheckedForBothEntryPoints() {
        assertThrows(RuntimeException.class, () -> policy.setLocked(1L, 2L, true));
        assertThrows(SkillEvolutionPolicy.Denied.class, () -> policy.executeProtected(1L, 2L, true, skill -> null));
        for (String origin : new String[]{"user", null, "unknown"}) {
            jdbc.update("UPDATE mate_skill SET origin=? WHERE id=1", origin);
            assertThrows(SkillEvolutionPolicy.Denied.class,
                    () -> policy.executeProtectedByName("sample", 1L, true, false, skill -> null));
            assertEquals("sample", policy.executeProtected(1L, 1L, false, skill -> skill.getName()));
        }
        jdbc.update("UPDATE mate_skill SET builtin=TRUE,origin='agent' WHERE id=1");
        assertThrows(SkillEvolutionPolicy.Denied.class, () -> policy.executeProtected(1L, 1L, true, skill -> null));
    }

    @Test
    void missingTargetFailsClosedButNewNameCreationIsAllowed() {
        assertThrows(SkillEvolutionPolicy.Denied.class,
                () -> policy.executeProtectedByName("missing", 1L, false, false, skill -> null));
        assertEquals("created", policy.executeProtectedByName("missing", 1L, true, true, skill -> "created"));
    }
}
