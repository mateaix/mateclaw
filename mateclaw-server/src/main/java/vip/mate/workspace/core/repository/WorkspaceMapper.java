package vip.mate.workspace.core.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import vip.mate.workspace.core.model.WorkspaceEntity;

/**
 * 工作区 Mapper
 *
 * @author MateClaw Team
 */
@Mapper
public interface WorkspaceMapper extends BaseMapper<WorkspaceEntity> {
    /** Stable database mutex for count-and-create, including an initially empty skill pool. */
    @Select("SELECT id FROM mate_workspace WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    Long lockForSkillLearning(@Param("id") Long id);

}
