package com.nexamall.merchant;

import org.apache.ibatis.annotations.*;

@Mapper
interface StateStore {
    record State(int version, String intent, String restriction, boolean closed) {}

    @Select("""
            SELECT s.version,s.intent,s.restriction,s.closed FROM merchant.shop s
            WHERE s.id=#{shop}::uuid AND (#{reviewer} OR EXISTS (
                SELECT 1 FROM merchant.proprietor p WHERE p.business_id=s.business_id
                AND p.subject=#{subject}::uuid AND p.domain='MERCHANT' AND p.issuer='http://127.0.0.1:9081')
                OR EXISTS (SELECT FROM merchant.active_action a WHERE a.shop_id=s.id
                    AND a.subject=#{subject}::uuid AND a.action='VIEW'))
            """)
    State read(String shop, String subject, boolean reviewer);

    @Update("""
            UPDATE merchant.shop SET version=version+1,intent=#{next.intent},restriction=#{next.restriction},
                closed=#{next.closed}
            WHERE id=#{shop}::uuid AND version=#{next.version}-1 AND NOT closed
            """)
    int change(String shop, State next);

    @Insert("""
            INSERT INTO merchant.shop_audit(shop_id,version,actor,domain,action,reason,request_id)
            VALUES(#{shop}::uuid,#{version},#{subject}::uuid,#{domain},#{action},#{reason},#{request}::uuid)
            """)
    void audit(String shop, int version, String subject, String domain, String action, String reason, String request);
}
