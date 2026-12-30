package com.fulfillment;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base class for integration tests running against shared singleton PostgreSQL 18
 * and Redis 8 containers via Testcontainers 2.x. Starting the containers once in
 * a static block ensures Spring's cached ApplicationContext always points to live
 * container ports across all integration test classes. Intentionally does NOT
 * apply {@code @Transactional} so concurrency tests observe real commits and row locks.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class IntegrationTestBase {

    @ServiceConnection
    public static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
        DockerImageName.parse("postgres:18-alpine")
    );

    @ServiceConnection(name = "redis")
    public static final GenericContainer<?> REDIS = new GenericContainer<>(
        DockerImageName.parse("redis:8-alpine")
    ).withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }
}
