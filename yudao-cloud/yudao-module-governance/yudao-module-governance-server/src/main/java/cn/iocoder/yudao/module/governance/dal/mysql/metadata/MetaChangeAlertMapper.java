package cn.iocoder.yudao.module.governance.dal.mysql.metadata;

import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaChangeAlertDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaChangeDO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface MetaChangeAlertMapper {

    // 类型切换统一进入人工核查；长度、精度、标度只在观测值明确缩小时告警。
    String RISK_FILTER = """
            ch.deleted = 0 AND ch.change_source = 1 AND ch.table_id IS NOT NULL
              AND (
                    (ch.change_type = 3 AND ch.object_type IN (2, 3))
                 OR (ch.change_type = 2 AND ch.object_type = 3 AND
                        (ch.property = 'DATA_TYPE' OR
                            (ch.property IN ('LENGTH', 'PRECISION', 'SCALE') AND
                             CASE WHEN ch.before_value ~ '^[0-9]{1,12}$' AND ch.after_value ~ '^[0-9]{1,12}$'
                                  THEN ch.after_value::bigint < ch.before_value::bigint
                                  ELSE false END)))
              )
            """;

    @Insert("""
            INSERT INTO dh_governance_meta_change_alert (instance_id, table_id, receiver_id, change_count, status)
            SELECT #{instanceId}, changed.table_id, recipient.receiver_id, changed.change_count,
                CASE WHEN recipient.receiver_id = 0 THEN 'UNASSIGNED' ELSE 'PENDING' END
            FROM (
                SELECT ch.table_id, count(*)::integer AS change_count
                FROM dh_governance_meta_change ch
                WHERE ch.instance_id = #{instanceId} AND
            """ + RISK_FILTER + """
                GROUP BY ch.table_id
            ) changed
            JOIN dh_governance_meta_table t ON t.id = changed.table_id AND t.deleted = 0
            CROSS JOIN LATERAL (
                SELECT DISTINCT receiver_id
                FROM unnest(ARRAY[t.tech_leader_user_id, t.business_leader_user_id]) AS owners(receiver_id)
                WHERE receiver_id > 0
                UNION ALL
                SELECT GREATEST(COALESCE(#{taskOwnerId,jdbcType=BIGINT}, 0), 0)
                WHERE COALESCE(t.tech_leader_user_id, 0) <= 0 AND COALESCE(t.business_leader_user_id, 0) <= 0
            ) recipient
            ON CONFLICT (instance_id, table_id, receiver_id) DO NOTHING
            """)
    int enqueue(@Param("instanceId") Long instanceId, @Param("taskOwnerId") Long taskOwnerId);

    @Select("""
            SELECT * FROM dh_governance_meta_change_alert
            WHERE table_id = #{tableId} AND instance_id = #{instanceId}
            ORDER BY id
            """)
    List<MetaChangeAlertDO> selectDelivery(@Param("tableId") Long tableId, @Param("instanceId") Long instanceId);

    @Select("""
            SELECT COALESCE(max(ch.instance_id), 0) FROM dh_governance_meta_change ch
            WHERE ch.table_id = #{tableId} AND
            """ + RISK_FILTER)
    long selectLatestInstanceId(@Param("tableId") Long tableId);

    @Select("""
            SELECT ch.* FROM dh_governance_meta_change ch
            WHERE ch.table_id = #{tableId} AND ch.instance_id = #{instanceId} AND
            """ + RISK_FILTER + """
            ORDER BY ch.id LIMIT 101
            """)
    List<MetaChangeDO> selectRiskChanges(@Param("tableId") Long tableId, @Param("instanceId") Long instanceId);

    @Update("""
            UPDATE dh_governance_meta_change_alert SET status = 'FAILED', claim_token = NULL, update_time = CURRENT_TIMESTAMP
            WHERE id IN (SELECT id FROM dh_governance_meta_change_alert
                         WHERE status = 'SENDING' AND attempts >= 5 AND next_attempt_at <= CURRENT_TIMESTAMP
                         ORDER BY next_attempt_at, id LIMIT 50)
              AND status = 'SENDING' AND attempts >= 5 AND next_attempt_at <= CURRENT_TIMESTAMP
            """)
    int expireExhausted();

    @Select(value = """
            UPDATE dh_governance_meta_change_alert a
            SET status = 'SENDING', attempts = attempts + 1, claim_token = #{claimToken},
                next_attempt_at = CURRENT_TIMESTAMP + interval '2 minutes', update_time = CURRENT_TIMESTAMP
            WHERE id = (
                SELECT id FROM dh_governance_meta_change_alert
                WHERE status IN ('PENDING','SENDING') AND attempts < 5 AND next_attempt_at <= CURRENT_TIMESTAMP
                ORDER BY next_attempt_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
            )
            RETURNING a.*
            """, affectData = true)
    MetaChangeAlertDO claim(@Param("claimToken") String claimToken);

    @Update("""
            UPDATE dh_governance_meta_change_alert
            SET status = CASE WHEN #{messageId,jdbcType=BIGINT} IS NOT NULL THEN 'DELIVERED'
                              WHEN attempts >= 5 THEN 'FAILED' ELSE 'PENDING' END,
                message_id = #{messageId,jdbcType=BIGINT}, claim_token = NULL,
                next_attempt_at = CURRENT_TIMESTAMP + attempts * interval '1 minute',
                update_time = CURRENT_TIMESTAMP
            WHERE id = #{id} AND status = 'SENDING' AND claim_token = #{claimToken}
            """)
    int finish(@Param("id") Long id, @Param("claimToken") String claimToken, @Param("messageId") Long messageId);
}
