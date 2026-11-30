package vip.mate.audit.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import vip.mate.audit.model.AuditEventEntity;

@Mapper
public interface AuditEventMapper extends BaseMapper<AuditEventEntity> {
    @org.apache.ibatis.annotations.Select("SELECT * FROM mate_audit_event WHERE id = #{id} FOR UPDATE")
    AuditEventEntity selectEvolutionForUpdate(@org.apache.ibatis.annotations.Param("id") Long id);
}
