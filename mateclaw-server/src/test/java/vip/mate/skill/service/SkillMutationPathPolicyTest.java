package vip.mate.skill.service;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
class SkillMutationPathPolicyTest {
 @TempDir Path dir;
 @Test void resolvesExistingSymlinkPrefixForMissingLeaf() throws Exception {
  Path real = Files.createDirectory(dir.resolve("real"));
  Files.createSymbolicLink(dir.resolve("alias"), real);
  assertEquals(real.toRealPath().resolve("new/leaf"), SkillMutationPathPolicy.canonical(dir.resolve("alias/new/leaf")));
 }
 @Test void componentMatchingProtectsAncestorsWithoutSiblingPrefixCollision() {
  Path root = dir.resolve("skill");
  assertTrue(SkillMutationPathPolicy.overlaps(root, dir));
  assertTrue(SkillMutationPathPolicy.overlaps(root, root.resolve("LESSONS.md")));
  assertFalse(SkillMutationPathPolicy.overlaps(root, dir.resolve("skill-other/file")));
 }
 @Test void shellTargetsExcludeReadSourcesAndReadOnlyGit() {
  assertEquals(java.util.List.of(dir.resolve("out")), SkillMutationPathPolicy.commandPaths("cp skill/SKILL.md out",dir));
  assertTrue(SkillMutationPathPolicy.commandPaths("git -C skill status",dir).isEmpty());
  assertTrue(SkillMutationPathPolicy.commandPaths("cat skill/SKILL.md; printf hi > out",dir).contains(dir.resolve("out")));
  assertFalse(SkillMutationPathPolicy.commandPaths("cat skill/SKILL.md; printf hi > out",dir).contains(dir.resolve("skill/SKILL.md")));
  assertTrue(SkillMutationPathPolicy.commandPaths("mv skill elsewhere",dir).contains(dir.resolve("skill")));
  assertTrue(SkillMutationPathPolicy.commandPaths("tar -xf x.tar -C skill",dir).contains(dir.resolve("skill")));
 }
 @Test void wrappersOptionsAndVariablesCannotHideMutationDestinations() {
  for(String command: java.util.List.of("env rm skill/file","command rm skill/file","cp -t skill src","cp --target-directory=skill src","tar -xf a.tar -Cskill","tar -xf a.tar --directory=skill","tee -- skill/file","perl -i -pe 's/a/b/' skill/file"))
   assertTrue(SkillMutationPathPolicy.commandPaths(command,dir).stream().anyMatch(p -> p.startsWith(dir.resolve("skill"))),command);
  assertThrows(SkillEvolutionPolicy.Denied.class,()->SkillMutationPathPolicy.commandPaths("rm $UNKNOWN_DEST",dir));
  assertTrue(SkillMutationPathPolicy.commandPaths("target = 'skill/file'; Path(target).write_text('new')",dir).contains(dir.resolve("skill/file")));
  for(String function : java.util.List.of("writeFile","writeFileSync","appendFile","appendFileSync","mkdir","mkdirSync","unlink","unlinkSync","rename","renameSync")) {
   String code="fs."+function+"('src','skill/file')";
   assertTrue(SkillMutationPathPolicy.mutating(code),code);
   assertFalse(SkillMutationPathPolicy.commandPaths(code,dir).isEmpty(),code);
  }
  for(String call : java.util.List.of("fs.renameSync","fs.copyFileSync","fs.copyFile","os.rename","os.replace","shutil.copyfile","shutil.copy2","shutil.copy")) {
   String code=call+"('src','skill/file')";
   assertTrue(SkillMutationPathPolicy.mutating(code),code);
   assertTrue(SkillMutationPathPolicy.commandPaths(code,dir).contains(dir.resolve("skill/file")),code);
  }
  assertTrue(SkillMutationPathPolicy.commandPaths("echo ok\nrm skill/file",dir).contains(dir.resolve("skill/file")));
 }
 @Test void explicitDownloadAndDeviceOutputTargetsAreProtected() {
  for(String command:java.util.List.of("dd if=src of=skill/file","curl https://x -o skill/file","curl https://x --output=skill/file","wget https://x -O skill/file")) {
   assertTrue(SkillMutationPathPolicy.mutating(command),command);
   assertTrue(SkillMutationPathPolicy.commandPaths(command,dir).contains(dir.resolve("skill/file")),command);
  }
  assertTrue(SkillMutationPathPolicy.commandPaths("curl https://x",dir).isEmpty());
 }
 @Test void commonMetadataAndRecursiveUtilitiesExposeWriteTargets() {
  for(String command:java.util.List.of("rsync -a src skill/","ln -s src skill/file","find skill -delete","chmod 644 skill/file","chown user skill/file","chgrp staff skill/file","sudo -n rm skill/file")) {
   assertTrue(SkillMutationPathPolicy.mutating(command),command);
   assertTrue(SkillMutationPathPolicy.commandPaths(command,dir).stream().anyMatch(p->p.startsWith(dir.resolve("skill"))),command);
  }
  assertFalse(SkillMutationPathPolicy.mutating("open('skill/file','rb').read()"));
  for(String mode:java.util.List.of("r+","w+","a+","wb")) assertTrue(SkillMutationPathPolicy.mutating("open('skill/file','"+mode+"').write('x')"),mode);
 }
 @Test void inlineReadTemplatesAreNotMistakenForOutputTargets() {
  for(String code:java.util.List.of("(Path('skill/template').read_text(), Path('out').write_text('x'))", "(open('skill/template','r').read(), open('out','w').write('x'))", "(open('skill/template').read(), open('out','w').write('x'))")) {
   var paths=SkillMutationPathPolicy.commandPaths(code,dir);
   assertFalse(paths.contains(dir.resolve("skill/template")),code);
   assertTrue(paths.contains(dir.resolve("out")),code);
  }
 }
 @Test void spacedPythonModesRetainLiteralQuotes() {
  for(String code:java.util.List.of("open('skill/file', 'w').write('x')", "with open('skill/file', mode = 'a') as f: f.write('x')")) {
   assertTrue(SkillMutationPathPolicy.commandPaths(code,dir).contains(dir.resolve("skill/file")),code);
  }
 }
 @Test void commandLocalDirectoriesDoNotChangeFollowingShellCommands() {
  for(String command:java.util.List.of("cd skill; git -C ../safe status; printf x > SKILL.md", "cd skill; env -C ../safe true; printf x > SKILL.md")) {
   assertTrue(SkillMutationPathPolicy.commandPaths(command,dir).contains(dir.resolve("skill/SKILL.md")),command);
  }
  assertTrue(SkillMutationPathPolicy.commandPaths("env -C safe sh -c 'printf x > out'; printf x > next",dir).containsAll(java.util.List.of(dir.resolve("safe/out"),dir.resolve("next"))));
 }
 @Test void detectsShellAndInlineMutationButAllowsReads() {
  assertTrue(SkillMutationPathPolicy.mutating("printf hi > SKILL.md"));
  assertTrue(SkillMutationPathPolicy.mutating("sed -i 's/a/b/' SKILL.md"));
  assertTrue(SkillMutationPathPolicy.mutating("Path('SKILL.md').write_text('x')"));
  assertFalse(SkillMutationPathPolicy.mutating("cat SKILL.md"));
  assertFalse(SkillMutationPathPolicy.mutating("print(1)"));
 }
}
