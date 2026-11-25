package com.bidr.neo4j.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 对应 org.neo4j.driver.uri / authentication.username / authentication.password。
 */
@Data
@Component
@ConfigurationProperties(prefix = "org.neo4j.driver")
public class Neo4jProperties {

    private String uri;
    private Authentication authentication = new Authentication();

    public boolean configured() {
        return uri != null && !uri.trim().isEmpty()
                && authentication != null
                && authentication.getPassword() != null && !authentication.getPassword().trim().isEmpty();
    }

    @Data
    public static class Authentication {
        private String username = "neo4j";
        private String password;
    }
}