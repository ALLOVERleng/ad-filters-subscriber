package dev.fordes.adfs.format;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.fordes.adfs.config.ContainerFormat;
import dev.fordes.adfs.config.OutputSpec;
import dev.fordes.adfs.config.RuleCategory;
import dev.fordes.adfs.config.RuleDialect;
import dev.fordes.adfs.config.RuleShape;
import dev.fordes.adfs.config.RuleType;
import dev.fordes.adfs.rule.model.AdblockModifier;
import dev.fordes.adfs.rule.model.AdblockNetworkRule;
import dev.fordes.adfs.rule.model.AdblockPattern;
import dev.fordes.adfs.rule.model.CosmeticOperator;
import dev.fordes.adfs.rule.model.CosmeticRule;
import dev.fordes.adfs.rule.model.DnsAddressRule;
import dev.fordes.adfs.rule.model.DnsResponse;
import dev.fordes.adfs.rule.model.DomainConstraint;
import dev.fordes.adfs.rule.model.DomainName;
import dev.fordes.adfs.rule.model.DomainRule;
import dev.fordes.adfs.rule.model.HostMappingRule;
import dev.fordes.adfs.rule.model.IpAddress;
import dev.fordes.adfs.rule.model.IpFamily;
import dev.fordes.adfs.rule.model.PartyConstraint;
import dev.fordes.adfs.rule.model.RuleAction;
import dev.fordes.adfs.rule.model.SuffixDomain;

final class RuleFilterTest {

    private static final OutputSpec EXCLUDING = new OutputSpec(
            Path.of("browser.txt"), RuleType.ADBLOCK, RuleDialect.ADGUARD, ContainerFormat.TEXT, "",
            Set.of(RuleCategory.DNS_DOMAIN));

    private static final OutputSpec KEEPING = new OutputSpec(
            Path.of("all.txt"), RuleType.ADBLOCK, RuleDialect.ADGUARD, ContainerFormat.TEXT, "");

    private static final OutputSpec ELEMENT_ONLY = new OutputSpec(
            Path.of("element.txt"), RuleType.ADBLOCK, RuleDialect.ADGUARD, ContainerFormat.TEXT, "",
            Set.of(), RuleShape.ELEMENT);

    private static final OutputSpec URL_ONLY = new OutputSpec(
            Path.of("url.txt"), RuleType.ADBLOCK, RuleDialect.ADGUARD, ContainerFormat.TEXT, "",
            Set.of(), RuleShape.URL);

    private static final OutputSpec SUPPLEMENT = new OutputSpec(
            Path.of("supplement.txt"), RuleType.ADBLOCK, RuleDialect.ADGUARD, ContainerFormat.TEXT, "",
            Set.of(RuleCategory.DNS_DOMAIN, RuleCategory.PURE_DOMAIN), RuleShape.URL);

    @Test
    void separatesElementRulesFromUrlRules() {
        CosmeticRule cosmetic = new CosmeticRule(List.of(), false, CosmeticOperator.ELEMENT_HIDE, ".ad",
                RuleDialect.ADGUARD);

        assertFalse(RuleFilter.isExcluded(ELEMENT_ONLY, cosmetic));
        assertTrue(RuleFilter.isExcluded(URL_ONLY, cosmetic));
        assertTrue(RuleFilter.isExcluded(ELEMENT_ONLY, domainRule(RuleAction.BLOCK)));
        assertFalse(RuleFilter.isExcluded(URL_ONLY, domainRule(RuleAction.BLOCK)));
    }

    @Test
    void excludesDomainBlocksProducedByDnsInputs() {
        assertTrue(RuleFilter.isExcluded(EXCLUDING, domainRule(RuleAction.BLOCK)));
        assertTrue(RuleFilter.isExcluded(EXCLUDING, new HostMappingRule(
                IpAddress.parse("0.0.0.0"), new DomainName("blocked.example"))));
        assertTrue(RuleFilter.isExcluded(EXCLUDING, new DnsAddressRule(RuleType.SMARTDNS,
                new SuffixDomain(new DomainName("blocked.example")), DnsResponse.SOA,
                Set.of(IpFamily.IPV4), List.of())));
    }

    @Test
    void keepsRulesThatStillMakeSenseInBrowsers() {
        assertFalse(RuleFilter.isExcluded(EXCLUDING, domainRule(RuleAction.ALLOW)));
        assertFalse(RuleFilter.isExcluded(EXCLUDING, new AdblockNetworkRule(
                new AdblockPattern(AdblockPattern.Kind.DOMAIN_ANCHOR, "doubleclick.net"), RuleAction.BLOCK,
                Set.of(), Set.of(), List.of(), PartyConstraint.ANY, false, false, List.of(), RuleDialect.CORE)));
        assertFalse(RuleFilter.isExcluded(EXCLUDING, new DnsAddressRule(RuleType.SMARTDNS,
                new SuffixDomain(new DomainName("ignored.example")), DnsResponse.IGNORE,
                Set.of(IpFamily.IPV4), List.of())));
    }

    @Test
    void keepsEverythingWhenNoCategoryIsExcluded() {
        assertFalse(RuleFilter.isExcluded(KEEPING, domainRule(RuleAction.BLOCK)));
        assertFalse(RuleFilter.isExcluded(KEEPING, new HostMappingRule(
                IpAddress.parse("0.0.0.0"), new DomainName("blocked.example"))));
    }

    @Test
    void excludesPureDomainRulesFromSupplement() {
        AdblockNetworkRule block = network(AdblockPattern.Kind.DOMAIN_ANCHOR, "ads.example", RuleAction.BLOCK);
        AdblockNetworkRule allow = network(AdblockPattern.Kind.DOMAIN_ANCHOR, "safe.example", RuleAction.ALLOW);
        AdblockNetworkRule bare = network(AdblockPattern.Kind.URL, "tracker.example", RuleAction.BLOCK);

        assertTrue(RuleFilter.isExcluded(SUPPLEMENT, block));
        assertTrue(RuleFilter.isExcluded(SUPPLEMENT, allow));
        assertTrue(RuleFilter.isExcluded(SUPPLEMENT, bare));
        assertTrue(RuleFilter.isExcluded(SUPPLEMENT, domainRule(RuleAction.BLOCK)));
        assertTrue(RuleFilter.isExcluded(SUPPLEMENT, domainRule(RuleAction.ALLOW)));
    }

    @Test
    void keepsUrlRulesThatDnsCannotExpress() {
        AdblockNetworkRule path = network(AdblockPattern.Kind.URL, "site.example/ads/*", RuleAction.BLOCK);
        AdblockNetworkRule regex = network(AdblockPattern.Kind.REGEX, "ads[0-9]+", RuleAction.BLOCK);
        AdblockNetworkRule thirdParty = new AdblockNetworkRule(
                new AdblockPattern(AdblockPattern.Kind.DOMAIN_ANCHOR, "ads.example"), RuleAction.BLOCK,
                Set.of(), Set.of(), List.of(), PartyConstraint.THIRD_PARTY, false, false, List.of(),
                RuleDialect.ADGUARD);
        AdblockNetworkRule scoped = new AdblockNetworkRule(
                new AdblockPattern(AdblockPattern.Kind.DOMAIN_ANCHOR, "api.example"), RuleAction.ALLOW,
                Set.of(), Set.of(), List.of(new DomainConstraint(new DomainName("news.example"), false)),
                PartyConstraint.ANY, false, false, List.of(), RuleDialect.ADGUARD);
        AdblockNetworkRule important = new AdblockNetworkRule(
                new AdblockPattern(AdblockPattern.Kind.DOMAIN_ANCHOR, "ads.example"), RuleAction.BLOCK,
                Set.of(), Set.of(), List.of(), PartyConstraint.ANY, false, true, List.of(),
                RuleDialect.ADGUARD);
        AdblockNetworkRule redirect = new AdblockNetworkRule(
                new AdblockPattern(AdblockPattern.Kind.DOMAIN_ANCHOR, "ads.example"), RuleAction.BLOCK,
                Set.of(), Set.of(), List.of(), PartyConstraint.ANY, false, false,
                List.of(new AdblockModifier(AdblockModifier.Type.REMOVEPARAM, "")), RuleDialect.ADGUARD);

        assertFalse(RuleFilter.isExcluded(SUPPLEMENT, path));
        assertFalse(RuleFilter.isExcluded(SUPPLEMENT, regex));
        assertFalse(RuleFilter.isExcluded(SUPPLEMENT, thirdParty));
        assertFalse(RuleFilter.isExcluded(SUPPLEMENT, scoped));
        assertFalse(RuleFilter.isExcluded(SUPPLEMENT, important));
        assertFalse(RuleFilter.isExcluded(SUPPLEMENT, redirect));
    }

    private static AdblockNetworkRule network(AdblockPattern.Kind kind, String value, RuleAction action) {
        return new AdblockNetworkRule(new AdblockPattern(kind, value), action,
                Set.of(), Set.of(), List.of(), PartyConstraint.ANY, false, false, List.of(), RuleDialect.ADGUARD);
    }

    private static DomainRule domainRule(RuleAction action) {
        return new DomainRule(new SuffixDomain(new DomainName("ads.example")), action);
    }
}
