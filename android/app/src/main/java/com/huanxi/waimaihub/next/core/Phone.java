package com.huanxi.waimaihub.next.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 电话 / 尾号的唯一口径。
 *
 * 三平台给电话的写法完全不一样，但商家真正要看的是**同一个东西：手机尾号 4 位**：
 *
 *   美团 pcPhoneVOS[]： 「隐私号码 13800138000 转 7868」「顾客电话 手机尾号1230」
 *   淘宝闪购：          「151****3569」
 *   京东秒送：          「13800138001,5394/1******8574」
 *
 * 以前各页面自己拆（取最后一个下划线后面、或取最后 4 位），结果：
 *   · 美团显示 7868（那是**虚拟号分机号**，不是顾客手机尾号）
 *   · 京东显示 8574（那是第二个脱敏号码的尾巴）
 * 同一个人，订单页和消息页上的尾号对不上，客服没法确认顾客。
 *
 * 现在的规则（2026-12-09 真机数据核对）：
 *   ① 文案里写了「手机尾号1230」→ 直接取这 4 位（平台已经把真尾号算好了）；
 *   ② 否则取**第一段 7 位以上的号码**的末 4 位（真手机号排在最前）；
 *   ③ 都没有（整串都被脱敏，如 151****3569）→ 取全部数字的末 4 位。
 */
public final class Phone {

    private static final Pattern LONG = Pattern.compile("\\d{7,}");

    private Phone() {}

    /** 取手机尾号 4 位；取不到返回空串。 */
    public static String tail(String phone) {
        if (phone == null) return "";
        String s = phone.trim();
        if (s.isEmpty()) return "";

        int k = s.indexOf("手机尾号");
        if (k >= 0) {
            String d = s.substring(k + 4).replaceAll("[^0-9]", "");
            if (d.length() >= 4) return d.substring(d.length() - 4);
        }
        Matcher m = LONG.matcher(s);
        if (m.find()) {
            String d = m.group();
            return d.substring(d.length() - 4);
        }
        String d = s.replaceAll("[^0-9]", "");
        if (d.isEmpty()) return "";
        return d.length() > 4 ? d.substring(d.length() - 4) : d;
    }
}
