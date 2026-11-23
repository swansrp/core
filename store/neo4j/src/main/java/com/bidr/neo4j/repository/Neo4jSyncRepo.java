package com.bidr.neo4j.repository;

import com.bidr.neo4j.repository.inf.Neo4jSyncRepoInf;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Session;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class Neo4jSyncRepo implements Neo4jSyncRepoInf {

    private static final int WRITE_CHUNK_SIZE = 2000;
    private static final int DELETE_CHUNK_SIZE = 5000;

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
        String labelClause = label == null || label.isBlank() ? "" : ":`" + label + "`";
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

    private long queryCount(String cypher, Object value) {
        try (Session session = driver.session()) {
            return session.run(cypher, Map.of("value", value)).single().get("c").asLong();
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