package com.nexamall.merchant;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
interface ApplicationStore {
    @Select("SELECT EXISTS(SELECT FROM merchant.application WHERE applicant=#{subject}::uuid AND status='PENDING')")
    boolean pending(String subject);

    @Select("SELECT COALESCE(max(version),0)+1 FROM merchant.application WHERE applicant=#{subject}::uuid")
    int next(String subject);

    @Insert("""
            INSERT INTO merchant.application(id, applicant, version, purpose, legal_name, contact)
            VALUES(#{id}::uuid,#{owner}::uuid,#{version},#{purpose},#{legal},#{contact})
            """)
    void submit(String id, String owner, int version, String purpose, String legal, String contact);

    @Insert("INSERT INTO merchant.application_category VALUES (#{id}::uuid, #{code})")
    void category(String id,String code);

    @Insert("INSERT INTO merchant.application_material VALUES (#{id}::uuid, #{owner}::uuid, #{proof}::uuid)")
    void attach(String id,String owner,String proof);

    @Select("""
            SELECT convert_from(content,'UTF8') FROM merchant.material m WHERE m.id=#{id}::uuid AND
              ((NOT #{reviewer} AND m.owner_id=#{owner}::uuid) OR (#{reviewer} AND EXISTS
                 (SELECT FROM merchant.application_material a WHERE a.material=m.id)))
            """)
    String material(String id,String owner,boolean reviewer);

    record Submission(String id, int version, String purpose, String legalName, String contact,
                      String status, String reason, String submittedAt, String applicant) {}

    String FIELDS = """
            SELECT id::text, version, purpose, legal_name, contact, status, reason, submitted_at::text, applicant::text
            FROM merchant.application
            """;

    @Select(FIELDS + "WHERE id=#{id}::uuid AND (#{reviewer} OR applicant=#{owner}::uuid)")
    Submission detail(String id, String owner, boolean reviewer);

    @Select(FIELDS + """
            WHERE (#{reviewer} AND status='PENDING') OR (NOT #{reviewer} AND applicant=#{owner}::uuid)
            ORDER BY submitted_at DESC, id LIMIT 20 OFFSET #{offset}
            """)
    List<Submission> page(String owner, boolean reviewer, int offset);

    @Select(FIELDS + """
            WHERE applicant=(SELECT applicant FROM merchant.application WHERE id=#{id}::uuid)
            ORDER BY version DESC LIMIT 20 OFFSET #{offset}
            """)
    List<Submission> history(String id, int offset);

    @Select("SELECT code FROM merchant.application_category WHERE application=#{id}::uuid ORDER BY code")
    List<String> categories(String id);

    @Select("SELECT material::text FROM merchant.application_material WHERE application=#{id}::uuid ORDER BY material")
    List<String> proofs(String id);
}
