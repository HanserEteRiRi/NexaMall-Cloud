package com.nexamall.merchant;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
interface StaffDirectory {
    record Membership(String id, String business, int generation) {}
    record Member(String id, String subject, int generation) {}

    @Select("""
            SELECT id::text,business_id::text,generation FROM merchant.employment
            WHERE subject=#{subject}::uuid AND ended_at IS NULL ORDER BY id LIMIT 20 OFFSET #{offset}
            """)
    List<Membership> mine(String subject,int offset);

    @Select("""
            SELECT id::text,subject::text,generation FROM merchant.employment
            WHERE business_id=#{business}::uuid AND ended_at IS NULL ORDER BY id LIMIT 20 OFFSET #{offset}
            """)
    List<Member> staff(String business,int offset);
}
