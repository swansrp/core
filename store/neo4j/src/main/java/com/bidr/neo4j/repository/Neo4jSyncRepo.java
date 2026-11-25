package com.bidr.neo4j.repository;

import com.bidr.neo4j.repository.inf.Neo4jSyncRepoInf;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Slf4j
@Service
public class Neo4jSyncRepo implements Neo4jSyncRepoInf {

    private static final int WRITE_CHUNK_SIZE = 2000;
    private static final int DELETE_CHUNK_SIZE = 5000;
    /** 属性名/PROPERTY 键的合法标识符形态（区分键校验用，阻断 Cypher 注入面） */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    @Autowired(required = false)
    protected Driver driver;

    @Override
    public boolean available() {
        return driver != null;
    }

    @Override
    public void ensureUniqueConstraint(String label, String property) {
        String name = "uk_" + label.toLowerCase() + "_" + property.toLowerCase();
        execute("CREATE CONSTRAINT " + name + " IF NOT EXISTS FOR (n:`" + label
                + "`) REQUIRE n.`" + property + "` IS UNIQUE");
    }

    @Override
    public int mergeNodes(String label, String keyProperty, List<Map<String, Object>> rows,
                          Map<String, Object> setProperties) {
        if (rows.isEmpty()) {
            return 0;
        }
        StringBuilder cypher = new StringBuilder("UNWIND $rows AS row MERGE (n:`")
                .append(label).append("` {`").append(keyProperty).append("`: row.`")
                .append(keyProperty).append("`}) SET n += row");
        boolean hasSetProperties = setProperties != null && !setProperties.isEmpty();
        if (hasSetProperties) {
            cypher.append(", n += $setProperties");
        }
        try (Session session = driver.session()) {
            for (int start = 0; start < rows.size(); start += WRITE_CHUNK_SIZE) {
                List<Map<String, Object>> chunk =
                        rows.subList(start, Math.min(start + WRITE_CHUNK_SIZE, rows.size()));
                Map<String, Object> params = new HashMap<>();
                params.put("rows", chunk);
                if (hasSetProperties) {
                    params.put("setProperties", setProperties);
                }
                session.run(cypher.toString(), params).consume();
            }
        }
        return rows.size();
    }

    @Override
    public int mergeRelationships(String fromLabel, String fromKey, String toLabel, String toKey,
                                  String relationType, List<Map<String, Object>> pairs,
                                  Map<String, Object> setProperties) {
        if (pairs.isEmpty()) {
            return 0;
        }
        StringBuilder cypher = new StringBuilder("UNWIND $pairs AS row MATCH (a:`")
                .append(fromLabel).append("` {`").append(fromKey).append("`: row.from}) MATCH (b:`")
                .append(toLabel).append("` {`").append(toKey).append("`: row.to}) MERGE (a)-[r:`")
                .append(relationType).append("`]->(b)");
        boolean hasSetProperties = setProperties != null && !setProperties.isEmpty();
        if (hasSetProperties) {
            cypher.append(" SET r += $setProperties");
        }
        cypher.append(" RETURN count(*) AS matched");
        int matched = 0;
        try (Session session = driver.session()) {
            for (int start = 0; start < pairs.size(); start += WRITE_CHUNK_SIZE) {
                List<Map<String, Object>> chunk =
                        pairs.subList(start, Math.min(start + WRITE_CHUNK_SIZE, pairs.size()));
                Map<String, Object> params = new HashMap<>();
                params.put("pairs", chunk);
                if (hasSetProperties) {
                    params.put("setProperties", setProperties);
                }
                matched += session.run(cypher.toString(), params).single().get("matched").asInt();
            }
        }
        return matched;
    }

    @Override
    public long countNodes(String label, String property, Object value) {
        String labelClause = label == null || label.trim().isEmpty() ? "" : ":`" + label + "`";
        return queryCount("MATCH (n" + labelClause + ") WHERE n.`" + property
                + "` = $value RETURN count(n) AS c", value);
    }

    @Override
    public long countRelationships(String property, Object value) {
        return queryCount("MATCH ()-[r]->() WHERE r.`" + property + "` = $value RETURN count(r) AS c", value);
    }

    @Override
    public long deleteNodesWherePropertyNotEquals(String property, Object value) {
        return deleteLoop("MATCH (n) WHERE n.`" + property + "` IS NOT NULL AND n.`" + property
                + "` <> $value WITH n LIMIT " + DELETE_CHUNK_SIZE
                + " DETACH DELETE n RETURN count(*) AS c", value);
    }

    @Override
    public long deleteNodesWherePropertyEquals(String property, Object value) {
        return deleteLoop("MATCH (n) WHERE n.`" + property + "` = $value WITH n LIMIT "
                + DELETE_CHUNK_SIZE + " DETACH DELETE n RETURN count(*) AS c", value);
    }

    @Override
    public int mergeRelationshipsWithProps(String fromLabel, String fromKey, String toLabel, String toKey,
                                           String relationType, List<Map<String, Object>> pairs,
                                           Set<String> mergeKeys, Map<String, Object> setProperties) {
        if (pairs == null || pairs.isEmpty()) {
            return 0;
        }
        Set<String> keys = mergeKeys == null ? Collections.emptySet() : mergeKeys;
        StringBuilder mergePattern = new StringBuilder();
        for (String key : keys) {
            // 区分键来自调用方常量，仍做标识符校验 + 反引号包裹，杜绝 Cypher 注入面
            if (key == null || !IDENTIFIER.matcher(key).matches()) {
                throw new IllegalArgumentException("非法的关系 MERGE 区分键：" + key);
            }
            if (mergePattern.length() > 0) {
                mergePattern.append(", ");
            }
            mergePattern.append('`').append(key).append("`: row.`").append(key).append('`');
        }
        String pattern = mergePattern.length() == 0 ? "" : " {" + mergePattern + "}";
        StringBuilder cypher = new StringBuilder("UNWIND $pairs AS row MATCH (a:`")
                .append(fromLabel).append("` {`").append(fromKey).append("`: row.from}) MATCH (b:`")
                .append(toLabel).append("` {`").append(toKey).append("`: row.to}) MERGE (a)-[r:`")
                .append(relationType).append('`').append(pattern).append("]->(b)")
                // 行级属性只在 row 带 props 时追加；固定属性恒随后覆盖（批次标记不被行数据顶掉）
                .append(" SET r += coalesce(row.props, {}), r += $setProperties")
                // count(DISTINCT r)：同批多行映射同一条边时按边去重，避免计数虚高致批次校验失真
                .append(" RETURN count(DISTINCT r) AS matched");
        int matched = 0;
        try (Session session = driver.session()) {
            for (int start = 0; start < pairs.size(); start += WRITE_CHUNK_SIZE) {
                List<Map<String, Object>> chunk =
                        pairs.subList(start, Math.min(start + WRITE_CHUNK_SIZE, pairs.size()));
                Map<String, Object> params = new HashMap<>();
                params.put("pairs", chunk);
                params.put("setProperties", setProperties == null ? Collections.emptyMap() : setProperties);
                matched += session.run(cypher.toString(), params).single().get("matched").asInt();
            }
        }
        return matched;
    }

    @Override
    public long deleteRelationshipsWherePropertyNotEquals(String property, Object value) {
        return deleteLoop("MATCH ()-[r]->() WHERE r.`" + property + "` IS NOT NULL AND r.`" + property
                + "` <> $value WITH r LIMIT " + DELETE_CHUNK_SIZE
                + " DELETE r RETURN count(*) AS c", value);
    }

    @Override
    public List<Map<String, Object>> query(String cypher, Map<String, Object> params) {
        Map<String, Object> safeParams = params == null ? Collections.emptyMap() : params;
        List<Map<String, Object>> out = new ArrayList<>();
        try (Session session = driver.session()) {
            Result result = session.run(cypher, safeParams);
            while (result.hasNext()) {
                out.add(result.next().asMap());
            }
        }
        return out;
    }

    private long queryCount(String cypher, Object value) {
        try (Session session = driver.session()) {
            return session.run(cypher, Collections.singletonMap("value", value)).single().get("c").asLong();
        }
    }

    private long deleteLoop(String cypher, Object value) {
        long total = 0;
        while (true) {
            long deleted = queryCount(cypher, value);
            total += deleted;
            if (deleted == 0) {
                return total;
            }
        }
    }

    private void execute(String cypher) {
        try (Session session = driver.session()) {
            session.run(cypher).consume();
        }
    }
}