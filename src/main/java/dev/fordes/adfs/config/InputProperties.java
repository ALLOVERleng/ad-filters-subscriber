package dev.fordes.adfs.config;

import java.util.List;

import io.micronaut.context.annotation.EachProperty;
import io.micronaut.context.annotation.Parameter;
import io.micronaut.validation.Validated;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Validated
@EachProperty(value = "adfs.input", list = true)
public final class InputProperties {

    private final int index;

    @NotBlank
    private String name;

    @NotBlank
    private String path;

    @NotBlank
    private String type;

    private String dialect;

    /**
     * 源级排除：命中的规则在进入处理管线前丢弃，用于隔离上游误报（例如某个列表把
     * 公共基础设施整域拦截）。支持域名（含子域）、{@code *.域名}（仅子域）与关键词。
     */
    private List<String> exclude = List.of();

    /**
     * 可选输入标记: 读取失败时只跳过本次运行, 不终止整次构建。
     *
     * <p>必选与可选来源现在采用相同的跳过规则; 该标记仅用于日志区分, 不再改变失败语义。
     * 只有全部来源都读取失败时才会终止本次运行, 避免发布空/残缺产物。</p>
     */
    private boolean optional = false;

    /**
     * 备用地址: 主地址打不开时按声明顺序尝试, 全部失败才按单源失败处理（跳过本次运行）。
     *
     * <p>适用于上游换仓库或改文件名、镜像抖动、以及 raw 域名在部分网络下不可达的情况。
     * 只覆盖"打不开"这一阶段, 解析阶段的语法错误不会重试备用地址。</p>
     */
    private List<String> fallback = List.of();

    public InputProperties(@Parameter int index) {
        this.index = index;
    }

}
