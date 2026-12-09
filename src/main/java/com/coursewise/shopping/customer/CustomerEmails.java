package com.coursewise.shopping.customer;

import java.util.Locale;

/** 注册与协议下单采用同一种邮箱规范化，避免大小写产生重复客户。 */
public final class CustomerEmails {
    private CustomerEmails() {}

    public static String normalize(String value) {
        if (value == null || value.isBlank()) return null;
        String email = value.trim().toLowerCase(Locale.ROOT);
        if (email.length() > 254 || !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) {
            throw new IllegalArgumentException("请输入有效邮箱（最多 254 个字符）");
        }
        return email;
    }
}
