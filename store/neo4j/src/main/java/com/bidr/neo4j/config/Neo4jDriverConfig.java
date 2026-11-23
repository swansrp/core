package com.bidr.neo4j.config;

import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;

@Slf4j
@Configuration
public class Neo4jDriverConfig {

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "org.neo4j.driver", name = "uri")
    @ConditionalOnMissingBean(Driver.class)
    public Driver neo4jDriver(Neo4jProperties properties) {
        URI uri = URI.create(properties.getUri());
        log.info("初始化 Neo4j 驱动：{}", uri);
        return GraphDatabase.driver(uri, AuthTokens.basic(
                properties.getAuthentication().getUsername(), properties.getAuthentication().getPassword()));
    }
}