package com.nexamall.identity;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
interface IdentityStore {
    @Select("""
            SELECT current_user='identity_app' AND current_database()='identity'
                AND has_table_privilege(current_user, 'identity.audit', 'INSERT')
            """)
    boolean ready();
}
