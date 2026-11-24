package com.bidr.neo4j.repository.inf;

import java.util.List;
import java.util.Map;

/**
 * 批量同步仓储：参数化 Cypher、分批写入、按批次属性换血。
 * 节点行/关系行均为扁平属性 Map，标签、关系类型、属性名由调用方以常量传入。
 */
public interface Neo4jSyncRepoInf {

    /**
     * Neo4j 驱动是否已装配（未配置 org.neo4j.driver.uri 时为 false）
     */
    boolean available();

    void ensureUniqueConstraint(String label, String property);

    /**
     * 按业务键批量 MERGE 节点。
     *
     * @param label         节点标签
     * @param keyProperty   业务键属性名（须在每个 row 中存在）
     * @param rows          扁平属性 Map 列表
     * @param setProperties 额外固定属性（如批次标记），可为空
     * @return 提交的行数
     */
    int mergeNodes(String label, String keyProperty, List<Map<String, Object>> rows,
                   Map<String, Object> setProperties);

    /**
     * 按两端业务键批量 MERGE 关系。
     *
     * @param pairs 每项含 from/to 两个业务键值的 Map
     * @return 两端节点都匹配到的行数（端点缺失的行会被跳过）
     */
    int mergeRelationships(String fromLabel, String fromKey, String toLabel, String toKey,
                           String relationType, List<Map<String, Object>> pairs,
                           Map<String, Object> setProperties);

    /**
     * 统计某属性等于指定值的节点数；label 为空时统计全部标签。
     */
    long countNodes(String label, String property, Object value);

    /**
     * 统计某属性等于指定值的关系数。
     */
    long countRelationships(String property, Object value);

    /**
     * 删除某属性有值且不等于指定值的节点（DETACH DELETE，分批循环），返回删除数。
     */
    long deleteNodesWherePropertyNotEquals(String property, Object value);

    /**
     * 删除某属性等于指定值的节点（DETACH DELETE，分批循环），返回删除数。
     */
    long deleteNodesWherePropertyEquals(String property, Object value);

    /**
     * 按两端业务键批量 MERGE 关系（支持行级边属性与 MERGE 区分键）。
     * <p>
     * 与 {@link #mergeRelationships} 的差别：每行可带自己的属性（{@code props}），
     * 且可用 {@code mergeKeys} 把若干行内字段并入 MERGE 模式——同一对端点需要多条边
     * （如同一项目同时挂传统/总包两套单位、同一人同项目占多个岗位）时，
     * 这些区分字段必须进 MERGE 模式，否则多条边会被合并成一条。
     *
     * @param pairs      每项形如 {@code {from, to, [mergeKeys 各值...], props:{行级边属性}}}
     * @param mergeKeys  MERGE 模式区分字段名（行级字段名，须为合法标识符）
     * @param setProperties 所有边统一追加的固定属性（如批次标记），可为空
     * @return 实际合并的唯一边数（端点缺失的行会被跳过）
     */
    int mergeRelationshipsWithProps(String fromLabel, String fromKey, String toLabel, String toKey,
                                    String relationType, List<Map<String, Object>> pairs,
                                    java.util.Set<String> mergeKeys, Map<String, Object> setProperties);

    /**
     * 删除某属性有值且不等于指定值的关系（分批循环），返回删除数。
     * 用于"按批次换血"：写完新批关系并校验通过后，清理所有历史批关系，
     * 否则源数据里已消失的关系会以幽灵边形式永久残留。
     */
    long deleteRelationshipsWherePropertyNotEquals(String property, Object value);

    /**
     * 参数化只读查询：返回每行的属性 Map 列表（列名 → 值）。
     *
     * @param cypher 只读 Cypher，值一律走 {@code $参数}，禁止拼接用户输入
     * @param params 参数表，可为空
     */
    List<Map<String, Object>> query(String cypher, Map<String, Object> params);
}