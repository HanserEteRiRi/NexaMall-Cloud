package com.nexamall.identity;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface IdentityStore {
    @Select("""
            SELECT current_user='identity_app' AND current_database()='identity'
                AND has_table_privilege(current_user, 'identity.audit', 'INSERT')
            """)
    boolean ready();

    record Account(String id, String status, String email) {
        @Override
        public String toString() {
            return "[account]";
        }
    }

    @Insert("""
            INSERT INTO identity.account(id,domain,delivery_email,status)
            VALUES (gen_random_uuid(),#{domain},#{email},'PENDING')
            ON CONFLICT (domain,email_key) DO NOTHING
            """)
    int create(String domain, String email);

    @Select("""
            SELECT id::text,status,delivery_email FROM identity.account
            WHERE domain=#{domain} AND email_key=#{key} FOR UPDATE
            """)
    Account lock(String domain, String key);

    @Insert("""
            INSERT INTO identity.audit(id,request_id,domain,account_id,event)
            VALUES (gen_random_uuid(),#{request}::uuid,#{domain},#{account}::uuid,#{event})
            """)
    void audit(String request, String domain, String account, String event);

    @Update("""
            UPDATE identity.account SET password_hash=#{encoded}, credential_version=credential_version+1,
                status='ACTIVE', verified_at=COALESCE(verified_at,clock_timestamp())
            WHERE id=#{id}::uuid AND domain=#{domain} AND status=#{expected} AND (domain<>'PLATFORM' OR (status='ACTIVE' AND totp IS NOT NULL))
            """)
    int change(String id, String domain, String expected, String encoded);
}
