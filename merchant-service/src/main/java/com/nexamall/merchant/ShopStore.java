package com.nexamall.merchant;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
interface ShopStore {
    record Owner(String business, String legalName) {}
    record Shop(String id,String name,String business,String relationship,String capabilities) {
        java.util.Map<String,Object> view() {
            return java.util.Map.of("id",id,"name",name,"business",business,"relationship",relationship,
                    "actions",List.of(capabilities.split(",")));
        }
    }

    @Select("""
            SELECT b.id::text,b.legal_name FROM merchant.proprietor p
            JOIN merchant.business b ON b.id=p.business_id
            WHERE p.subject=#{owner}::uuid AND p.domain='MERCHANT' AND p.issuer='http://127.0.0.1:9081'
            """)
    Owner owner(String owner);

    @Select("SELECT code FROM merchant.entitlement WHERE business_id=#{business}::uuid ORDER BY code")
    List<String> authorized(String business);

    @Insert("INSERT INTO merchant.shop(id,business_id,name) VALUES (#{id}::uuid,#{business}::uuid,#{name})")
    void open(String id,String business,String name);

    @Insert("INSERT INTO merchant.shop_category(shop_id,business_id,code) VALUES(#{id}::uuid,#{business}::uuid,#{code})")
    void assign(String id,String business,String code);

    String SHOPS = """
            SELECT s.id::text,s.name,s.business_id::text,
                CASE WHEN p.subject IS NOT NULL THEN 'OWNER' ELSE 'STAFF' END AS relationship,
                CASE WHEN p.subject IS NOT NULL THEN 'VIEW,PAUSE,RESUME,INVITE,CLOSE' ELSE allowed.actions END AS capabilities
            FROM merchant.shop s
            LEFT JOIN merchant.proprietor p ON p.business_id=s.business_id AND p.subject=#{owner}::uuid
            LEFT JOIN LATERAL (
                SELECT string_agg(DISTINCT action,',' ORDER BY action) AS actions
                FROM merchant.active_action a WHERE a.subject=#{owner}::uuid AND a.shop_id=s.id
            ) allowed ON true
            WHERE (p.subject IS NOT NULL OR allowed.actions IS NOT NULL)
            """;

    @Select(SHOPS + "ORDER BY s.created_at DESC, s.id LIMIT 20 OFFSET #{offset}")
    List<Shop> page(String owner, int offset);

    @Select(SHOPS + "AND s.id=#{id}::uuid")
    Shop detail(String owner,String id);

    @Select("SELECT code FROM merchant.shop_category WHERE shop_id=#{id}::uuid ORDER BY code")
    List<String> categories(String id);
}
