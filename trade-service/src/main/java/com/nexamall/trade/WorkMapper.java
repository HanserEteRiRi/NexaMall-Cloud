package com.nexamall.trade;

import java.util.UUID;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface WorkMapper {
    record Lease(UUID purchaseId, String kind, long generation) {}

    @Update("""
            UPDATE trade.work SET state='REVIEW', lease_until=NULL, last_failure='LEASE_EXPIRED'
             WHERE kind=#{kind} AND state='LEASED' AND lease_until <= now() AND generation >= 3
            """)
    int expireExhausted(String kind);

    default Lease claim(String kind) {
        return claimFor(kind, 60);
    }

    @Select(value = """
            WITH candidate AS (
                SELECT purchase_id, kind FROM trade.work
                 WHERE kind=#{kind} AND due_at <= now() AND generation < 3
                   AND ((state='READY' AND (retry_at IS NULL OR retry_at <= now()))
                        OR (state='LEASED' AND lease_until <= now()))
                 ORDER BY due_at, purchase_id LIMIT 1 FOR UPDATE SKIP LOCKED
            )
            UPDATE trade.work w
               SET state='LEASED', generation=generation+1,
                   lease_until=clock_timestamp()+#{leaseSeconds} * interval '1 second',
                   retry_at=NULL, last_failure=CASE WHEN state='LEASED' THEN 'LEASE_EXPIRED' ELSE last_failure END
              FROM candidate c WHERE w.purchase_id=c.purchase_id AND w.kind=c.kind
            RETURNING w.purchase_id, w.kind, w.generation
            """, affectData = true)
    Lease claimFor(@Param("kind") String kind, @Param("leaseSeconds") int leaseSeconds);

    String OWNER = """
             WHERE purchase_id=#{lease.purchaseId} AND kind=#{lease.kind} AND generation=#{lease.generation}
               AND state='LEASED' AND lease_until > clock_timestamp()
            """;

    String FINISH = "UPDATE trade.work SET state='DONE', lease_until=NULL, completed_at=clock_timestamp() " + OWNER;

    // The only effect of reaching the deadline is registering a pending check.
    @Update("WITH finished AS (" + FINISH + """
              AND kind='DUE' RETURNING purchase_id)
            INSERT INTO trade.payment_review (purchase_id) SELECT purchase_id FROM finished
            ON CONFLICT DO NOTHING
            """)
    int register(@Param("lease") Lease lease);

    @Update(FINISH + " AND kind='PUBLISH'")
    int published(@Param("lease") Lease lease);

    @Update("""
            UPDATE trade.work SET state=CASE WHEN generation >= 3 THEN 'REVIEW' ELSE 'READY' END,
                   retry_at=CASE WHEN generation < 3 THEN clock_timestamp()+interval '1 second' * power(2,generation-1) END,
                   lease_until=NULL, last_failure=#{reason}
            """ + OWNER)
    int fail(@Param("lease") Lease lease, @Param("reason") String reason);
}
