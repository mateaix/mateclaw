package vip.mate.skill.workspace;

import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.service.SkillFileService;

import java.util.Map;

/** Exact pre-#715 release fingerprints. Unknown bytes may be user edits. */
public final class BundledDependencyRepair {
    private BundledDependencyRepair() {}

    private static final Map<String, String> ORIGINALS = Map.of(
            "research-paper-writing/references/experiment-patterns.md",
            "970ca8f0f667600623c8b21a1e888c973cc37f1386e47f7ea5c41ab3d2482e1c",
            "p5js/scripts/serve.sh",
            "65c28a2bff1dbf74f86fe027ead37eaa02da02a146c33cef4af36bc0b51c9917",
            "news/SKILL.md",
            "4f911dfc7f24a04cdf06fd9c512b8f4983bf0152ac703ea4074ebef9193b6b0b",
            "sketch/SKILL.md",
            "12fc60da4114ed79e2f3eb2b1aa0914341543b63a66416cdd71b89aa3c2f302f",
            "spike/SKILL.md",
            "d1b495d8915b0be83f51d1161691181bc3d3beaf3ac0a25d4f8d8794f538ee64",
            "ascii-art/SKILL.md",
            "fed4b8a06c56b6f6d5f1bd2165399f0d76abdd3f30930d64a47bd96f09f2a087",
            "requesting-code-review/SKILL.md",
            "bdfa7d4edc1769b1005e5aab3399a15fba083d281398820e8f9eeaa6d15d4ffc"
    );

    public static boolean affected(String skill) {
        return ORIGINALS.keySet().stream().anyMatch(path -> path.startsWith(skill + "/"));
    }

    public static boolean appliesToVersion(String skill, String version) {
        String patchedVersion = switch (skill) {
            case "news", "requesting-code-review" -> "2.0.0";
            case "research-paper-writing" -> "1.1.0";
            case "ascii-art" -> "4.0.0";
            default -> "1.0.0";
        };
        return patchedVersion.equals(version);
    }

    public static boolean patchedManifest(SkillEntity skill) {
        return targeted(skill.getName(), "SKILL.md") && canRepair(skill)
                && appliesToVersion(skill.getName(), skill.getVersion());
    }

    public static boolean originalManifest(String name, String hash) {
        return hash != null && hash.equals(ORIGINALS.get(name + "/SKILL.md"));
    }

    static boolean targeted(String skill, String path) {
        return ORIGINALS.containsKey(skill + "/" + path);
    }

    static boolean original(String skill, String path, byte[] bytes) {
        return targeted(skill, path) && SkillFileService.sha256Hex(bytes).equals(ORIGINALS.get(skill + "/" + path));
    }

    public static boolean canRepair(SkillEntity skill) {
        return Boolean.TRUE.equals(skill.getBuiltin()) && !Boolean.TRUE.equals(skill.getLocked())
                && (skill.getWorkspaceId() == null || skill.getWorkspaceId() == 1L);
    }

    public static boolean preserveManifest(SkillEntity skill, String bundled) {
        String name = skill.getName();
        if (!affected(name)) return false;
        if (!canRepair(skill)) return true;
        String current = skill.getSkillContent();
        return current != null && !current.isBlank() && !current.equals(bundled)
                && !SkillFileService.sha256Hex(current).equals(ORIGINALS.get(name + "/SKILL.md"));
    }
}
