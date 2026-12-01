package vip.mate.skill.service;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.repository.SkillMapper;
import vip.mate.skill.workspace.SkillWorkspaceManager;
import vip.mate.tool.builtin.*;
import java.nio.file.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
class SkillMutationExecutionEntryTest {
 @TempDir Path directory;
 SkillEntity skill; SkillMutationPathPolicy policy; ToolContext ctx;
 org.springframework.jdbc.core.JdbcTemplate jdbc;
 @BeforeEach void setup() throws Exception {
  skill=new SkillEntity(); skill.setId(1L); skill.setName("sample"); skill.setWorkspaceId(2L); skill.setLocked(true); skill.setOrigin("agent");
  var source=new org.h2.jdbcx.JdbcDataSource(); source.setURL("jdbc:h2:mem:path_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
  jdbc=new org.springframework.jdbc.core.JdbcTemplate(source);
  java.util.List<String> columns=new java.util.ArrayList<>();
  for(var field:SkillEntity.class.getDeclaredFields()) {
   String column=field.getName().replaceAll("([a-z])([A-Z])","$1_$2").toLowerCase();
   String type=field.getType()==Long.class?"BIGINT":field.getType()==Boolean.class?"BOOLEAN":field.getType()==Integer.class?"INT":field.getType()==java.time.LocalDateTime.class?"TIMESTAMP":"TEXT";
   columns.add(column+" "+type+(column.equals("id")?" PRIMARY KEY":column.equals("deleted")?" DEFAULT 0":""));
  }
  jdbc.execute("CREATE TABLE mate_skill("+String.join(",",columns)+")");
  var config=new com.baomidou.mybatisplus.core.MybatisConfiguration(); config.addMapper(SkillMapper.class);
  var factory=new com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean(); factory.setDataSource(source); factory.setConfiguration(config);
  var mapper=new org.mybatis.spring.SqlSessionTemplate(factory.getObject()).getMapper(SkillMapper.class);
  mapper.insert(skill);
  var workspaces=mock(SkillWorkspaceManager.class); when(workspaces.getWorkspaceRoot()).thenReturn(directory);
  when(workspaces.resolveConventionPath(anyString(),anyLong())).thenAnswer(call->directory.resolve(call.getArgument(1).toString()).resolve((String)call.getArgument(0)));
  when(workspaces.resolveConventionPath("sample",2L)).thenReturn(directory.resolve("2/sample"));
  when(workspaces.resolveConventionPath("sample",1L)).thenReturn(directory.resolve("1/sample"));
  policy=new SkillMutationPathPolicy(mapper,workspaces,mock(SkillEvolutionPolicy.class),mock(SkillEvolutionSuggestionService.class),new com.fasterxml.jackson.databind.ObjectMapper(),new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
  ctx=ChatOrigin.from(new ToolContext(Map.of())).withWorkspace(1L,directory.toString()).toToolContext();
 }
 @Test void lessonAliasesCannotReachLockedOrForeignPackages() throws Exception {
  Path target=Files.createDirectories(directory.resolve("2/sample"));
  Path alias=directory.resolve("alias"); Files.createSymbolicLink(alias,target);
  assertThrows(SkillEvolutionPolicy.Denied.class,()->policy.lesson("sample",2L,alias.resolve("LESSONS.md"),p->"written"));
  assertFalse(Files.exists(target.resolve("LESSONS.md")));
  jdbc.update("UPDATE mate_skill SET locked=FALSE WHERE id=1");
  assertThrows(SkillEvolutionPolicy.Denied.class,()->policy.lesson("sample",1L,alias.resolve("LESSONS.md"),p->"written"));
  assertEquals(target.toRealPath().resolve("LESSONS.md"),policy.lesson("sample",2L,alias.resolve("LESSONS.md"),p->p));
 }
 @Test void lessonServiceUsesCanonicalGuardForDirectoryAliases() throws Exception {
  Path target=Files.createDirectories(directory.resolve("2/sample"));
  Path alias=directory.resolve("lesson-alias"); Files.createSymbolicLink(alias,target);
  var service=new vip.mate.skill.lessons.SkillLessonsService(mock(SkillWorkspaceManager.class),mock(org.springframework.context.ApplicationEventPublisher.class));
  service.setMutationPaths(policy);
  var resolved=vip.mate.skill.runtime.model.ResolvedSkill.builder().id(1L).name("sample").workspaceId(2L).skillDir(alias).build();
  assertNull(service.recordLesson(resolved,1L,"conversation","note",50));
  assertFalse(Files.exists(target.resolve("LESSONS.md")));
  jdbc.update("UPDATE mate_skill SET locked=FALSE WHERE id=1");
  assertNotNull(service.recordLesson(resolved,1L,"conversation","note",50));
  assertTrue(Files.readString(target.resolve("LESSONS.md")).contains("note"));
 }
 @Test void lessonSharedConfiguredRootChecksEveryOwner() throws Exception {
  Path target=Files.createDirectories(directory.resolve("2/sample"));
  jdbc.update("INSERT INTO mate_skill(id,name,workspace_id,locked,builtin,origin,config_json) VALUES(2,'alias',2,FALSE,FALSE,'user',?)",
    "{\"skillDir\":\""+target+"\"}");
  assertThrows(SkillEvolutionPolicy.Denied.class,()->policy.lesson("alias",2L,target.resolve("LESSONS.md"),p->"written"));
  jdbc.update("UPDATE mate_skill SET locked=FALSE,builtin=TRUE WHERE id=1");
  assertEquals("written",policy.lesson("alias",2L,target.resolve("LESSONS.md"),p->"written"));
 }
 @Test void writeEditAndAppendCannotMutateOtherWorkspaceEvenThroughAlias() throws Exception {
  Path root=Files.createDirectories(directory.resolve("2/sample")); Path file=root.resolve("SKILL.md"); Files.writeString(file,"before");
  Path alias=directory.resolve("alias"); Files.createSymbolicLink(alias,root);
  var i18n=mock(vip.mate.i18n.I18nService.class);
  var write=new WriteFileTool(i18n); var edit=new EditFileTool(i18n); var append=new AppendFileTool(i18n);
  for(Object tool:List.of(write,edit,append)) ReflectionTestUtils.setField(tool,"skillPaths",policy);
  assertTrue(write.write_file(alias.resolve("SKILL.md").toString(),"after",ctx).startsWith("Error:"));
  assertTrue(edit.edit_file(file.toString(),"before","after",false,ctx).startsWith("Error:"));
  assertTrue(append.append_file(file.toString(),"after",null,ctx).startsWith("Error:"));
  assertEquals("before",Files.readString(file));
  assertTrue(write.write_file(alias.resolve("new/leaf").toString(),"after",ctx).startsWith("Error:"));
  assertFalse(Files.exists(root.resolve("new")));
 }
 @Test void readOnlyAndCopyFromSkillRemainAllowedButAncestorDeletionCannotRun() throws Exception {
  Files.createDirectories(directory.resolve("2/sample"));
  assertEquals("read",policy.command("git -C 2/sample status",directory,ctx,()->"read"));
  assertEquals("copy",policy.command("cp 2/sample/SKILL.md out",directory,ctx,()->"copy"));
  assertTrue(policy.command("rm -rf 2",directory,ctx,()->fail("must not execute")).startsWith("Error:"));
 }
 @Test void explicitConfiguredPathIsProtectedAcrossWorkspaces() throws Exception {
  Path external=Files.createDirectories(directory.resolve("external")); skill.setConfigJson("{\"skillDir\":\""+external+"\"}");
  jdbc.update("UPDATE mate_skill SET config_json=? WHERE id=1",skill.getConfigJson());
  assertTrue(policy.file(external.resolve("missing/leaf").toString(),ctx,()->fail("must not write")).startsWith("Error:"));
 }
 @Test void establishedExplicitDirectoryConfigAliasesAreProtected() throws Exception {
  Path external=Files.createDirectories(directory.resolve("external-alias"));
  for(String key:List.of("path","directory")) {
   jdbc.update("UPDATE mate_skill SET config_json=? WHERE id=1","{\""+key+"\":\""+external+"\"}");
   assertTrue(policy.file(external.resolve("missing/leaf").toString(),ctx,()->fail("must not write")).startsWith("Error:"),key);
  }
 }
 @Test void unlockedAutonomousFileWriteRunsWhileRowLockIsHeld() throws Exception {
  jdbc.update("UPDATE mate_skill SET workspace_id=1,locked=FALSE WHERE id=1");
  Path file=directory.resolve("sample/SKILL.md");
  var write=new WriteFileTool(mock(vip.mate.i18n.I18nService.class)); ReflectionTestUtils.setField(write,"skillPaths",policy);
  String result=write.write_file(file.toString(),"after",ctx); assertFalse(result.startsWith("Error:"),result);
  assertEquals("after",Files.readString(file));
 }
 @Test void inlineMutationWithoutCallerCannotAssumeTargetWorkspace() throws Exception {
  jdbc.update("UPDATE mate_skill SET locked=FALSE WHERE id=1");
  Path root=Files.createDirectories(directory.resolve("2/sample")); Path file=root.resolve("SKILL.md"); Files.writeString(file,"before");
  var service=new vip.mate.skill.runtime.SkillScriptExecutionService(); ReflectionTestUtils.setField(service,"skillPaths",policy);
  assertFalse(service.executeCode("bash","printf after > SKILL.md",root,List.of(),Map.of(),10L).isSuccess());
  assertFalse(service.executeCode("bash","printf after > SKILL.md",root,List.of(),Map.of(),10L,ctx).isSuccess());
  assertEquals("before",Files.readString(file));
 }
 @Test void inlineReadRunsWithoutWritingTemporaryCodeInsideSkill() throws Exception {
  Path root=Files.createDirectories(directory.resolve("2/sample"));
  var service=new vip.mate.skill.runtime.SkillScriptExecutionService();
  ReflectionTestUtils.setField(service,"skillPaths",policy);
  var result=service.executeCode("bash","printf read-only",root,List.of(),Map.of(),10L);
  assertEquals(0,result.getExitCode()); assertEquals("read-only",result.getStdout());
  var cwd=service.executeCode("bash","pwd -P",root,List.of(),Map.of(),10L);
  assertEquals(root.toRealPath().toString(),cwd.getStdout().strip());
  try(var entries=Files.list(root)) { assertEquals(0,entries.count()); }
 }
}
