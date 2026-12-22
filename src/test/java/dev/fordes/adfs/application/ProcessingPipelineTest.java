package dev.fordes.adfs.application;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.fordes.adfs.config.ContainerFormat;
import dev.fordes.adfs.config.EffectiveConfig.ConversionConfig;
import dev.fordes.adfs.config.EffectiveConfig.RuleConfig;
import dev.fordes.adfs.config.EffectiveConfig;
import dev.fordes.adfs.config.InputSpec.LocalSource;
import dev.fordes.adfs.config.InputSpec;
import dev.fordes.adfs.config.OutputSpec;
import dev.fordes.adfs.config.RuleCategory;
import dev.fordes.adfs.config.RuleDialect;
import dev.fordes.adfs.config.RuleShape;
import dev.fordes.adfs.config.RuleType;
import dev.fordes.adfs.error.InputException;
import dev.fordes.adfs.format.FormatRegistry;
import dev.fordes.adfs.publish.OutputPublisher;
import dev.fordes.adfs.publish.StagingWorkspace;
import dev.fordes.adfs.source.LocalSourceReader;
import dev.fordes.adfs.testing.TestConfigs;
import dev.fordes.adfs.validation.dns.DnsValidator;

final class ProcessingPipelineTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void publishesDeterministicMultiFormatOutputAndAppliesBadfilter() throws IOException {
        Path input = temporaryDirectory.resolve("rules.txt");
        Files.writeString(input, """
                ||ads.example^
                ||disabled.example^$script
                ||disabled.example^$script,badfilter
                example.com##.advert
                ||opaque.example^$redirect=noopjs
                """, StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("output");
        List<OutputSpec> outputs = List.of(
                new OutputSpec(Path.of("adguard.txt"), RuleType.ADBLOCK, RuleDialect.ADGUARD, ContainerFormat.TEXT, ""),
                new OutputSpec(Path.of("hosts"), RuleType.HOSTS, RuleDialect.NONE, ContainerFormat.TEXT, ""),
                new OutputSpec(Path.of("mihomo.yaml"), RuleType.MIHOMO, RuleDialect.CLASSICAL, ContainerFormat.YAML, ""),
                new OutputSpec(Path.of("sing-box.json"), RuleType.SING_BOX, RuleDialect.NONE, ContainerFormat.JSON, ""),
                new OutputSpec(Path.of("smartdns.conf"), RuleType.SMARTDNS, RuleDialect.NONE, ContainerFormat.TEXT, ""));
        EffectiveConfig base = TestConfigs.create(
                input, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir, outputs, false);
        EffectiveConfig config = new EffectiveConfig(
                base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                new ConversionConfig(true, true), base.dns(), base.inputs(), base.outputs());
        ProcessingPipeline pipeline = pipeline();

        ProcessingResult first = pipeline.process(config);
        Map<Path, byte[]> firstOutput = readOutput(outputDir);
        Files.writeString(outputDir.resolve("stale.txt"), "stale", StandardCharsets.UTF_8);
        ProcessingResult second = pipeline.process(config);
        Map<Path, byte[]> secondOutput = readOutput(outputDir);

        assertEquals(5, firstOutput.size());
        assertEquals(firstOutput.size(), secondOutput.size());
        assertTrue(secondOutput.keySet().containsAll(firstOutput.keySet()));
        firstOutput.forEach((path, bytes) -> assertArrayEquals(bytes, secondOutput.get(path), path.toString()));
        // 发布采用整目录原子替换: 目录内未声明的旧文件不会保留。
        assertFalse(Files.exists(outputDir.resolve("stale.txt")));
        assertTrue(Files.readString(outputDir.resolve("adguard.txt")).contains("||ads.example^"));
        assertTrue(Files.readString(outputDir.resolve("adguard.txt")).contains("||opaque.example^$redirect=noopjs"));
        assertFalse(Files.readString(outputDir.resolve("adguard.txt")).contains("disabled.example"));
        assertEquals(5, first.semanticRules() + first.opaqueRules());
        assertEquals(3, first.uniqueRules());
        assertEquals(first.uniqueRules(), second.uniqueRules());
    }

    @Test
    void rendersAsteriskWildcardForSuffixAndBareDomainForExactHost() throws IOException {
        Path input = temporaryDirectory.resolve("wildcard.dns");
        Files.writeString(input, "||suffix.example^\nexact.example\n", StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("wildcard-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.DNS, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("wildcard.txt", RuleType.WILDCARD, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                new ConversionConfig(true, true), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        // 后缀域名写成 *.domain (只覆盖子域), 精确主机写成裸域名行 (只覆盖根域)。
        assertEquals("*.suffix.example\nexact.example\n",
                Files.readString(outputDir.resolve("wildcard.txt")));
    }

    @Test
    void rendersQuantumultXDiversionRulesWithRejectPolicy() throws IOException {
        Path input = temporaryDirectory.resolve("quantumultx.list");
        Files.writeString(input, """
                DOMAIN-KEYWORD,adserver
                IP-CIDR,10.0.0.0/8
                DOMAIN-SUFFIX,suffix.example
                DOMAIN,exact.example
                """, StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("quantumultx-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.MIHOMO, RuleDialect.CLASSICAL, outputDir,
                List.of(TestConfigs.textOutput("quantumult-x.conf", RuleType.QUANTUMULT_X, RuleDialect.NONE)), false);

        pipeline().process(base);

        // 分流规则按 `类型, 匹配值, reject` 逐行写出, 关键词与网段分别对应 host-keyword / ip-cidr。
        assertEquals("""
                host-keyword, adserver, reject
                ip-cidr, 10.0.0.0/8, reject
                host-suffix, suffix.example, reject
                host, exact.example, reject
                """, Files.readString(outputDir.resolve("quantumult-x.conf")));
    }

    @Test
    void fallsBackToSecondaryLocationWhenPrimaryUnavailable() throws IOException {
        Path primary = temporaryDirectory.resolve("missing-input.txt");
        Path backup = temporaryDirectory.resolve("backup-input.txt");
        Files.writeString(backup, "||backup.example^\n", StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("fallback-output");

        EffectiveConfig base = TestConfigs.create(primary, RuleType.DNS, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("dns.txt", RuleType.DNS, RuleDialect.ADGUARD)), false);
        InputSpec input = new InputSpec("fallback-input", new LocalSource(primary), RuleType.DNS,
                RuleDialect.ADGUARD, List.of(), false, List.of(new LocalSource(backup)));
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(),
                base.rules(), base.conversion(), base.dns(), List.of(input), base.outputs());

        pipeline().process(config);

        // 主地址读取失败后改读备用地址, 产物按备用源的内容生成。
        assertEquals("||backup.example^\n", Files.readString(outputDir.resolve("dns.txt")));
    }

    @Test
    void reportsEveryCandidateWhenAllLocationsFail() throws IOException {
        Path primary = temporaryDirectory.resolve("missing-primary.txt");
        Path backup = temporaryDirectory.resolve("missing-backup.txt");
        Path outputDir = temporaryDirectory.resolve("fallback-failure");
        EffectiveConfig base = TestConfigs.create(primary, RuleType.DNS, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("dns.txt", RuleType.DNS, RuleDialect.ADGUARD)), false);
        InputSpec input = new InputSpec("fallback-input", new LocalSource(primary), RuleType.DNS,
                RuleDialect.ADGUARD, List.of(), false, List.of(new LocalSource(backup)));
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(),
                base.rules(), base.conversion(), base.dns(), List.of(input), base.outputs());

        InputException failure = assertThrows(InputException.class, () -> pipeline().process(config));

        // 两个地址都试过才失败, 错误信息里带上总次数。
        assertTrue(failure.getMessage().contains("2 个地址均不可用"));
        assertTrue(failure.getMessage().contains("missing-backup.txt"));
    }

    @Test
    void anchorsBareDomainRulesToAvoidSubstringFalsePositives() throws IOException {
        Path input = temporaryDirectory.resolve("bare-adblock.txt");
        Files.writeString(input, """
                ad.qq.com
                ads
                ad.qanda.ai/*?ads=1
                ||keep.example^
                @@weread.qq.com
                """, StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("bare-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("easylist.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD),
                        TestConfigs.textOutput("dns.txt", RuleType.DNS, RuleDialect.ADGUARD),
                        TestConfigs.textOutput("wildcard.txt", RuleType.WILDCARD, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                new ConversionConfig(true, true), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        List<String> lines = Files.readAllLines(outputDir.resolve("easylist.txt"));
        // 裸域名按 URL 子串匹配会把 weread.qq.com 一起拦掉, 必须收紧成域锚。
        assertTrue(lines.contains("||ad.qq.com^"));
        assertFalse(lines.contains("ad.qq.com"));
        assertTrue(lines.contains("||keep.example^"));
        // 放行规则同样收紧, 避免 @@ad.qq.com 这种过宽放行。
        assertTrue(lines.contains("@@||weread.qq.com^"));
        // 单标签与带路径的值不是域名, 锚定会让规则彻底失效, 保持原样。
        assertTrue(lines.contains("ads"));
        assertTrue(lines.contains("ad.qanda.ai/*?ads=1"));

        // 域名类目标同样能吃到这批裸域名, 而不是按“未支持”丢弃。
        List<String> dns = Files.readAllLines(outputDir.resolve("dns.txt"));
        assertTrue(dns.contains("||ad.qq.com^"));
        assertTrue(dns.contains("@@||weread.qq.com^"));
        assertFalse(dns.contains("ads"));

        List<String> wildcard = Files.readAllLines(outputDir.resolve("wildcard.txt"));
        assertTrue(wildcard.contains("*.ad.qq.com"));
        assertFalse(wildcard.contains("ads"));
    }

    @Test
    void skipsOptionalInputAndKeepsProcessingOtherSources() throws IOException {
        Path valid = temporaryDirectory.resolve("optional-main.txt");
        Files.writeString(valid, "0.0.0.0 blocked.example\n", StandardCharsets.UTF_8);
        Path missing = temporaryDirectory.resolve("optional-missing.txt");
        Path outputDir = temporaryDirectory.resolve("optional-output");
        List<InputSpec> inputs = List.of(
                new InputSpec("broken", new LocalSource(missing), RuleType.HOSTS, RuleDialect.NONE, List.of(), true),
                new InputSpec("main", new LocalSource(valid), RuleType.HOSTS, RuleDialect.NONE));
        EffectiveConfig base = TestConfigs.create(valid, RuleType.HOSTS, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("hosts.txt", RuleType.HOSTS, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                base.conversion(), base.dns(), inputs, base.outputs());

        ProcessingResult result = pipeline().process(config);

        // 可选来源失败只记录跳过, 其余来源照常产出。
        assertEquals(1, result.skipped().size());
        assertTrue(result.skipped().containsKey("broken"));
        assertTrue(Files.readString(outputDir.resolve("hosts.txt")).contains("blocked.example"));
    }

    @Test
    void skipsRequiredInputAndKeepsProcessingOtherSources() throws IOException {
        Path valid = temporaryDirectory.resolve("required-main.txt");
        Files.writeString(valid, "0.0.0.0 blocked.example\n", StandardCharsets.UTF_8);
        Path missing = temporaryDirectory.resolve("required-missing.txt");
        Path outputDir = temporaryDirectory.resolve("required-output");
        List<InputSpec> inputs = List.of(
                new InputSpec("broken", new LocalSource(missing), RuleType.HOSTS, RuleDialect.NONE),
                new InputSpec("main", new LocalSource(valid), RuleType.HOSTS, RuleDialect.NONE));
        EffectiveConfig base = TestConfigs.create(valid, RuleType.HOSTS, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("hosts.txt", RuleType.HOSTS, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                base.conversion(), base.dns(), inputs, base.outputs());

        ProcessingResult result = pipeline().process(config);

        // 必选来源失败也只丢弃该来源，其余来源照常产出。
        assertEquals(1, result.skipped().size());
        assertTrue(result.skipped().containsKey("broken"));
        assertTrue(Files.readString(outputDir.resolve("hosts.txt")).contains("blocked.example"));
    }

    @Test
    void failsWhenEveryInputIsUnavailable() throws IOException {
        Path valid = temporaryDirectory.resolve("required-main.txt");
        Files.writeString(valid, "0.0.0.0 blocked.example\n", StandardCharsets.UTF_8);
        Path missingA = temporaryDirectory.resolve("required-missing-a.txt");
        Path missingB = temporaryDirectory.resolve("required-missing-b.txt");
        Path outputDir = temporaryDirectory.resolve("required-all-missing");
        List<InputSpec> inputs = List.of(
                new InputSpec("broken-a", new LocalSource(missingA), RuleType.HOSTS, RuleDialect.NONE),
                new InputSpec("broken-b", new LocalSource(missingB), RuleType.HOSTS, RuleDialect.NONE));
        EffectiveConfig base = TestConfigs.create(valid, RuleType.HOSTS, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("hosts.txt", RuleType.HOSTS, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                base.conversion(), base.dns(), inputs, base.outputs());

        InputException failure = assertThrows(InputException.class, () -> pipeline().process(config));

        // 全部来源失败才终止，错误信息保留首个上游的具体原因。
        assertTrue(failure.getMessage().contains("所有输入源均读取失败 (2 个"));
        assertTrue(failure.getMessage().contains("required-missing-a.txt"));
    }

    @Test
    void guaranteesWhitelistAcrossExceptionAndRemovalTargets() throws IOException {
        Path input = temporaryDirectory.resolve("hosts.txt");
        Files.writeString(input, "0.0.0.0 white.example\n0.0.0.0 blocked.example\n", StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("whitelist-output");
        List<OutputSpec> outputs = List.of(
                new OutputSpec(Path.of("adguard.txt"), RuleType.ADBLOCK, RuleDialect.ADGUARD, ContainerFormat.TEXT, ""),
                new OutputSpec(Path.of("smartdns.conf"), RuleType.SMARTDNS, RuleDialect.NONE, ContainerFormat.TEXT, ""),
                new OutputSpec(Path.of("hosts"), RuleType.HOSTS, RuleDialect.NONE, ContainerFormat.TEXT, ""),
                new OutputSpec(Path.of("sing-box.json"), RuleType.SING_BOX, RuleDialect.NONE, ContainerFormat.JSON, ""));
        EffectiveConfig base = TestConfigs.create(
                input, RuleType.HOSTS, RuleDialect.NONE, outputDir, outputs, false);
        RuleConfig rules = new RuleConfig(
                base.rules().minLength(), base.rules().maxLength(), Set.of("white.example"),
                base.rules().preprocessor());
        EffectiveConfig config = new EffectiveConfig(
                base.outputDir(), base.inputLimits(), base.http(), rules,
                new ConversionConfig(true, true), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        String adguard = Files.readString(outputDir.resolve("adguard.txt"));
        String smartDns = Files.readString(outputDir.resolve("smartdns.conf"));
        String hosts = Files.readString(outputDir.resolve("hosts"));
        String singBox = Files.readString(outputDir.resolve("sing-box.json"));
        assertTrue(adguard.contains("@@||white.example^"));
        assertTrue(smartDns.contains("address /white.example/-"));
        assertFalse(hosts.contains("white.example"));
        assertTrue(hosts.contains("blocked.example"));
        assertFalse(singBox.contains("white.example"));
        assertTrue(singBox.contains("blocked.example"));
        // 白名单是“减法”: 阻断行不再出现。放行行本身包含 `||white.example^` 子串,
        // 因此这里按整行比较。
        assertFalse(Files.readAllLines(outputDir.resolve("adguard.txt")).contains("||white.example^"));
        assertFalse(Files.readAllLines(outputDir.resolve("smartdns.conf"))
                .contains("address /-.white.example/0.0.0.0"));
    }

    @Test
    void dropsRulesExcludedByTheirSource() throws IOException {
        Path input = temporaryDirectory.resolve("excluded.hosts");
        Files.writeString(input, "0.0.0.0 gh-proxy.com\n0.0.0.0 sub.gh-proxy.com\n0.0.0.0 other.example\n");
        Path outputDir = temporaryDirectory.resolve("source-exclude-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.HOSTS, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("hosts.txt", RuleType.HOSTS, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                base.conversion(), base.dns(),
                List.of(new InputSpec("upstream", new LocalSource(input), RuleType.HOSTS, RuleDialect.NONE,
                        List.of("gh-proxy.com"))),
                base.outputs());

        ProcessingResult result = pipeline().process(config);

        // 源级排除在落盘前生效: 该域及其子域都不会进入任何产物。
        assertEquals("0.0.0.0 other.example\n", Files.readString(outputDir.resolve("hosts.txt")));
        // 被排除的规则不进入解析统计, 也不参与去重。
        assertEquals(1, result.semanticRules());
    }

    @Test
    void excludesDeclaredRuleCategoryFromSelectedOutputs() throws IOException {
        Path dns = temporaryDirectory.resolve("exclude.dns");
        Files.writeString(dns, "exact.example\n||suffix.example^\n@@|safe.example|\n", StandardCharsets.UTF_8);
        Path adblock = temporaryDirectory.resolve("exclude.txt");
        Files.writeString(adblock, "||tracker.example^\n", StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("exclude-output");
        EffectiveConfig base = TestConfigs.create(dns, RuleType.DNS, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("browser.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD,
                                Set.of(RuleCategory.DNS_DOMAIN)),
                        TestConfigs.textOutput("all.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                new ConversionConfig(true, true), base.dns(), List.of(
                        new InputSpec("dns", new LocalSource(dns), RuleType.DNS, RuleDialect.ADGUARD),
                        new InputSpec("adblock", new LocalSource(adblock), RuleType.ADBLOCK, RuleDialect.ADGUARD)),
                base.outputs());

        ProcessingResult result = pipeline().process(config);

        String browser = Files.readString(outputDir.resolve("browser.txt"));
        assertTrue(browser.contains("||tracker.example^"));
        assertTrue(browser.contains("@@||safe.example^"));
        assertFalse(browser.contains("exact.example"));
        assertFalse(browser.contains("suffix.example"));
        String all = Files.readString(outputDir.resolve("all.txt"));
        assertTrue(all.contains("||tracker.example^"));
        assertTrue(all.contains("@@||safe.example^"));
        assertTrue(all.contains("||exact.example^"));
        assertTrue(all.contains("||suffix.example^"));
        assertEquals(2, result.outputs().get(Path.of("browser.txt")).filtered());
        assertEquals(0, result.outputs().get(Path.of("all.txt")).filtered());
    }

    @Test
    void dropsBlockedRuleWhenSameTargetIsAllowed() throws IOException {
        Path input = temporaryDirectory.resolve("allow.txt");
        Files.writeString(input, """
                ||dup.example^
                @@||dup.example^
                ||keep.example^
                """, StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("allow-output");
        EffectiveConfig config = TestConfigs.create(input, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("out.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD)), false);

        ProcessingResult result = pipeline().process(config);

        List<String> lines = Files.readAllLines(outputDir.resolve("out.txt"));
        assertTrue(lines.contains("@@||dup.example^"));
        assertFalse(lines.contains("||dup.example^"));
        assertTrue(lines.contains("||keep.example^"));
        assertEquals(1, result.allowOverridden());
    }

    @Test
    void dropsBlockWhenAnotherInputAllowsTheSameDomain() throws IOException {
        Path black = temporaryDirectory.resolve("black.hosts");
        Files.writeString(black, "0.0.0.0 dup.example\n0.0.0.0 keep.example\n", StandardCharsets.UTF_8);
        Path allow = temporaryDirectory.resolve("allow.txt");
        Files.writeString(allow, "@@||dup.example^\n", StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("cross-allow-output");
        EffectiveConfig base = TestConfigs.create(black, RuleType.HOSTS, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("hosts.txt", RuleType.HOSTS, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                base.conversion(), base.dns(),
                List.of(new InputSpec("black", new LocalSource(black), RuleType.HOSTS, RuleDialect.NONE),
                        new InputSpec("allow", new LocalSource(allow), RuleType.ADBLOCK, RuleDialect.ADGUARD)),
                base.outputs());

        ProcessingResult result = pipeline().process(config);

        // 黑白名单来自不同格式的不同上游时, 仍按域名归一抵消: 保留白名单, 剔除阻断规则。
        assertEquals("0.0.0.0 keep.example\n", Files.readString(outputDir.resolve("hosts.txt")));
        assertEquals(1, result.allowOverridden());
    }

    @Test
    void splitsElementRulesAndUrlRulesIntoTwoFiles() throws IOException {
        Path input = temporaryDirectory.resolve("split.txt");
        Files.writeString(input, "||tracker.example^\nexample.com##.advert\n", StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("split-output");
        EffectiveConfig config = TestConfigs.create(input, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("browser.element.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD,
                                RuleShape.ELEMENT),
                        TestConfigs.textOutput("browser.url.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD,
                                RuleShape.URL)), false);

        ProcessingResult result = pipeline().process(config);

        assertEquals("example.com##.advert\n", Files.readString(outputDir.resolve("browser.element.txt")));
        assertEquals("||tracker.example^\n", Files.readString(outputDir.resolve("browser.url.txt")));
        assertEquals(1, result.outputs().get(Path.of("browser.element.txt")).filtered());
        assertEquals(1, result.outputs().get(Path.of("browser.url.txt")).filtered());
    }

    @Test
    void buildsDnsSupplementDroppingPureDomainRules() throws IOException {
        Path input = temporaryDirectory.resolve("supplement.txt");
        Files.writeString(input, """
                ||tracker.example^
                @@||safe.example^
                ||ads.example/track.js
                ||party.example^$third-party
                @@||api.example^$domain=news.example
                example.com##.advert
                """, StandardCharsets.UTF_8);
        Path outputDir = temporaryDirectory.resolve("supplement-output");
        List<OutputSpec> outputs = List.of(new OutputSpec(
                Path.of("browser.supplement.txt"), RuleType.ADBLOCK, RuleDialect.ADGUARD, ContainerFormat.TEXT, "",
                Set.of(RuleCategory.DNS_DOMAIN, RuleCategory.PURE_DOMAIN), RuleShape.URL));
        EffectiveConfig base = TestConfigs.create(
                input, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir, outputs, false);
        RuleConfig rules = new RuleConfig(base.rules().minLength(), base.rules().maxLength(),
                Set.of("white.example"), base.rules().preprocessor());
        EffectiveConfig config = new EffectiveConfig(
                base.outputDir(), base.inputLimits(), base.http(), rules,
                new ConversionConfig(true, true), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        String supplement = Files.readString(outputDir.resolve("browser.supplement.txt"));
        assertFalse(supplement.contains("||tracker.example^"));
        assertFalse(supplement.contains("safe.example"));
        assertFalse(supplement.contains("white.example"));
        assertFalse(supplement.contains("##"));
        assertTrue(supplement.contains("||ads.example/track.js"));
        assertTrue(supplement.contains("||party.example^$third-party"));
        assertTrue(supplement.contains("@@||api.example^$domain=news.example"));
    }

    private static ProcessingPipeline pipeline() {
        return new ProcessingPipeline(
                new FormatRegistry(),
                List.of(new LocalSourceReader()),
                new StagingWorkspace(),
                new OutputPublisher(),
                new DnsValidator());
    }

    @Test
    void rendersExactDnsRulesAsSubdomainBlocksWhenExpansionAllowed() throws IOException {
        Path input = temporaryDirectory.resolve("dns.txt");
        Files.writeString(input, "ads.example\n@@|safe.example|\n||suffix.example^\n");
        Path outputDir = temporaryDirectory.resolve("dns-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.DNS, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("dns.txt", RuleType.DNS, RuleDialect.ADGUARD)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(),
                base.rules(), new ConversionConfig(true, true), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        assertEquals("||ads.example^\n@@||safe.example^\n||suffix.example^\n",
                Files.readString(outputDir.resolve("dns.txt")));
    }

    @Test
    void dropsExactDnsRulesWhenExpansionDisallowed() throws IOException {
        Path input = temporaryDirectory.resolve("dns-3.txt");
        Files.writeString(input, "ads.example\n@@|safe.example|\n||suffix.example^\n");
        Path outputDir = temporaryDirectory.resolve("dns-output-3");
        EffectiveConfig config = TestConfigs.create(input, RuleType.DNS, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("dns.txt", RuleType.DNS, RuleDialect.ADGUARD)), false);

        pipeline().process(config);

        assertEquals("||suffix.example^\n", Files.readString(outputDir.resolve("dns.txt")));
    }

    @Test
    void collapsesIdenticalRenderedOrderedRules() throws IOException {
        Path input = temporaryDirectory.resolve("dup.conf");
        Files.writeString(input, "address=/dup.example/#\naddress=/dup.example/#\n");
        Path outputDir = temporaryDirectory.resolve("dup-output");
        EffectiveConfig config = TestConfigs.create(input, RuleType.DNSMASQ, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("dnsmasq.txt", RuleType.DNSMASQ, RuleDialect.NONE)), false);

        pipeline().process(config);

        assertEquals("address=/dup.example/#\n", Files.readString(outputDir.resolve("dnsmasq.txt")));
    }

    @Test
    void dropsRulesLongerThanRenderedLineLimit() throws IOException {
        Path input = temporaryDirectory.resolve("long.txt");
        Files.writeString(input, "a.example##." + "x".repeat(40_000) + "\n||short.example^\n");
        Path outputDir = temporaryDirectory.resolve("long-output");
        EffectiveConfig config = TestConfigs.create(input, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("easylist.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD)), false);

        pipeline().process(config);

        assertEquals("||short.example^\n", Files.readString(outputDir.resolve("easylist.txt")));
    }

    @Test
    void removesBlocksCoveredByWhitelistedParentDomain() throws IOException {
        Path input = temporaryDirectory.resolve("whitelist.hosts");
        Files.writeString(input, "0.0.0.0 sub.allow.example\n0.0.0.0 other.example\n");
        Path outputDir = temporaryDirectory.resolve("whitelist-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.HOSTS, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("hosts.txt", RuleType.HOSTS, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(),
                new RuleConfig(1, 65_536, Set.of("allow.example"), base.rules().preprocessor()),
                base.conversion(), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        assertEquals("0.0.0.0 other.example\n", Files.readString(outputDir.resolve("hosts.txt")));
    }

    @Test
    void dropsSafariAffinityMetadataFromAdblockOutput() throws IOException {
        Path input = temporaryDirectory.resolve("safari.txt");
        Files.writeString(input, "!#safari_cb_affinity(general)\n||ads.example^\n!#safari_cb_affinity\n");
        Path outputDir = temporaryDirectory.resolve("safari-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("easylist.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(),
                base.rules(), new ConversionConfig(true, true), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        assertEquals("||ads.example^\n", Files.readString(outputDir.resolve("easylist.txt")));
    }

    @Test
    void preservesUnrelatedSingBoxRulesWithWhitelist() throws IOException {
        Path input = temporaryDirectory.resolve("sing-box.json");
        Files.writeString(input, """
                {"version":3,"rules":[
                  {"domain":"ads.example"},
                  {"domain_suffix":"safe.example"},
                  {"domain":"another.example","port":443}
                ]}
                """);
        Path outputDir = temporaryDirectory.resolve("sing-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.SING_BOX, RuleDialect.NONE, outputDir,
                List.of(new OutputSpec(Path.of("rules.json"), RuleType.SING_BOX, RuleDialect.NONE, ContainerFormat.JSON, "")), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(),
                new RuleConfig(1, 65_536, Set.of("safe.example"), base.rules().preprocessor()),
                base.conversion(), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        String output = Files.readString(outputDir.resolve("rules.json"));
        assertTrue(output.contains("ads.example"));
        assertTrue(output.contains("another.example"));
        assertFalse(output.contains("safe.example"));
    }

    @Test
    void disablesOpaqueFiltersAndKeepsOtherDialects() throws IOException {
        Path adguard = temporaryDirectory.resolve("adguard.txt");
        Path ubo = temporaryDirectory.resolve("ubo.txt");
        Files.writeString(adguard, "||ads.example^$script\n||opaque.example^$redirect=noopjs\n"
                + "||opaque.example^$badfilter,redirect=noopjs\n");
        Files.writeString(ubo, "||ads.example^$script,badfilter\n");
        Path outputDir = temporaryDirectory.resolve("dialect-output");
        EffectiveConfig base = TestConfigs.create(adguard, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("adguard.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(), base.rules(),
                base.conversion(), base.dns(), List.of(
                        new InputSpec("adguard", new LocalSource(adguard), RuleType.ADBLOCK, RuleDialect.ADGUARD),
                        new InputSpec("ubo", new LocalSource(ubo), RuleType.ADBLOCK, RuleDialect.UBO)), base.outputs());

        pipeline().process(config);

        assertEquals("||ads.example^$script\n", Files.readString(outputDir.resolve("adguard.txt")));
    }

    @Test
    void skipsInvalidTextRulesAndPublishesEmptyOutput() throws IOException {
        Path input = temporaryDirectory.resolve("broken.txt");
        Path outputDir = Files.createDirectory(temporaryDirectory.resolve("existing-output"));
        Files.writeString(outputDir.resolve("hosts"), "previous\n");
        Files.writeString(input, "not-an-address example.com\n");
        EffectiveConfig config = TestConfigs.create(input, RuleType.HOSTS, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("hosts", RuleType.HOSTS, RuleDialect.NONE)), false);

        ProcessingResult result = pipeline().process(config);

        assertEquals("", Files.readString(outputDir.resolve("hosts")));
        assertEquals(1, result.sources().get("test-input").invalidRules());
        try (var paths = Files.list(temporaryDirectory)) {
            assertFalse(paths.anyMatch(path -> path.getFileName().toString().startsWith(".adfs-")));
        }
    }

    @Test
    void subtractsWhitelistedNetworkBlocksAndAddsException() throws IOException {
        Path input = temporaryDirectory.resolve("important.txt");
        Files.writeString(input, "||white.example^$important\n||white.example^$redirect=noopjs\n"
                + "white.example##.advert\n||blocked.example^\n");
        Path outputDir = temporaryDirectory.resolve("important-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.ADBLOCK, RuleDialect.ADGUARD, outputDir,
                List.of(TestConfigs.textOutput("adguard.txt", RuleType.ADBLOCK, RuleDialect.ADGUARD)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(),
                new RuleConfig(1, 65_536, Set.of("white.example"), base.rules().preprocessor()),
                base.conversion(), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        // 白名单在写出前做减法: 结构化的阻断规则直接消失, 只补写一条显式放行;
        // 无法结构化判定的透传规则($redirect)与元素规则保持原样。
        assertEquals("||white.example^$redirect=noopjs\nwhite.example##.advert\n"
                + "||blocked.example^\n@@||white.example^\n",
                Files.readString(outputDir.resolve("adguard.txt")));
    }

    @Test
    void subtractsWhitelistedSmartDnsBlocksAndAddsAllowRule() throws IOException {
        Path input = temporaryDirectory.resolve("smartdns.conf");
        Files.writeString(input, "address /child.white.example/#\naddress /-.white.example/0.0.0.0\n"
                + "domain-rules /white.example/ -address #\naddress /blocked.example/#\n");
        Path outputDir = temporaryDirectory.resolve("smartdns-output");
        EffectiveConfig base = TestConfigs.create(input, RuleType.SMARTDNS, RuleDialect.NONE, outputDir,
                List.of(TestConfigs.textOutput("smartdns.conf", RuleType.SMARTDNS, RuleDialect.NONE)), false);
        EffectiveConfig config = new EffectiveConfig(base.outputDir(), base.inputLimits(), base.http(),
                new RuleConfig(1, 65_536, Set.of("white.example"), base.rules().preprocessor()),
                base.conversion(), base.dns(), base.inputs(), base.outputs());

        pipeline().process(config);

        // 白名单覆盖的阻断/地址改写行在写出前被减掉; 无法判定的透传规则保持原样。
        assertEquals("domain-rules /white.example/ -address #\naddress /blocked.example/#\n"
                + "address /white.example/-\n",
                Files.readString(outputDir.resolve("smartdns.conf")));
    }

    private static Map<Path, byte[]> readOutput(Path outputDir) throws IOException {
        Map<Path, byte[]> result = new LinkedHashMap<>();
        try (var paths = Files.walk(outputDir)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                result.put(outputDir.relativize(path), Files.readAllBytes(path));
            }
        }
        return result;
    }
}
