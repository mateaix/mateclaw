package vip.mate.skill.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.repository.SkillMapper;
import vip.mate.skill.workspace.SkillWorkspaceManager;
import vip.mate.tool.guard.WorkspacePathGuard;
import java.nio.file.*;
import java.io.IOException;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Execution-entry policy, independent of tool approval/replay. This bounded lexical
 * check covers common shell and inline-code writes; arbitrary indirect scripts are
 * not a complete OS sandbox. Shipped script invocation remains available. Desktop
 * bridge paths use server-known lexical roots, not claims about remote symlinks.
 */
@Service
@RequiredArgsConstructor
public class SkillMutationPathPolicy {
    private final SkillMapper skills;
    private final SkillWorkspaceManager workspaces;
    private final SkillEvolutionPolicy policy;
    private final SkillEvolutionSuggestionService suggestions;
    private final ObjectMapper json;
    private final PlatformTransactionManager transactions;
    private static final Pattern MUTATION = Pattern.compile("(?is)(>>?|\\b(?:tee|cp|mv|rm|touch|mkdir|rmdir|truncate|install|unzip|dd|curl|wget|rsync|ln|chmod|chown|chgrp)\\b|\\b(?:sed|perl)\\s+[^;\\n]*-[^ ;\\n]*i|\\b(?:tar|git)\\b|\\bfind\\b[^\\n]*(?:-delete|-exec)|\\b(?:write_text|write_bytes|writeFile(?:Sync)?|appendFile(?:Sync)?|unlink(?:Sync)?|rename(?:Sync)?|replace|copyFile(?:Sync)?|copyfile|copy2|copy|remove|rmtree|makedirs|mkdir(?:Sync)?|rm(?:Sync)?)\\s*\\(|\\bopen\\s*\\(\\s*[^,\\n]+,\\s*(?:mode\\s*=\\s*)?['\"][^'\"]*[wax+][^'\"]*['\"])" );
    public static boolean mutating(String source) { return source != null && MUTATION.matcher(source).find(); }
    public static boolean overlaps(Path root, Path target) { return target.startsWith(root) || root.startsWith(target); }
    public static Path canonical(Path path) {
        Path absolute = path.toAbsolutePath().normalize(), prefix = absolute;
        Deque<Path> missing = new ArrayDeque<>();
        while (prefix != null && !Files.exists(prefix, LinkOption.NOFOLLOW_LINKS)) {
            missing.addFirst(prefix.getFileName()); prefix = prefix.getParent();
        }
        try {
            if (prefix == null) throw new IOException("No existing prefix");
            Path result = prefix.toRealPath();
            for (Path part : missing) result = result.resolve(part);
            return result.normalize();
        } catch (IOException e) { throw new IllegalArgumentException("Cannot resolve mutation path safely: " + path, e); }
    }
    public String file(String file, ToolContext ctx, Supplier<String> write) {
        Path cwd = cwd(ctx);
        Path target = Path.of(file); if (!target.isAbsolute()) target = cwd.resolve(target);
        return execute(List.of(target), ctx, false, "File mutation: " + file + "; use skill_manage suggest to describe the intended change", write);
    }
    public String localFile(String file, ToolContext ctx, Supplier<String> write) {
        return execute(List.of(Path.of(file).toAbsolutePath().normalize()), ctx, true, "Desktop file mutation: " + file, write);
    }
    public String command(String command, Path directory, ToolContext ctx, Supplier<String> execution) {
        if (!mutating(command)) return execution.get();
        Path base = directory == null ? cwd(ctx) : directory.toAbsolutePath().normalize();
        return execute(commandPaths(command, base), ctx, false, "Shell/code mutation requires review: " + sourceDescription(command), execution);
    }
    /** Inline sources live in scratch storage; only literal code writes target the supplied cwd. */
    public <T> T inline(String code, Path directory, Supplier<T> execution) { return inline(code, directory, null, execution); }
    public <T> T inline(String code, Path directory, ToolContext ctx, Supplier<T> execution) {
        return new TransactionTemplate(transactions).execute(status -> {
            List<Path> targets = new ArrayList<>();
            if (mutating(code)) targets.addAll(commandPaths(code, directory == null ? Path.of("").toAbsolutePath() : directory));
            targets = targets.stream().map(SkillMutationPathPolicy::canonical).toList();
            for (SkillEntity skill : skills.selectList(null)) if (matches(skill, targets, false)) {
                SkillEntity fresh = skills.selectForEvolution(skill.getId());
                if (fresh == null) throw new SkillEvolutionPolicy.Denied("Skill disappeared during execution");
                String denial = SkillEvolutionPolicy.denial(fresh, ChatOrigin.from(ctx).workspaceId(), true);
                if (denial != null) throw new SkillEvolutionPolicy.Denied(denial);
            }
            return execution.get();
        });
    }
    /** Lessons allow human/builtin notes, but every physical owner must be unlocked and visible. */
    public <T> T lesson(String name, Long workspaceId, Path file, java.util.function.Function<Path,T> write) {
        return new TransactionTemplate(transactions).execute(status -> {
            Path target = canonical(file);
            List<SkillEntity> candidates = skills.selectList(null).stream()
                    .sorted(Comparator.comparing(SkillEntity::getId)).toList();
            boolean subjectFound = false;
            for (SkillEntity candidate : candidates) {
                boolean subject = Objects.equals(name, candidate.getName())
                        && (Objects.equals(workspaceId, candidate.getWorkspaceId()) || Boolean.TRUE.equals(candidate.getBuiltin()));
                if (!subject && !matches(candidate, List.of(target), false)) continue;
                SkillEntity fresh = skills.selectForEvolution(candidate.getId());
                if (fresh == null) throw new SkillEvolutionPolicy.Denied("Skill no longer exists");
                if (!Boolean.TRUE.equals(fresh.getBuiltin()) && !Objects.equals(workspaceId, fresh.getWorkspaceId()))
                    throw new SkillEvolutionPolicy.Denied("Skill belongs to another workspace");
                if (Boolean.TRUE.equals(fresh.getLocked()))
                    throw new SkillEvolutionPolicy.Denied("Skill is locked; Lesson changes are protected");
                if (subject) {
                    if (!matches(fresh, List.of(target), false))
                        throw new SkillEvolutionPolicy.Denied("Lesson destination no longer belongs to this skill");
                    subjectFound = true;
                }
            }
            if (!subjectFound) throw new SkillEvolutionPolicy.Denied("Skill no longer exists");
            return write.apply(target);
        });
    }
    private static String sourceDescription(String source) { return SkillEvolutionSuggestionService.sanitize(source); }
    private String execute(List<Path> targets, ToolContext ctx, boolean lexical, String reason, Supplier<String> mutation) {
        ChatOrigin origin = ChatOrigin.from(ctx);
        return new TransactionTemplate(transactions).execute(status -> {
            List<Path> normalized = targets.stream().map(p -> lexical ? p.toAbsolutePath().normalize() : canonical(p)).toList();
            List<SkillEntity> candidates = skills.selectList(null).stream().sorted(Comparator.comparing(SkillEntity::getId)).toList();
            for (SkillEntity skill : candidates) if (matches(skill, normalized, lexical)) {
                SkillEntity fresh = skills.selectForEvolution(skill.getId());
                String denied = SkillEvolutionPolicy.denial(fresh, origin.workspaceId(), true);
                if (denied != null) {
                    if (fresh != null && Objects.equals(fresh.getWorkspaceId(), origin.workspaceId()))
                        return suggestions.propose(fresh, "suggest", reason, null, null, null, denied, origin);
                    return "Error: " + denied;
                }
            }
            return mutation.get();
        });
    }
    private boolean matches(SkillEntity skill, List<Path> targets, boolean lexical) {
        for (Path root : roots(skill)) {
            Path normalized = lexical ? root.toAbsolutePath().normalize() : canonical(root);
            for (Path target : targets) if (overlaps(normalized, target)) return true;
        }
        return false;
    }
    private List<Path> roots(SkillEntity skill) {
        List<Path> roots = new ArrayList<>();
        roots.add(workspaces.resolveConventionPath(skill.getName(), skill.getWorkspaceId()));
        // Protect legacy and built-in flat projections as well as scoped packages.
        roots.add(workspaces.getWorkspaceRoot().resolve(skill.getName()));
        if (skill.getConfigJson() != null && !skill.getConfigJson().isBlank()) {
            try {
                var config = json.readTree(skill.getConfigJson());
                String key = config.has("skillDir") ? "skillDir" : config.has("path") ? "path" : config.has("directory") ? "directory" : null;
                if (key != null) {
                    if (!config.get(key).isTextual() || config.get(key).asText().isBlank()) throw new IllegalArgumentException("Invalid skill directory");
                    roots.add(Path.of(config.get(key).asText()));
                }
            } catch (Exception e) { throw new IllegalArgumentException("Cannot establish skill path protection for " + skill.getId(), e); }
        }
        return roots;
    }
    private static Path cwd(ToolContext ctx) { Path dir = WorkspacePathGuard.getWorkingDirectory(ctx); return dir == null ? Path.of("").toAbsolutePath() : dir; }
    static List<Path> commandPaths(String source, Path cwd) {
        Map<String,String> vars = new HashMap<>();
        var assignment = Pattern.compile("(?:^|[;\\s])([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*['\"]?([^'\";\\s]+)").matcher(source);
        while (assignment.find()) vars.put(assignment.group(1), assignment.group(2));
        for (var entry : vars.entrySet()) {
            source = source.replace("${" + entry.getKey() + "}", entry.getValue()).replace("$" + entry.getKey(), entry.getValue());
            // Simple literal Python/JS variable arguments; arbitrary computed code remains outside this policy.
            source = source.replaceAll("(?<=\\()\\s*" + Pattern.quote(entry.getKey()) + "\\s*(?=[,)])", java.util.regex.Matcher.quoteReplacement("'" + entry.getValue() + "'"));
        }
        List<Path> paths = new ArrayList<>();
        List<String> segment = new ArrayList<>();
        StringBuilder rawSegment = new StringBuilder();
        Path base = cwd;
        var tokens = Pattern.compile("'([^']*)'|\"([^\"]*)\"|(>>?|[;|&\\n]+)|([^\\s;|&<>]+)").matcher(source);
        while (tokens.find()) {
            String token = tokens.group(1) != null ? tokens.group(1) : tokens.group(2) != null ? tokens.group(2) : tokens.group(3) != null ? tokens.group(3) : tokens.group(4);
            if (token.matches("[;|&\\n]+")) { base = segmentPaths(segment, rawSegment.toString(), base, paths); segment.clear(); rawSegment.setLength(0); }
            else { segment.add(token); rawSegment.append(tokens.group()).append(" "); }
        }
        segmentPaths(segment, rawSegment.toString(), base, paths);
        return paths;
    }
    private static Path segmentPaths(List<String> original, String body, Path base, List<Path> paths) {
        Path shellBase = base;
        boolean wrapped = false;
        List<String> words = new ArrayList<>(original);
        for (int i = 0; i < words.size(); i++) if (words.get(i).equals(">") || words.get(i).equals(">>")) {
            if (i + 1 < words.size()) addPath(paths, base, words.get(i + 1));
            words.subList(i, Math.min(i + 2, words.size())).clear(); i--;
        }
        while (!words.isEmpty() && words.getFirst().matches("[A-Za-z_][A-Za-z0-9_]*=.*")) words.removeFirst();
        if (words.isEmpty()) return shellBase;
        // Common literal wrappers do not change the permission of the nested command.
        while (!words.isEmpty() && Set.of("env","sudo","command","nohup","nice").contains(words.getFirst())) {
            wrapped = true;
            String wrapper = words.removeFirst();
            while (!words.isEmpty() && (words.getFirst().startsWith("-") || words.getFirst().matches("[A-Za-z_][A-Za-z0-9_]*=.*"))) {
                String option = words.removeFirst();
                if (wrapper.equals("env") && (option.equals("-C") || option.equals("--chdir")) && !words.isEmpty()) base = resolve(base,words.removeFirst());
                else if (wrapper.equals("env") && option.startsWith("--chdir=")) base = resolve(base,option.substring(8));
                else if ((Set.of("-u","-g").contains(option) || (wrapper.equals("nice") && option.equals("-n"))) && !words.isEmpty()) words.removeFirst();
            }
        }
        if (words.isEmpty()) return shellBase;
        String verb = Path.of(words.getFirst()).getFileName().toString();
        List<String> args = words.subList(1, words.size());
        if (verb.equals("cd")) return wrapped || args.isEmpty() ? shellBase : resolve(base, args.getFirst());
        if (Set.of("bash","sh","zsh","python","python3","node").contains(verb) && args.contains("-c")) {
            int index = args.indexOf("-c");
            if (index + 1 < args.size()) paths.addAll(commandPaths(args.get(index + 1), base));
            return shellBase;
        }
        if (verb.equals("dd")) {
            for (String arg : args) if (arg.startsWith("of=")) addPath(paths,base,arg.substring(3));
        } else if (verb.equals("curl") || verb.equals("wget")) {
            String output = optionDestination(args,verb.equals("curl") ? "-o" : "-O",verb.equals("curl") ? "--output" : "--output-document");
            if (output != null && !output.equals("-")) addPath(paths,base,output);
            if ((verb.equals("curl") && (args.contains("-O") || args.contains("--remote-name"))) || (verb.equals("wget") && output == null)) paths.add(base);
        } else if (verb.equals("unzip")) {
            String destination = optionDestination(args,"-d","--directory");
            paths.add(destination == null ? base : resolve(base,destination));
        } else if (verb.equals("git")) {
            int at = args.indexOf("-C");
            if (at >= 0 && at + 1 < args.size()) base = resolve(base, args.get(at + 1));
            if (args.stream().anyMatch(Set.of("add","commit","checkout","switch","restore","reset","clean","pull","merge","rebase","apply","am","cherry-pick","init","clone","rm","mv")::contains)) paths.add(base);
        } else if (verb.equals("tar")) {
            boolean extract = args.stream().anyMatch(a -> a.equals("--extract") || a.matches("-?[A-Za-z]*x[A-Za-z]*"));
            if (extract) { String destination = optionDestination(args,"-C","--directory"); paths.add(destination == null ? base : resolve(base,destination)); }
        } else if (verb.equals("find")) {
            if (args.stream().anyMatch(a -> a.equals("-delete") || a.startsWith("-exec"))) {
                for(String value:args) { if(value.startsWith("-")) break; addPath(paths,base,value); }
                int exec=args.indexOf("-exec"); if(exec<0) exec=args.indexOf("-execdir");
                if(exec>=0) paths.addAll(commandPaths(String.join(" ",args.subList(exec+1,args.size())).replace("{}",".").replace("\\;",""),base));
            }
        } else if (Set.of("chmod","chown","chgrp").contains(verb)) {
            boolean mode=false;
            for(String arg:args) if(!arg.startsWith("-")) { if(!mode) mode=true; else addPath(paths,base,arg); }
        } else if (verb.equals("cp") || verb.equals("install") || verb.equals("rsync") || verb.equals("ln")) {
            List<String> operands = args.stream().filter(a -> !a.startsWith("-")).toList();
            String destination = optionDestination(args,"-t","--target-directory");
            if (destination != null) addPath(paths,base,destination);
            else if (!operands.isEmpty()) addPath(paths,base,operands.getLast());
        } else if (Set.of("mv","rm","touch","mkdir","rmdir","truncate","tee").contains(verb)) {
            for (String value : args) if (!value.startsWith("-")) addPath(paths,base,value);
        } else if ((verb.equals("sed") || verb.equals("perl")) && args.stream().anyMatch(a -> a.equals("--in-place") || a.matches("-[A-Za-z]*i.*"))) {
            boolean expression = false;
            for (String value : args) if (!value.startsWith("-")) { if (!expression) expression = true; else addPath(paths,base,value); }
        }
        // Literal inline filesystem calls: Python pathlib/open and common JS APIs.
        // Keep Python/JS string delimiters; shell token decoding loses spaced mode literals.
        var literal = Pattern.compile("(?:Path|open|writeFile(?:Sync)?|appendFile(?:Sync)?|unlink(?:Sync)?|mkdir(?:Sync)?|rename(?:Sync)?|rm(?:Sync)?|remove|rmtree)\\s*\\(\\s*['\"]([^'\"]+)['\"]").matcher(body);
        if (mutating(body)) while (literal.find()) {
            String call = literal.group();
            String tail = body.substring(literal.end());
            if (call.startsWith("Path") && Pattern.compile("^\\s*\\)\\s*\\.\\s*(?:read_text|read_bytes|exists|is_file|is_dir|stat)\\s*\\(").matcher(tail).find()) continue;
            if (call.startsWith("open")) {
                var mode = Pattern.compile("^\\s*,\\s*(?:mode\\s*=\\s*)?['\"]([^'\"]+)['\"]").matcher(tail);
                if (!mode.find() || !mode.group(1).matches(".*[wax+].*")) continue;
            }
            addPath(paths,base,literal.group(1));
        }
        var rename = Pattern.compile("(?:rename(?:Sync)?|replace)\\s*\\(\\s*['\"]([^'\"]+)['\"]\\s*,\\s*['\"]([^'\"]+)['\"]").matcher(body);
        while (rename.find()) { addPath(paths,base,rename.group(1)); addPath(paths,base,rename.group(2)); }
        var copy = Pattern.compile("(?:copyFile(?:Sync)?|copyfile|copy2|copy)\\s*\\(\\s*['\"]([^'\"]+)['\"]\\s*,\\s*['\"]([^'\"]+)['\"]").matcher(body);
        while (copy.find()) addPath(paths,base,copy.group(2));
        return shellBase;
    }
    private static String optionDestination(List<String> args, String shortOption, String longOption) {
        for (int i=0;i<args.size();i++) {
            String arg=args.get(i);
            if ((arg.equals(shortOption) || arg.equals(longOption)) && i+1<args.size()) return args.get(i+1);
            if (arg.startsWith(longOption+"=")) return arg.substring(longOption.length()+1);
            if (arg.startsWith(shortOption) && arg.length()>shortOption.length()) return arg.substring(shortOption.length());
        }
        return null;
    }
    private static Path resolve(Path base, String token) {
        if (token.contains("$") || token.contains("`")) throw new SkillEvolutionPolicy.Denied("Mutation destination must be a literal path or a locally assigned variable");
        Path value = Path.of(token); return (value.isAbsolute() ? value : base.resolve(value)).normalize();
    }
    private static void addPath(List<Path> paths, Path base, String value) {
        try { paths.add(resolve(base,value)); }
        catch (InvalidPathException e) { paths.add(base); }
    }
}
