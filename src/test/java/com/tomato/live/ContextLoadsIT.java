package com.tomato.live;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfig.class)
class ContextLoadsIT {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    void contextLoadsWithFlywaySchemaAndRedisClient() {
        List<String> tables = jdbcTemplate.queryForList(
                """
                SELECT table_name
                FROM information_schema.tables
                WHERE table_schema = 'public'
                """,
                String.class
        );

        assertThat(tables).contains(
                "users",
                "restaurants",
                "riders",
                "orders",
                "dispatch_offers",
                "payment_events",
                "order_status_events",
                "support_delay_classifications"
        );

        redisTemplate.opsForValue().set("tomato:smoke", "ok");
        assertThat(redisTemplate.opsForValue().get("tomato:smoke")).isEqualTo("ok");
    }
}
