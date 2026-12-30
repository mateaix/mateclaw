package vip.mate.trigger.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import vip.mate.trigger.model.TriggerEntity;

@Mapper
public interface TriggerMapper extends BaseMapper<TriggerEntity> {

    /**
     * Count one fire before dispatching. The {@code max_fires} check and the
     * increment are one statement, so concurrent events (also on other
     * instances) cannot both take the last fire.
     *
     * @return 0 when the trigger has no fire left
     */
    @Update("UPDATE mate_trigger SET fire_count = COALESCE(fire_count, 0) + 1 "
            + "WHERE id = #{id} AND (max_fires IS NULL OR max_fires <= 0 "
            + "OR COALESCE(fire_count, 0) < max_fires)")
    int reserveFire(@Param("id") long id);

    /** Give back a reserved fire whose dispatch did not fire. */
    @Update("UPDATE mate_trigger SET fire_count = fire_count - 1 WHERE id = #{id} AND fire_count > 0")
    int releaseFire(@Param("id") long id);
}
