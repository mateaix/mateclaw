package vip.mate.workspace.core.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import vip.mate.workspace.core.model.WorkspaceEntity;

/**
 * 工作区 Mapper
 *
 * @author MateClaw Team
 */
@Mapper
public interface WorkspaceMapper extends BaseMapper<WorkspaceEntity> {
    @org.apache.ibatis.annotations.Select("SELECT id FROM mate_workspace WHERE id = #{id} AND deleted = 0")
    Long findForSkillLearning(@org.apache.ibatis.annotations.Param("id") Long id);

    /** Stable database mutex for count-and-create, including an initially empty skill pool. */
    @org.apache.ibatis.annotations.Select("SELECT id FROM mate_workspace WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    Long lockForSkillLearning(@org.apache.ibatis.annotations.Param("id") Long id);

}
