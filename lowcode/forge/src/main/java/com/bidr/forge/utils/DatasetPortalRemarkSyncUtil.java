package com.bidr.forge.utils;

import com.bidr.admin.dao.entity.SysPortalColumn;
import com.bidr.forge.dao.entity.SysDatasetColumn;
import com.bidr.kernel.utils.FuncUtil;
import com.bidr.kernel.utils.StringUtil;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Portal 列中文名回写 Dataset 列备注的纯映射逻辑。
 * <p>
 * Portal 列与 Dataset 列的关联口径与 {@code PortalGenerateService} 生成时一致：
 * 优先按 {@code dbField == columnAlias}，退化为 {@code property == firstLowerCamelCase(columnAlias)}。
 * 回写只为“有变化且不会降低可读性”的列生成更新：
 * <ul>
 *     <li>Portal 显示名为空：跳过；</li>
 *     <li>与现有备注相同：计为未变更；</li>
 *     <li>Portal 显示名不含中文、现有备注含中文：跳过（避免把已人工维护的中文注释冲成英文）；</li>
 * </ul>
 */
public final class DatasetPortalRemarkSyncUtil {

    private DatasetPortalRemarkSyncUtil() {
    }

    public static Result resolve(List<SysPortalColumn> portalColumns, List<SysDatasetColumn> datasetColumns) {
        Result result = new Result();
        if (FuncUtil.isEmpty(portalColumns) || FuncUtil.isEmpty(datasetColumns)) {
            result.unmatched = FuncUtil.isEmpty(portalColumns) ? 0 : portalColumns.size();
            return result;
        }

        Set<Integer> usedIndexes = new HashSet<>();
        for (SysPortalColumn portalColumn : portalColumns) {
            int index = findMatch(portalColumn, datasetColumns, usedIndexes);
            if (index < 0) {
                result.unmatched++;
                continue;
            }
            usedIndexes.add(index);

            SysDatasetColumn datasetColumn = datasetColumns.get(index);
            String newRemark = normalizeRemark(portalColumn.getDisplayName());
            String oldRemark = normalizeRemark(datasetColumn.getRemark());

            if (FuncUtil.isEmpty(newRemark)) {
                result.skipped++;
                continue;
            }
            if (newRemark.equals(oldRemark)) {
                result.unchanged++;
                continue;
            }
            if (!containsChinese(newRemark) && containsChinese(oldRemark)) {
                result.skipped++;
                continue;
            }
            result.remarkByColumnId.put(datasetColumn.getId(), newRemark);
        }
        return result;
    }

    private static int findMatch(SysPortalColumn portalColumn, List<SysDatasetColumn> datasetColumns,
                                 Set<Integer> usedIndexes) {
        String dbField = SqlIdentifierUtil.sanitizeQuotedIdentifier(portalColumn.getDbField());
        if (FuncUtil.isNotEmpty(dbField)) {
            for (int i = 0; i < datasetColumns.size(); i++) {
                if (usedIndexes.contains(i)) {
                    continue;
                }
                String alias = SqlIdentifierUtil.sanitizeQuotedIdentifier(datasetColumns.get(i).getColumnAlias());
                if (dbField.equals(alias)) {
                    return i;
                }
            }
            for (int i = 0; i < datasetColumns.size(); i++) {
                if (usedIndexes.contains(i)) {
                    continue;
                }
                String alias = SqlIdentifierUtil.sanitizeQuotedIdentifier(datasetColumns.get(i).getColumnAlias());
                if (dbField.equalsIgnoreCase(alias)) {
                    return i;
                }
            }
        }

        String property = portalColumn.getProperty();
        if (FuncUtil.isNotEmpty(property)) {
            for (int i = 0; i < datasetColumns.size(); i++) {
                if (usedIndexes.contains(i)) {
                    continue;
                }
                String alias = SqlIdentifierUtil.sanitizeQuotedIdentifier(datasetColumns.get(i).getColumnAlias());
                if (FuncUtil.isNotEmpty(alias) && property.equals(StringUtil.firstLowerCamelCase(alias))) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String normalizeRemark(String remark) {
        if (remark == null) {
            return "";
        }
        return remark.replaceAll("[\\r\\n]+", " ").trim();
    }

    private static boolean containsChinese(String s) {
        return s != null && s.matches(".*[\\u4e00-\\u9fa5].*");
    }

    /**
     * 一次回写的结果：待更新的“列ID -> 新备注”以及各类计数。
     */
    public static class Result {
        private final Map<Long, String> remarkByColumnId = new LinkedHashMap<>();
        private int unchanged;
        private int skipped;
        private int unmatched;

        public Map<Long, String> getRemarkByColumnId() {
            return remarkByColumnId;
        }

        public int getUpdated() {
            return remarkByColumnId.size();
        }

        public int getUnchanged() {
            return unchanged;
        }

        public int getSkipped() {
            return skipped;
        }

        public int getUnmatched() {
            return unmatched;
        }
    }
}