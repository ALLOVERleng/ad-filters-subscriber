package dev.fordes.adfs.format;

import dev.fordes.adfs.config.OutputSpec;
import dev.fordes.adfs.config.RuleCategory;
import dev.fordes.adfs.config.RuleShape;
import dev.fordes.adfs.config.RuleType;
import dev.fordes.adfs.format.adblock.AdblockSyntax;
import dev.fordes.adfs.format.conversion.AdblockDomainConversion;
import dev.fordes.adfs.rule.model.AdblockNetworkRule;
import dev.fordes.adfs.rule.model.AdblockPattern;
import dev.fordes.adfs.rule.model.CosmeticRule;
import dev.fordes.adfs.rule.model.DnsAddressRule;
import dev.fordes.adfs.rule.model.DnsResponse;
import dev.fordes.adfs.rule.model.DomainPattern;
import dev.fordes.adfs.rule.model.DomainRule;
import dev.fordes.adfs.rule.model.ExactDomain;
import dev.fordes.adfs.rule.model.HostMappingRule;
import dev.fordes.adfs.rule.model.OpaqueRule;
import dev.fordes.adfs.rule.model.PartyConstraint;
import dev.fordes.adfs.rule.model.RuleAction;
import dev.fordes.adfs.rule.model.RuleEntry;
import dev.fordes.adfs.rule.model.SafariRule;
import dev.fordes.adfs.rule.model.SuffixDomain;

/**
 * 按输出声明的类别与形状排除规则。
 *
 * <p>{@link RuleCategory#DNS_DOMAIN} 的判定刻意基于“规则类型”而不是“渲染后的文本形态”：
 * hosts / dns / mihomo / sing-box 类输入会解析成 {@link DomainRule}、{@link HostMappingRule}、
 * {@link DnsAddressRule}，而 Adblock 上游的 {@code ||domain^} 是网络规则。二者渲染结果相同，
 * 但前者只对 DNS 级拦截有意义，后者（如 {@code ||doubleclick.net^}）在浏览器里仍然有效，
 * 不能被一并剔除。</p>
 *
 * <p>{@link RuleShape#ELEMENT} / {@link RuleShape#URL} 用于“元素规则与 URL 规则分开成文件”：
 * 元素隐藏、样式注入一类外观规则属于前者，域名/网络/路由规则属于后者。</p>
 */
public final class RuleFilter {

    private RuleFilter() {
    }

    public static boolean isExcluded(OutputSpec spec, RuleEntry entry) {
        if (!acceptsShape(spec.shape(), entry)) {
            return true;
        }
        if (spec.exclude().isEmpty()) {
            return false;
        }
        for (RuleCategory category : spec.exclude()) {
            if (matches(category, entry)) {
                return true;
            }
        }
        return false;
    }

    private static boolean acceptsShape(RuleShape shape, RuleEntry entry) {
        return switch (shape) {
            case ALL -> true;
            case ELEMENT -> isElement(entry);
            case URL -> !isElement(entry);
        };
    }

    /** 是否元素隐藏 / 样式注入一类的外观规则。 */
    static boolean isElement(RuleEntry entry) {
        return switch (entry) {
            case SafariRule safari -> isElement(safari.rule());
            case CosmeticRule _ -> true;
            case OpaqueRule opaque -> opaque.type() == RuleType.ADBLOCK
                    && AdblockSyntax.cosmeticOperator(opaque.payload()) != null;
            default -> false;
        };
    }

    private static boolean matches(RuleCategory category, RuleEntry entry) {
        return switch (category) {
            case DNS_DOMAIN -> isDnsDomain(entry);
            case PURE_DOMAIN -> isPureDomain(entry);
        };
    }

    /** 是否来自 DNS 类输入的域名阻断规则。 */
    static boolean isDnsDomain(RuleEntry entry) {
        return switch (entry) {
            case SafariRule safari -> isDnsDomain(safari.rule());
            case DomainRule(_, RuleAction action) -> action == RuleAction.BLOCK;
            case HostMappingRule _ -> true;
            case DnsAddressRule rule -> rule.response() != DnsResponse.IGNORE;
            default -> false;
        };
    }

    /**
     * 是否纯域名规则：渲染后只是 {@code ||domain^} / {@code @@||domain^}，可由 DNS 层完整表达。
     *
     * <p>判定要求“规则主体是域名 + 没有任何会改变语义的请求级条件”：路径/正则/关键词主体不算，
     * 带 {@code $third-party}、{@code $domain=}、资源类型、{@code $important}、任何修饰符或
     * {@code match-case} 的也不计。裸域名（{@code ad.qq.com}）只有能被收紧为域锚（
     * {@link AdblockDomainConversion#bareDomain}）时才算纯域名。</p>
     */
    static boolean isPureDomain(RuleEntry entry) {
        return switch (entry) {
            case SafariRule safari -> isPureDomain(safari.rule());
            case DomainRule(DomainPattern pattern, _) -> pattern instanceof ExactDomain || pattern instanceof SuffixDomain;
            case HostMappingRule _ -> true;
            case DnsAddressRule rule -> rule.response() != DnsResponse.IGNORE;
            case AdblockNetworkRule rule -> isPureDomainNetwork(rule);
            default -> false;
        };
    }

    private static boolean isPureDomainNetwork(AdblockNetworkRule rule) {
        if (!rule.includedResourceTypes().isEmpty() || !rule.excludedResourceTypes().isEmpty()
                || !rule.domainConstraints().isEmpty() || rule.partyConstraint() != PartyConstraint.ANY
                || rule.matchCase() || rule.important() || !rule.modifiers().isEmpty()) {
            return false;
        }
        return rule.pattern().kind() == AdblockPattern.Kind.DOMAIN_ANCHOR
                || AdblockDomainConversion.bareDomain(rule).isPresent();
    }
}
