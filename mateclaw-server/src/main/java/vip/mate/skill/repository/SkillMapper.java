package vip.mate.skill.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import vip.mate.skill.model.SkillEntity;

/**
 * 技能 Mapper
 *
 * @author MateClaw Team
 */
@Mapper
public interface SkillMapper extends BaseMapper<SkillEntity> {

    @Select("SELECT * FROM mate_skill WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    SkillEntity selectForEvolution(@Param("id") Long id);

    @Select("SELECT * FROM mate_skill WHERE name = #{name} AND deleted = 0 "
            + "AND (workspace_id = #{workspaceId} OR builtin = TRUE) ORDER BY builtin DESC LIMIT 1 FOR UPDATE")
    SkillEntity selectNamedForEvolution(@Param("name") String name, @Param("workspaceId") Long workspaceId);

    /**
     * RFC-090 §14.5 — physical delete bypassing the {@code deleted}
     * logical-delete flag. Used by the admin "hard delete" path
     * ({@code DELETE /skills/{id}}); the user-facing "uninstall" path
     * still goes through {@link BaseMapper#deleteById} so the row can
     * be recovered by re-installing the same skill name.
     */
    @Delete("DELETE FROM mate_skill WHERE id = #{id}")
    int hardDeleteById(@Param("id") Long id);
}
