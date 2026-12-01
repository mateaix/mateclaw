package vip.mate.skill.routine.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.time.LocalDateTime;
import vip.mate.skill.routine.model.SkillRoutineCandidateEntity;

/**
 * Data access for recurring-request candidates.
 *
 * @author MateClaw Team
 */
@Mapper
public interface SkillRoutineCandidateMapper extends BaseMapper<SkillRoutineCandidateEntity> {
    @Select("""
            SELECT * FROM mate_skill_routine_candidate
            WHERE id = #{id} AND workspace_id = #{workspaceId} AND agent_id = #{agentId} AND deleted = 0
            """)
    SkillRoutineCandidateEntity selectForPromotion(@Param("id") Long id,
            @Param("workspaceId") Long workspaceId, @Param("agentId") Long agentId);

    @Update("""
            UPDATE mate_skill_routine_candidate
            SET status = 'promoted', promoted_skill_name = #{name}, promoted_at = #{promotedAt},
                update_time = #{promotedAt}
            WHERE id = #{id} AND workspace_id = #{workspaceId} AND agent_id = #{agentId}
                AND status = #{expectedStatus} AND deleted = 0
            """)
    int markPromotedIfStatus(@Param("id") Long id, @Param("workspaceId") Long workspaceId,
            @Param("agentId") Long agentId, @Param("expectedStatus") String expectedStatus,
            @Param("name") String name, @Param("promotedAt") LocalDateTime promotedAt);
}
