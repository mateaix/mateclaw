package vip.mate.team.service;

import org.jgrapht.alg.matching.MaximumWeightBipartiteMatching;
import org.jgrapht.graph.DefaultWeightedEdge;
import org.jgrapht.graph.SimpleWeightedGraph;
import vip.mate.agent.model.AgentEntity;
import vip.mate.team.service.TeamTemplateCatalog.Seat;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class TeamDutyMatcher {
    private TeamDutyMatcher() {}

    // Shared bilingual vocabulary for capabilities whose descriptions have no literal overlap.
    private static final List<Pattern> CAPABILITIES = List.of(
            capability("拆解|拆成|分解目标|可执行步骤|任务规划|里程碑", "executable steps|task planning|milestones|break down"),
            capability("日常问答|日常问题|通用问答", "day[- ]to[- ]day questions|everyday questions"),
            capability("数据分析|分析数据", "data analysis|analy[sz]e data"),
            capability("工具调用|调用工具", "tool calling|call tools"),
            capability("推理|分步思考|逻辑论证", "reasoning|deliberation"),
            capability("派工|分派任务|主持|协调", "delegate|delegation|coordinate|facilitate"),
            capability("排版", "typesetting|page layout"),
            capability("配图|插图", "illustration|illustrations"),
            capability("选题|图文创作|内容编辑", "editorial|content editing"),
            capability("交付", "delivery"),
            capability("可行性", "feasibility"),
            capability("风险|风控", "risk|risks"),
            capability("回滚", "rollback"),
            capability("预算|成本核算", "budget|budgeting|cost accounting"));
    private static final Pattern WORD = Pattern.compile("[a-z][a-z0-9-]{2,}|[\\p{IsHan}]{2,}");
    private static final Set<String> STOP = Set.of("the", "and", "for", "with", "into", "from", "work",
            "task", "tasks", "that", "this", "your", "team", "complete", "assigned", "负责", "任务", "完成",
            "进行", "工作", "协助", "处理", "相关", "提供", "支持", "负责完成");

    private static Pattern capability(String chinese, String english) {
        return Pattern.compile("(?:" + chinese + ")|\\b(?:" + english + ")\\b");
    }

    private static String normalize(String value) {
        return Normalizer.normalize(Objects.toString(value, ""), Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).strip();
    }

    private record Profile(Set<String> tokens, Set<Pattern> capabilities) {
        static Profile of(String text) {
            String normalized = normalize(text);
            Set<String> tokens = new HashSet<>();
            WORD.matcher(normalized).results().forEach(match -> {
                String word = match.group();
                if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
                    int[] chars = word.codePoints().toArray();
                    for (int i = 0; i + 1 < chars.length; i++) tokens.add(new String(chars, i, 2));
                } else tokens.add(word);
            });
            tokens.removeAll(STOP);
            Set<Pattern> concepts = new HashSet<>();
            for (Pattern capability : CAPABILITIES) {
                if (capability.matcher(normalized).find()) concepts.add(capability);
            }
            return new Profile(tokens, concepts);
        }

        int affinity(Profile other) {
            int concepts = overlap(capabilities, other.capabilities);
            int shared = overlap(tokens, other.tokens);
            int union = tokens.size() + other.tokens.size() - shared;
            int lexical = shared > 0 && (shared >= 2 || union == 1) ? 100 * shared / union : 0;
            return concepts * 35 + (lexical >= 20 ? lexical : 0);
        }
    }

    private static <T> int overlap(Set<T> left, Set<T> right) {
        return (int) left.stream().filter(right::contains).count();
    }

    record Ranked(AgentEntity employee, int score) {}
    record Recommendations(Map<String, List<Ranked>> ranked, Map<String, Long> suggested) {}

    static Recommendations recommend(List<Seat> seats, List<AgentEntity> employees) {
        var graph = new SimpleWeightedGraph<String, DefaultWeightedEdge>(DefaultWeightedEdge.class);
        Set<String> positions = new LinkedHashSet<>();
        Set<String> people = new LinkedHashSet<>();
        Map<Long, Profile> profiles = new HashMap<>();
        employees = employees.stream().sorted(Comparator.comparing(AgentEntity::getId)).toList();
        for (AgentEntity employee : employees) {
            String id = employee.getId().toString();
            people.add(id);
            graph.addVertex(id);
            profiles.put(employee.getId(), Profile.of(Objects.toString(employee.getDescription(), "")
                    + " " + Objects.toString(employee.getTags(), "")));
        }
        Map<String, List<Ranked>> ranked = new LinkedHashMap<>();
        for (Seat seat : seats) {
            positions.add(seat.key());
            graph.addVertex(seat.key());
            Profile duty = Profile.of(seat.matchDuty());
            List<String> hints = seat.hints().isEmpty() ? List.of(seat.title()) : seat.hints();
            String aliases = hints.stream().map(TeamDutyMatcher::normalize)
                    .filter(hint -> !hint.isEmpty()).map(Pattern::quote).collect(Collectors.joining("|"));
            Pattern titleOrTag = aliases.isEmpty() ? null
                    : Pattern.compile("(?<![a-z0-9])(?:" + aliases + ")(?![a-z0-9])");
            List<Ranked> candidates = new ArrayList<>();
            for (AgentEntity employee : employees) {
                if (!seat.eligible(employee)) continue;
                int affinity = duty.affinity(profiles.get(employee.getId()));
                String labels = normalize(employee.getName()) + " " + normalize(employee.getTags());
                boolean titleMatch = titleOrTag != null && titleOrTag.matcher(labels).find();
                // A copied job title alone cannot override two unrelated descriptions.
                boolean allowTitle = affinity > 0 || !seat.hints().isEmpty() || normalize(seat.matchDuty()).isEmpty()
                        || normalize(employee.getDescription()).isEmpty();
                int score = affinity + (titleMatch && allowTitle ? 16 : 0);
                candidates.add(new Ranked(employee, score));
            }
            candidates.sort(Comparator.comparingInt(Ranked::score).reversed()
                    .thenComparing(candidate -> candidate.employee().getId()));
            ranked.put(seat.key(), candidates);
            for (Ranked candidate : candidates) {
                if (candidate.score() == 0) break;
                var edge = graph.addEdge(seat.key(), candidate.employee().getId().toString());
                graph.setEdgeWeight(edge, candidate.score());
            }
        }
        Map<String, Long> suggested = new HashMap<>();
        var matching = new MaximumWeightBipartiteMatching<>(graph, positions, people).getMatching();
        for (var edge : matching.getEdges()) {
            suggested.put(graph.getEdgeSource(edge), Long.valueOf(graph.getEdgeTarget(edge)));
        }
        return new Recommendations(ranked, suggested);
    }
}
