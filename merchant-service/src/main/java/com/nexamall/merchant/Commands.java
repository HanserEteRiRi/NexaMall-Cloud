package com.nexamall.merchant;

import org.apache.ibatis.annotations.*;

@Mapper
interface Commands {
    @Select("SELECT EXISTS(SELECT FROM merchant.reviewer WHERE subject=#{subject}::uuid)")
    boolean reviewer(String subject);

    // Serialize one subject's writes across replicas, even before an application exists.
    @Select("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(#{actor}, 0))")
    int lock(String actor);

    record Stored(boolean matches, String reply) {}

    @Select("""
            SELECT fingerprint=#{fingerprint} AS matches,reply FROM merchant.command
             WHERE domain=#{domain} AND subject=#{subject}::uuid
               AND operation=#{operation} AND command_key=#{key}
            """)
    Stored find(String domain, String subject, String operation, String key, byte[] fingerprint);

    @Insert("""
            INSERT INTO merchant.command VALUES
              (#{domain},#{subject}::uuid,#{operation},#{key},#{fingerprint},#{reply})
            """)
    void remember(String domain, String subject, String operation, String key, byte[] fingerprint, String reply);

    @Select("SELECT count(*) FROM merchant.material WHERE owner_id=#{owner}::uuid")
    int materials(String owner);

    @Insert("INSERT INTO merchant.material(id,owner_id,content) VALUES(#{id}::uuid,#{owner}::uuid,#{content})")
    void upload(String id, String owner, byte[] content);
}
