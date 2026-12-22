package dev.fordes.adfs.config;

import java.util.Locale;
import java.util.Optional;

/**
 * 输出侧可排除的规则类别。
 *
 * <p>用于把“只对 DNS 拦截有意义”的规则从浏览器列表中剔除：hosts / dns / mihomo / sing-box 等
 * DNS 类输入解析出的域名阻断规则，在浏览器里既无法覆盖全部子域，又会把产物撑到超出 CDN 的
 * 文件大小限制。</p>
 */
public enum RuleCategory {

    /** DNS 类输入解析出的域名阻断规则（{@code ||domain^}、{@code 0.0.0.0 domain} 等）。 */
    DNS_DOMAIN("dns-domain"),

    /**
     * 纯域名规则：匹配主体只有域名、没有任何 URL 路径、资源类型、站点作用域、第三方约束或修饰符，
     * 渲染后就是 {@code ||domain^} / {@code @@||domain^}（含裸域名收紧为域锚的形态）。
     *
     * <p>这类规则可由 DNS 层完整表达，与 {@code dns.txt} 重复；用于生成“DNS 补充订阅”时剔除，
     * 只保留带路径、修饰符、资源类型或站点作用域的 URL 规则。</p>
     */
    PURE_DOMAIN("pure-domain");

    private final String value;

    RuleCategory(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static Optional<RuleCategory> find(String value) {
        String normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        for (RuleCategory category : values()) {
            if (category.value.equals(normalized)) {
                return Optional.of(category);
            }
        }
        return Optional.empty();
    }
}
