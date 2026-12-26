package com.nexamall.merchant;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
interface ShopStore {
    record Owner(String business, String legalName) {}
    record Shop(String id, String name) {}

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
            SELECT s.id::text,s.name FROM merchant.shop s
            WHERE (EXISTS (SELECT FROM merchant.proprietor p WHERE p.business_id=s.business_id
                           AND p.subject=#{owner}::uuid)
                OR EXISTS (SELECT FROM merchant.active_action a WHERE a.shop_id=s.id
                           AND a.subject=#{owner}::uuid AND a.action='VIEW'))
            """;

    @Select(SHOPS + "ORDER BY s.created_at DESC, s.id LIMIT 20 OFFSET #{offset}")
    List<Shop> page(String owner, int offset);

    @Select(SHOPS + "AND s.id=#{id}::uuid")
    Shop detail(String owner,String id);

    @Select("SELECT code FROM merchant.shop_category WHERE shop_id=#{id}::uuid ORDER BY code")
    List<String> categories(String id);
}
