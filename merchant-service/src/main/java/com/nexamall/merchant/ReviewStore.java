package com.nexamall.merchant;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
interface ReviewStore {
    @Update("""
            UPDATE merchant.application SET status=#{decision}, reason=#{reason}
            WHERE id=#{id}::uuid AND version=#{version} AND status='PENDING'
            """)
    int decide(String id, int version, String decision, String reason);

    @Insert("""
            INSERT INTO merchant.decision(application,applicant,version,reviewer,request_id,decision,reason)
            SELECT id,applicant,version,#{reviewer}::uuid,#{request}::uuid,status,reason
            FROM merchant.application WHERE id=#{id}::uuid
            """)
    void audit(String id, String reviewer, String request);

    @Insert("""
            INSERT INTO merchant.notification SELECT application,applicant FROM merchant.decision
            WHERE application=#{id}::uuid
            """)
    void notifyOwner(String id);

    @Insert("INSERT INTO merchant.business VALUES (#{business}::uuid,#{name})")
    void open(String business,String name);

    @Insert("""
            INSERT INTO merchant.proprietor(business_id,issuer,domain,subject)
            SELECT #{business}::uuid,issuer,domain,applicant FROM merchant.application WHERE id=#{id}::uuid
            """)
    void link(String id,String business);

    @Insert("""
            INSERT INTO merchant.entitlement SELECT #{business}::uuid,code,application
            FROM merchant.application_category WHERE application=#{id}::uuid
            """)
    int grant(String id,String business);

    record Outcome(String application, int version, String decision, String reason, String decidedAt) {}

    @Select("""
            SELECT d.application::text,d.version,d.decision,d.reason,d.decided_at::text
            FROM merchant.notification n JOIN merchant.decision d USING(application)
            WHERE n.recipient=#{owner}::uuid ORDER BY decided_at DESC,application LIMIT 20 OFFSET #{offset}
            """)
    List<Outcome> inbox(String owner,int offset);
}
