package com.nexamall.identity;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface Challenges {
    @Select("""
            SELECT EXISTS(SELECT FROM identity.challenge WHERE account_id=#{account}::uuid AND purpose=#{purpose}
                AND issued_at > clock_timestamp()-#{seconds}*interval '1 second')
            """)
    boolean limited(String account, String purpose, int seconds);

    @Update("""
            UPDATE identity.challenge SET state='REPLACED'
            WHERE account_id=#{account}::uuid AND purpose=#{purpose} AND state='ISSUED'
            """)
    int replace(String account, String purpose);

    @Insert("""
            INSERT INTO identity.challenge(id,account_id,domain,purpose,digest,expires_at)
            VALUES (#{id}::uuid,#{account}::uuid,#{domain},#{purpose},#{digest},
                    statement_timestamp()+#{seconds}*interval '1 second')
            """)
    void issue(String id, String account, String domain, String purpose, byte[] digest, int seconds);

    @Update("UPDATE identity.challenge SET state='FAILED' WHERE id=#{id}::uuid AND state='ISSUED'")
    int fail(String id);

    @Update("UPDATE identity.login_code SET consumed=true WHERE id=#{id}::uuid")
    int failLogin(String id);

    // Serialize register, resend and consume on the account row, then recheck the challenge.
    @Select("""
            SELECT a.id::text FROM identity.account a JOIN identity.challenge c ON a.id=c.account_id
            WHERE c.id=#{id}::uuid AND c.domain=#{domain} AND c.purpose=#{purpose} AND c.state='ISSUED'
                AND a.status=#{status} FOR UPDATE OF a
            """)
    String lockOwner(String id, String domain, String purpose, String status);

    @Select(value = """
            WITH checked AS (
                SELECT id,clock_timestamp() AS checked_at FROM identity.challenge
                WHERE id=#{id}::uuid AND account_id=#{account}::uuid AND domain=#{domain}
                    AND purpose=#{purpose} AND state='ISSUED' FOR UPDATE
            )
            UPDATE identity.challenge c SET
                state=CASE WHEN c.expires_at<=v.checked_at THEN 'EXPIRED'
                           WHEN digest=#{digest} THEN 'USED'
                           WHEN attempts>=4 THEN 'EXHAUSTED' ELSE 'ISSUED' END,
                attempts=attempts+CASE WHEN c.expires_at>v.checked_at AND digest<>#{digest} THEN 1 ELSE 0 END,
                consumed_at=CASE WHEN c.expires_at>v.checked_at AND digest=#{digest} THEN v.checked_at END
            FROM checked v WHERE c.id=v.id RETURNING c.state
            """, affectData = true)
    String redeem(String id, String account, String domain, String purpose, byte[] digest);
}
