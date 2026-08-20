package com.tudou.agent.wiki.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.tudou.agent.wiki.dto.CheckItemDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 质检平台预定义检查项目录。
 *
 * <p>这是方案编排的“能力边界”。LLM 只能在这些检查项里选择，服务端也会根据该目录做二次校验。
 * 这样即使模型输出了看似合理但平台并不存在的 checkCode，也不会进入最终方案，避免下游执行时失败。</p>
 *
 * <p>目录定义参考 springAI 项目的 {@code CheckItemDefinitions}：图层名称统一作为生成方案检查项的
 * 顶层 {@code dataName} 字段，不再混入 {@code params/checkParam/paramNames}。这样做的原因是每个检查项
 * 都必然依赖一个被检查图层，而规则参数才是各检查算法之间真正不同的部分；把二者拆开后，prompt 更清晰，
 * 下游执行也不会同时遇到 {@code data_name} 与 {@code dataName} 两套写法。</p>
 */
@Service
public class CheckItemCatalog {

    private static final Logger log = LoggerFactory.getLogger(CheckItemCatalog.class);

    /**
     * 27 项预定义检查项定义列表。
     *
     * <p>这里保留平台执行 URL，但 prompt 不会展示 URL，因为模型只需要理解“能选什么、参数怎么填”。
     * 参数规格中的示例值用于降低模型把阈值、字段名、对照图层名填错位置的概率。</p>
     */
    private static final List<CheckItemDefinition> DEFINITIONS = List.of(
            item("qualityCheckFieldLength", "字段长度检查", "检查字段长度是否符合定义规范",
                    List.of(
                            param("fieldNames", "要检查的字段名称，多个字段用英文逗号隔开", "id,name"),
                            param("fieldLengths", "长度要求，如10表示字段长度需小于10,直接写10,不用写小于号", "10")
                    ), "/gis-server-light/qualitycheck/fieldvaluelength"),
            item("qualityCheckRequiredFieldMismatch", "必填值非空且不完全相同", "检查必填字段非空且值不完全一致",
                    List.of(param("fieldNames", "要检查的字段名称，多个字段用英文逗号隔开", "id,name")),
                    "/gis-server-light/qualitycheck/notnullfieldvaldifferent"),
            item("QualityCheckUniqueValue", "字段唯一值检查", "检查字段值是否唯一不重复",
                    List.of(param("fieldNames", "需检查唯一性的字段名，多个字段用英文逗号隔开", "id")),
                    "/gis-server-light/qualitycheck/uniquevalue"),
            item("QualityCheckTimeValidity", "时间有效性检查", "检查时间字段是否在有效时间范围内",
                    List.of(
                            param("fieldNames", "时间字段名，多个字段用英文逗号隔开", "create_time"),
                            param("dateStart", "有效起始日期", "2020-01-01"),
                            param("dateEnd", "有效结束日期", "2025-12-31")
                    ), "/gis-server-light/qualitycheck/datevalid"),
            item("qualityCheckLineOverlap", "线重叠检查", "检查线要素是否存在重叠重合",
                    List.of(), "/gis-server-light/qualitycheck/linenooverlap"),
            item("QualityCheckPointOverlap", "点重叠检查", "检查点要素是否存在重叠重合",
                    List.of(), "/gis-server-light/qualitycheck/pointnooverlap"),
            item("QualityInspectionLayerHangingPoints", "线悬挂点检查", "检查线要素是否存在悬挂点",
                    List.of(), "/gis-server-light/qualitycheck/linenodangles"),
            item("QualityCheckInnerLayerBreaks", "碎线检查", "检查线要素是否存在小于最小长度的碎线",
                    List.of(param("min_length", "最小线长度阈值（米），小于此值为碎线,不用写小于号", "0.5")),
                    "/gis-server-light/qualitycheck/brokenline"),
            item("qualityInspectionFeatureOverlap", "面内重叠检查", "检查面要素内部是否存在重叠",
                    List.of(), "/gis-server-light/qualitycheck/areanooverlap"),
            item("QualityInspectionSurfaceGapCheck", "面缝隙检查", "检查相邻面之间是否存在缝隙",
                    List.of(), "/gis-server-light/qualitycheck/areanogaps"),
            item("QualityCheckInnerLayerFragments", "碎面检查", "检查面要素是否存在小于最小面积的碎面",
                    List.of(param("min_area", "最小面面积阈值（平方米），小于此值为碎面,不用写小于号", "10")),
                    "/gis-server-light/qualitycheck/miniareapolygon"),
            item("SharpAngleCheckForQC", "尖锐角检查", "检查要素是否存在小于阈值的尖锐角",
                    List.of(param("min_angle", "最小角度阈值（度），小于此值为尖锐角,不用写小于号", "30")),
                    "/gis-server-light/qualitycheck/acuteangle"),
            item("QualityCheckSurfaceSelfIntersection", "面自相交检查", "检查面要素是否存在自相交问题",
                    List.of(), "/gis-server-light/qualitycheck/polygonnotselfintersect"),
            item("QualityCheckVoidInspection", "面要素空洞检查", "检查面要素是否存在无效空洞",
                    List.of(), "/gis-server-light/qualitycheck/polygonmustnothaveisland"),
            item("layerPolygonAreaConsistencyCheck", "面积与记录值一致性", "检查图层面要素面积与记录值是否一致",
                    List.of(
                            param("fieldNames", "面积字段名，多个字段用英文逗号隔开", "area"),
                            param("threshold", "面积误差阈值，如0.1表示误差不超过10%", "0.1"),
                            param("unit", "面积单位", "平方米")
                    ), "/gis-server-light/qualitycheck/layerareasame"),
            item("qualityCheckDecimalPlaces", "小数位数检查", "检查数值字段小数位数是否符合要求",
                    List.of(
                            param("fieldNames", "数值字段名，多个字段用英文逗号隔开", "price"),
                            param("fieldScales", "小数位数要求，如2表示小数不超过2位,不用写小于号", "2")
                    ), "/gis-server-light/qualitycheck/fieldvaluescale"),
            item("QualityCheckRangeValidation", "范围值域检查", "检查字段值是否在规定值域范围内，主要用于枚举值，如性别：1,2",
                    List.of(
                            param("fieldNames", "字段名，多个字段用英文逗号隔开", "type"),
                            param("fieldValues", "允许的值域列表，多个用英文逗号隔开", "1,2,3")
                    ), "/gis-server-light/qualitycheck/rangecodedomain"),
            item("qualityCheckInvalidFieldValue", "字段非法字符检查", "检查字段值是否包含非法字符",
                    List.of(param("fieldNames", "字段名，多个字段用英文逗号隔开", "name")),
                    "/gis-server-light/qualitycheck/invalidvalue"),
            item("qualityCheckCodeNameMatch", "编码名称匹配检查", "检查字段编码与名称是否匹配一致",
                    List.of(
                            param("fieldNames", "编码字段名，多个字段用英文逗号隔开", "code"),
                            param("fieldValues", "对应的名称值列表，多个用英文逗号隔开", "居住用地,商业用地")
                    ), "/gis-server-light/qualitycheck/codeandname"),
            item("QualityCheckCoordinateSystem", "平面坐标系检查", "检查图层是否使用平面坐标系",
                    List.of(), "/gis-server-light/qualitycheck/planecoordinatesystem"),
            item("qualityCheckFieldRequiredValidation", "字段必填非空", "检查指定字段是否必填且不为空",
                    List.of(param("fieldNames", "必填字段名，多个字段用英文逗号隔开", "id,name")),
                    "/gis-server-light/qualitycheck/fielddefnnonnull"),
            item("QualityCheckFieldIntegrity", "属性字段完整性", "检查属性字段是否完整、符合规范",
                    List.of(
                            param("fieldNames", "字段名，多个字段用英文逗号隔开", "id,name"),
                            param("fieldTypes", "字段类型要求，多个用英文逗号隔开", "String,Integer"),
                            param("fieldLengths", "字段长度要求，多个用英文逗号隔开", "10,20")
                    ), "/gis-server-light/qualitycheck/fielddefnintegrity"),
            item("checkLayerElementEmptyGeometry", "空几何检查", "检查图层要素是否存在空几何对象",
                    List.of(), "/gis-server-light/qualitycheck/layernullgeometry"),
            item("QualityCheckLayerIntegrity", "图层完整性", "检查图层数据完整性",
                    List.of(param("geometry_type", "要求的几何类型，如Point、LineString、Polygon", "Polygon")),
                    "/gis-server-light/qualitycheck/layerintegrity"),
            item("checkInterLayerAttributeConsistency", "图层间属性一致性", "检查不同图层之间属性信息是否一致",
                    List.of(
                            param("dz_data_name", "对照图层名称", "xzq"),
                            param("compare_fields_first", "主图层比较字段名", "code"),
                            param("compare_fields_second", "对照图层比较字段名", "dm")
                    ), "/gis-server-light/qualitycheck/attributesame"),
            item("CheckPolygonContainedAttrEqual", "多边形被包含且属性相等", "检查多边形是否被包含且对应属性值相等",
                    List.of(
                            param("dz_data_name", "对照图层名称", "xzq"),
                            param("compare_fields_first", "主图层比较字段名", "code"),
                            param("compare_fields_second", "对照图层比较字段名", "dm")
                    ), "/gis-server-light/qualitycheck/areacoveredandsameattributes"),
            item("InterLayerFeatureConsistencyCheck", "图层间空间属性一致性", "检查不同图层之间空间与属性信息是否一致",
                    List.of(
                            param("dz_data_name", "对照图层名称", "xzq"),
                            param("condition", "关联条件表达式，如code=dm", "code=dm"),
                            param("key_field_first", "主图层关联键字段", "id"),
                            param("key_field_second", "对照图层关联键字段", "fid"),
                            param("compare_fields_first", "主图层比较字段名", "name"),
                            param("compare_fields_second", "对照图层比较字段名", "dzm")
                    ), "/gis-server-light/qualitycheck/spaceandattributesame")
    );

    /**
     * 保持插入顺序，便于前端展示与 prompt 中的检查项顺序稳定。
     */
    private static final List<CheckItemDto> ITEMS = DEFINITIONS.stream()
            .map(CheckItemCatalog::toDto)
            .toList();

    private static final Map<String, CheckItemDto> ITEM_BY_CODE = buildIndex();

    /**
     * 返回全部检查项。
     *
     * @return 不可变列表，调用方不能修改全局白名单。
     */
    public List<CheckItemDto> list() {
        log.debug("读取预定义检查项清单: count={}", ITEMS.size());
        return ITEMS;
    }

    /**
     * 根据 checkCode 查询检查项。
     */
    public CheckItemDto get(String checkCode) {
        return ITEM_BY_CODE.get(checkCode);
    }

    /**
     * 判断 checkCode 是否属于平台白名单。
     */
    public boolean isValid(String checkCode) {
        return ITEM_BY_CODE.containsKey(checkCode);
    }

    /**
     * 把检查项清单格式化为供 LLM prompt 使用的结构化文本。
     *
     * <p>格式参考 springAI 项目优化后的 prompt：先统一说明通用图层字段，再逐项给出参数说明与示例。
     * 相比原来的 Markdown 表格，逐项说明能让模型明确知道每个参数的业务语义，减少把阈值填错参数名、
     * 或把 {@code dataName} 混入 {@code params} 的情况。</p>
     *
     * <p>执行 URL 不进入 prompt，因为 URL 只在下游真正执行检查时使用；让模型看到 URL 反而会增加无关 token，
     * 也可能诱导它生成接口路径而不是结构化方案。</p>
     */
    public String formatForPrompt() {
        StringBuilder builder = new StringBuilder();

        builder.append("## 通用说明\n");
        builder.append("每个检查项都有一个 dataName 字段（图层名称），填写被检查的图层名称，如'检测点'、'电杆检测线'，如果在时空数据规范上下文中能匹配到对应的英文名称，则使用其英文名称，如'检测点'的英文名称为'JCD','电杆检测线'的英文名称为'DG_CZTZX'。\n");
        builder.append("以下参数在多个检查项中反复出现，含义固定：\n");
        builder.append("- fieldNames：字段名称，多个字段用英文逗号隔开（如：id,name）,使用字段在文档中的英文名称，如果没有英文名称的字段，则使用其中文名称\n");
        builder.append("- dz_data_name：对照图层名称，用于图层间一致性检查（如：xzq）\n\n");

        builder.append("## 预定义检查项清单（共").append(DEFINITIONS.size());
        builder.append("项，生成的 checkCode 必须只能来自此清单）\n");
        builder.append("每个检查项需填写 dataName（图层名称）和下列规则参数：\n\n");

        int index = 1;
        for (CheckItemDefinition definition : DEFINITIONS) {
            builder.append("### ").append(index).append(". ").append(definition.checkCode())
                    .append(" — ").append(definition.checkName()).append("\n");
            builder.append("说明：").append(definition.checkDesc()).append("\n");

            if (definition.params().isEmpty()) {
                builder.append("规则参数：无（仅需 dataName）\n\n");
            } else {
                builder.append("规则参数：\n");
                for (ParamSpec param : definition.params()) {
                    builder.append("  - ").append(param.name()).append("：").append(param.description())
                            .append("。示例：").append(param.example()).append("\n");
                }
                builder.append("\n");
            }
            index++;
        }
        return builder.toString();
    }

    /**
     * 创建静态检查项定义。
     *
     * @param code 检查项编码，必须与质检平台实际执行能力保持一致。
     * @param name 检查项中文名称，用于展示，也会覆盖 LLM 生成结果中的名称。
     * @param desc 检查项说明，用于帮助 LLM 与用户理解该能力边界。
     * @param params 规则特有参数规格，不包含通用图层字段 {@code dataName}。
     * @param url 下游质检平台执行接口，当前只透传给前端，不参与 LLM 选择。
     */
    private static CheckItemDefinition item(String code, String name, String desc, List<ParamSpec> params, String url) {
        return new CheckItemDefinition(code, name, desc, params, url);
    }

    /**
     * 创建规则参数规格。
     *
     * @param name 参数名，保持平台接口需要的原始命名，不做 camel/snake 转换。
     * @param description 参数业务含义，prompt 会展示给 LLM，避免模型只靠参数名猜测用途。
     * @param example 示例值，给模型提供可落地的填写形态。
     */
    private static ParamSpec param(String name, String description, String example) {
        return new ParamSpec(name, description, example);
    }

    /**
     * 将内部定义转换为对外 DTO。
     *
     * <p>{@code checkParam/paramNames} 只包含规则特有参数，不包含 {@code dataName}。这样前端展示的“参数名”
     * 与生成方案里的 {@code params} 字段保持一致；图层名由方案检查项顶层 {@code dataName} 承载。</p>
     */
    private static CheckItemDto toDto(CheckItemDefinition definition) {
        List<String> paramNames = definition.paramNames();
        // 无规则参数的检查项必须返回真正的空数组字符串，避免前端或下游把 [""] 误判为一个空名称参数。
        String checkParam = paramNames.isEmpty() ? "[]" : "[\"" + String.join("\",\"", paramNames) + "\"]";
        return new CheckItemDto(definition.checkCode(), definition.checkName(), definition.checkDesc(),
                "VECTOR", checkParam, definition.checkRequestUrl(), paramNames);
    }

    private static Map<String, CheckItemDto> buildIndex() {
        Map<String, CheckItemDto> index = new LinkedHashMap<>();
        for (CheckItemDto item : ITEMS) {
            index.put(item.checkCode(), item);
        }
        return Collections.unmodifiableMap(index);
    }

    /**
     * 预定义检查项定义。
     *
     * <p>该结构比对外 DTO 多了参数说明与示例，专门服务于 prompt 构造和生成结果校验。
     * 对外 DTO 仍保持当前系统已有字段，避免影响 `/api/scheme/check-items` 的基本响应结构。</p>
     *
     * @param checkCode 检查项编码。
     * @param checkName 检查项中文名称。
     * @param checkDesc 检查项说明。
     * @param params 规则特有参数规格，不包含 {@code dataName}。
     * @param checkRequestUrl 下游质检平台执行接口。
     */
    private record CheckItemDefinition(
            String checkCode,
            String checkName,
            String checkDesc,
            List<ParamSpec> params,
            String checkRequestUrl
    ) {
        /**
         * 获取规则参数名列表。
         *
         * @return 按定义顺序排列的参数名，不包含通用图层字段 {@code dataName}。
         */
        private List<String> paramNames() {
            return params.stream().map(ParamSpec::name).toList();
        }
    }

    /**
     * 检查项参数规格定义。
     *
     * @param name 参数名，必须与下游质检接口需要的键名完全一致。
     * @param description 参数说明，描述该参数的业务含义和填写要求。
     * @param example 示例值，用于提示 LLM 输出正确的数据形态。
     */
    private record ParamSpec(String name, String description, String example) {
    }
}
