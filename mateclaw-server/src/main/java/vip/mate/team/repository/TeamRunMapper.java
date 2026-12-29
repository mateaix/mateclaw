package vip.mate.team.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import vip.mate.team.model.TeamRunEntity;

import java.util.List;

/** Persistent team run mapper. */
@Mapper
public interface TeamRunMapper extends BaseMapper<TeamRunEntity> {
    /** Keep unresolved runs visible even when newer work has already finished. */
    @Select("""
            SELECT r.* FROM mate_team_run r
            JOIN mate_agent_team t ON t.id = r.team_id AND t.workspace_id = r.workspace_id AND t.deleted = 0
            WHERE r.workspace_id = #{workspaceId} AND r.deleted = 0 AND (
                r.status NOT IN ('completed', 'cancelled') OR r.id IN (
                    SELECT id FROM (
                        SELECT id, ROW_NUMBER() OVER (PARTITION BY team_id ORDER BY completed_at DESC, id DESC) AS pos
                        FROM mate_team_run WHERE workspace_id = #{workspaceId} AND deleted = 0
                            AND status = 'completed' AND final_summary IS NOT NULL
                    ) ranked WHERE pos = 1
                )
            ) ORDER BY r.update_time DESC, r.id DESC
            """)
    List<TeamRunEntity> rosterRuns(@Param("workspaceId") Long workspaceId);
}
