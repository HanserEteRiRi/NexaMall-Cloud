package com.nexamall.merchant;

import com.baomidou.mybatisplus.annotation.*;

@TableName("merchant.category")
public record Category(@TableId(type = IdType.INPUT) String code) {}
