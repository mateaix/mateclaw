package vip.mate.audit.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import vip.mate.audit.model.AuditEventEntity;

@Mapper
public interface AuditEventMapper extends BaseMapper<AuditEventEntity> {
    @Select("SELECT * FROM mate_audit_event WHERE id = #{id} FOR UPDATE")
    AuditEventEntity selectEvolutionForUpdate(@Param("id") Long id);
}
