package com.nexamall.merchant;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
interface ReviewStore {
    record Business(String business, String legalName, String applicant, String application, int version) {}
    record Shop(String id, String name, String business, int version, String restrictionReason) {}

    String APPROVED = """
            FROM merchant.business b JOIN merchant.proprietor p ON p.business_id=b.id
            JOIN merchant.application a ON a.applicant=p.subject AND a.issuer=p.issuer AND a.domain=p.domain
                AND a.purpose='ONBOARD' AND a.status='APPROVED'
            """;

    @Select("SELECT b.id::text AS business,b.legal_name,p.subject::text AS applicant,a.id::text AS application,a.version " + APPROVED + "ORDER BY b.id LIMIT 20 OFFSET #{offset}")
    List<Business> businesses(int offset);

    @Select("""
            SELECT s.id::text,s.name,s.business_id::text,s.version,
                COALESCE((SELECT reason FROM merchant.shop_audit
                          WHERE shop_id=s.id AND domain='PLATFORM' AND s.restriction<>'NONE'
                            AND action='FREEZE_'||s.restriction
                          ORDER BY version DESC LIMIT 1),'') AS restriction_reason
            """ + APPROVED + """
            JOIN merchant.shop s ON s.business_id=b.id
            WHERE b.id=#{business}::uuid ORDER BY s.created_at DESC,s.id LIMIT 20 OFFSET #{offset}
            """)
    List<Shop> shops(String business, int offset);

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
