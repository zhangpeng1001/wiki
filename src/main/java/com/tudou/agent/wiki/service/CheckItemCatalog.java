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
 */
@Service
public class CheckItemCatalog {

    private static final Logger log = LoggerFactory.getLogger(CheckItemCatalog.class);

    /**
     * 保持插入顺序，便于前端展示与 prompt 中的检查项顺序稳定。
     */
    private static final List<CheckItemDto> ITEMS = List.of(
            item("qualityCheckFieldLength", "字段长度检查", "检查字段长度是否符合定义规范", List.of("data_name", "fieldNames", "fieldLengths"), "/gis-server-light/qualitycheck/fieldvaluelength"),
            item("qualityCheckRequiredFieldMismatch", "必填值非空且不完全相同", "检查必填字段非空且值不完全一致", List.of("data_name", "fieldNames"), "/gis-server-light/qualitycheck/notnullfieldvaldifferent"),
            item("QualityCheckUniqueValue", "字段唯一值检查", "检查字段值是否唯一不重复", List.of("data_name", "fieldNames"), "/gis-server-light/qualitycheck/uniquevalue"),
            item("QualityCheckTimeValidity", "时间有效性检查", "检查时间字段是否在有效时间范围内", List.of("data_name", "fieldNames", "dateStart", "dateEnd"), "/gis-server-light/qualitycheck/datevalid"),
            item("qualityCheckLineOverlap", "线重叠检查", "检查线要素是否存在重叠重合", List.of("data_name"), "/gis-server-light/qualitycheck/linenooverlap"),
            item("QualityCheckPointOverlap", "点重叠检查", "检查点要素是否存在重叠重合", List.of("data_name"), "/gis-server-light/qualitycheck/pointnooverlap"),
            item("QualityInspectionLayerHangingPoints", "线悬挂点检查", "检查线要素是否存在悬挂点", List.of("data_name"), "/gis-server-light/qualitycheck/linenodangles"),
            item("QualityCheckInnerLayerBreaks", "碎线检查", "检查线要素是否存在小于最小长度的碎线", List.of("data_name", "min_length"), "/gis-server-light/qualitycheck/brokenline"),
            item("qualityInspectionFeatureOverlap", "面内重叠检查", "检查面要素内部是否存在重叠", List.of("data_name"), "/gis-server-light/qualitycheck/areanooverlap"),
            item("QualityInspectionSurfaceGapCheck", "面缝隙检查", "检查相邻面之间是否存在缝隙", List.of("data_name"), "/gis-server-light/qualitycheck/areanogaps"),
            item("QualityCheckInnerLayerFragments", "碎面检查", "检查面要素是否存在小于最小面积的碎面", List.of("data_name", "min_area"), "/gis-server-light/qualitycheck/miniareapolygon"),
            item("SharpAngleCheckForQC", "尖锐角检查", "检查要素是否存在小于阈值的尖锐角", List.of("data_name", "min_angle"), "/gis-server-light/qualitycheck/acuteangle"),
            item("QualityCheckSurfaceSelfIntersection", "面自相交检查", "检查面要素是否存在自相交问题", List.of("data_name"), "/gis-server-light/qualitycheck/polygonnotselfintersect"),
            item("QualityCheckVoidInspection", "面要素空洞检查", "检查面要素是否存在无效空洞", List.of("data_name"), "/gis-server-light/qualitycheck/polygonmustnothaveisland"),
            item("layerPolygonAreaConsistencyCheck", "面积与记录值一致性", "检查图层面要素面积与记录值是否一致", List.of("dataName", "fieldNames", "threshold", "unit"), "/gis-server-light/qualitycheck/layerareasame"),
            item("qualityCheckDecimalPlaces", "小数位数检查", "检查数值字段小数位数是否符合要求", List.of("data_name", "fieldNames", "fieldScales"), "/gis-server-light/qualitycheck/fieldvaluescale"),
            item("QualityCheckRangeValidation", "范围值域检查", "检查字段值是否在规定值域范围内", List.of("data_name", "fieldNames", "fieldValues"), "/gis-server-light/qualitycheck/rangecodedomain"),
            item("qualityCheckInvalidFieldValue", "字段非法字符检查", "检查字段值是否包含非法字符", List.of("data_name", "fieldNames"), "/gis-server-light/qualitycheck/invalidvalue"),
            item("qualityCheckCodeNameMatch", "编码名称匹配检查", "检查字段编码与名称是否匹配一致", List.of("data_name", "fieldNames", "fieldValues"), "/gis-server-light/qualitycheck/codeandname"),
            item("QualityCheckCoordinateSystem", "平面坐标系检查", "检查图层是否使用平面坐标系", List.of("data_name"), "/gis-server-light/qualitycheck/planecoordinatesystem"),
            item("qualityCheckFieldRequiredValidation", "字段必填非空", "检查指定字段是否必填且不为空", List.of("data_name", "fieldNames"), "/gis-server-light/qualitycheck/fielddefnnonnull"),
            item("QualityCheckFieldIntegrity", "属性字段完整性", "检查属性字段是否完整、符合规范", List.of("data_name", "fieldNames", "fieldTypes", "fieldLengths"), "/gis-server-light/qualitycheck/fielddefnintegrity"),
            item("checkLayerElementEmptyGeometry", "空几何检查", "检查图层要素是否存在空几何对象", List.of("data_name"), "/gis-server-light/qualitycheck/layernullgeometry"),
            item("QualityCheckLayerIntegrity", "图层完整性", "检查图层数据完整性", List.of("data_name", "geometry_type"), "/gis-server-light/qualitycheck/layerintegrity"),
            item("checkInterLayerAttributeConsistency", "图层间属性一致性", "检查不同图层之间属性信息是否一致", List.of("dataName", "dz_data_name", "compare_fields_first", "compare_fields_second"), "/gis-server-light/qualitycheck/attributesame"),
            item("CheckPolygonContainedAttrEqual", "多边形被包含且属性相等", "检查多边形是否被包含且对应属性值相等", List.of("dataName", "dz_data_name", "compare_fields_first", "compare_fields_second"), "/gis-server-light/qualitycheck/areacoveredandsameattributes"),
            item("InterLayerFeatureConsistencyCheck", "图层间空间属性一致性", "检查不同图层之间空间与属性信息是否一致", List.of("dataName", "dz_data_name", "condition", "key_field_first", "key_field_second", "compare_fields_first", "compare_fields_second"), "/gis-server-light/qualitycheck/spaceandattributesame")
    );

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
     * 把检查项清单格式化成 Markdown 表格，供 LLM 意图识别和方案编排 prompt 使用。
     *
     * <p>只放编码、名称、说明和参数名，刻意不放执行 URL，原因是模型选择检查项不需要 URL，
     * 减少 prompt token 能提高结构化输出稳定性。</p>
     */
    public String formatForPrompt() {
        StringBuilder builder = new StringBuilder();
        builder.append("| checkCode | checkName | checkDesc | 参数名 |\n");
        builder.append("|---|---|---|---|\n");
        for (CheckItemDto item : ITEMS) {
            builder.append("| ").append(item.checkCode())
                    .append(" | ").append(item.checkName())
                    .append(" | ").append(item.checkDesc())
                    .append(" | ").append(String.join(", ", item.paramNames()))
                    .append(" |\n");
        }
        return builder.toString();
    }

    private static CheckItemDto item(String code, String name, String desc, List<String> params, String url) {
        String checkParam = "[\"" + String.join("\",\"", params) + "\"]";
        return new CheckItemDto(code, name, desc, "VECTOR", checkParam, url, params);
    }

    private static Map<String, CheckItemDto> buildIndex() {
        Map<String, CheckItemDto> index = new LinkedHashMap<>();
        for (CheckItemDto item : ITEMS) {
            index.put(item.checkCode(), item);
        }
        return Collections.unmodifiableMap(index);
    }
}
