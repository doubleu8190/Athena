package com.athena.config.typehandler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

class TypeHandlersTest {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

    @Test
    void jsonbTypeHandlers_roundTripAllHandlersAgainstRealPostgres() throws Exception {
        try (Connection connection = openPostgresConnection()) {
            if (connection == null) {
                return;
            }
            JsonbMapTypeHandler mapHandler = new JsonbMapTypeHandler();
            JsonbListTypeHandler listHandler = new JsonbListTypeHandler();
            JsonNodeTypeHandler nodeHandler = new JsonNodeTypeHandler();
            JsonbStringMapTypeHandler stringMapHandler = new JsonbStringMapTypeHandler();
            StringListJsonbTypeHandler stringListHandler = new StringListJsonbTypeHandler();

            String sql =
                    "SELECT ?::jsonb AS map_col, ?::jsonb AS list_col, "
                            + "?::jsonb AS str_map, ?::jsonb AS str_list, ?::jsonb AS node_col";
            JsonNode inputNode = JacksonConfig.sharedJsonMapper().readTree("{\"n\":true,\"tag\":\"pg\"}");

            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                mapHandler.setNonNullParameter(ps, 1, Map.of("k", "v", "count", 3), JdbcType.OTHER);
                listHandler.setNonNullParameter(ps, 2, List.of(1, 2), JdbcType.OTHER);
                stringMapHandler.setNonNullParameter(ps, 3, Map.of("p", "label"), JdbcType.OTHER);
                stringListHandler.setNonNullParameter(ps, 4, List.of("a", "b"), JdbcType.OTHER);
                nodeHandler.setNonNullParameter(ps, 5, inputNode, JdbcType.OTHER);

                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(mapHandler.getNullableResult(rs, "map_col"))
                            .containsEntry("k", "v")
                            .containsEntry("count", 3);
                    assertThat(mapHandler.getNullableResult(rs, 1))
                            .containsEntry("k", "v")
                            .containsEntry("count", 3);
                    assertThat(listHandler.getNullableResult(rs, 2)).containsExactly(1, 2);
                    assertThat(listHandler.getNullableResult(rs, "list_col")).containsExactly(1, 2);
                    assertThat(stringMapHandler.getNullableResult(rs, "str_map"))
                            .containsEntry("p", "label");
                    assertThat(stringListHandler.getNullableResult(rs, "str_list"))
                            .containsExactly("a", "b");
                    JsonNode decodedNode = nodeHandler.getNullableResult(rs, "node_col");
                    assertThat(decodedNode.get("n").asBoolean()).isTrue();
                    assertThat(decodedNode.get("tag").asText()).isEqualTo("pg");
                }
            }
        }
    }

    @Test
    void jsonbTypeHandlers_readCallableStatementResultFromRealPostgres() throws Exception {
        try (Connection connection = openPostgresConnection()) {
            if (connection == null) {
                return;
            }
            JsonNodeTypeHandler nodeHandler = new JsonNodeTypeHandler();
            JsonbMapTypeHandler mapHandler = new JsonbMapTypeHandler();

            try (CallableStatement cs =
                    connection.prepareCall("{ ? = call pg_catalog.concat('{\"n\":', 'true}') }")) {
                cs.registerOutParameter(1, Types.VARCHAR);
                cs.execute();
                JsonNode node = nodeHandler.getNullableResult(cs, 1);
                assertThat(node.get("n").asBoolean()).isTrue();
            }

            try (CallableStatement cs =
                    connection.prepareCall("{ ? = call pg_catalog.concat('{\"k\":', '\"v\"}') }")) {
                cs.registerOutParameter(1, Types.VARCHAR);
                cs.execute();
                assertThat(mapHandler.getNullableResult(cs, 1)).containsEntry("k", "v");
            }
        }
    }

    @Test
    void jsonbTypeHandlers_handleNullAndMalformedJsonFromRealPostgres() throws Exception {
        try (Connection connection = openPostgresConnection()) {
            if (connection == null) {
                return;
            }
            JsonbMapTypeHandler mapHandler = new JsonbMapTypeHandler();
            JsonbListTypeHandler listHandler = new JsonbListTypeHandler();
            JsonNodeTypeHandler nodeHandler = new JsonNodeTypeHandler();
            JsonbStringMapTypeHandler stringMapHandler = new JsonbStringMapTypeHandler();
            StringListJsonbTypeHandler stringListHandler = new StringListJsonbTypeHandler();

            try (PreparedStatement ps =
                            connection.prepareStatement(
                                    "SELECT NULL::jsonb AS null_col, '{broken'::text AS bad_col");
                    ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(mapHandler.getNullableResult(rs, "null_col")).isNull();
                assertThat(mapHandler.getNullableResult(rs, 1)).isNull();
                assertThat(listHandler.getNullableResult(rs, "null_col")).isNull();
                assertThat(nodeHandler.getNullableResult(rs, "null_col")).isNull();
                assertThat(stringMapHandler.getNullableResult(rs, "null_col")).isNull();
                assertThat(stringListHandler.getNullableResult(rs, "null_col")).isNull();

                assertThatThrownBy(() -> mapHandler.getNullableResult(rs, "bad_col"))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> nodeHandler.getNullableResult(rs, 2))
                        .isInstanceOf(SQLException.class);
            }
        }
    }

    private static Connection openPostgresConnection() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String url = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        Properties connectionProps = new Properties();
        connectionProps.setProperty("user", user);
        connectionProps.setProperty("password", pass);
        connectionProps.setProperty("connectTimeout", "2");
        connectionProps.setProperty("loginTimeout", "2");

        try {
            return DriverManager.getConnection(url, connectionProps);
        } catch (SQLException e) {
            if (isPostgresRequired()) {
                fail("PostgreSQL is required for integration tests (" + url + "): " + e.getMessage(), e);
            }
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return null;
        }
    }

    private static boolean isPostgresRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_POSTGRES_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_POSTGRES_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
