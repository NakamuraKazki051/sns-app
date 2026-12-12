package com.snsapp.api.auth;

import com.snsapp.api.ApiTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 別々の人が同時にログインしても、デッドロックで 500 にならない(性能テストで見つかった)。
 * 本当に並べて動かすので、テスト全体をトランザクションで包まない
 */
@SpringBootTest
@AutoConfigureMockMvc
class LoginConcurrencyTest extends ApiTestSupport {

    private static final int USERS = 8;
    private static final int ROUNDS = 5;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RefreshTokens refreshTokens;

    private final List<String> usernames = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        // ユーザーを消すと、リフレッシュトークンと端末の一覧も一緒に消える(ON DELETE CASCADE)
        usernames.forEach(name -> jdbc.update("delete from users where username = ?", name));
    }

    private String registerUser() throws Exception {
        String username = newUsername();
        mockMvc.perform(json(post("/api/auth/register"), registerParams(username)));
        usernames.add(username);
        return username;
    }

    @Test
    void manyPeopleCanLogInAtTheSameTime() throws Exception {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < USERS; i++) {
            names.add(registerUser());
        }
        ExecutorService pool = Executors.newFixedThreadPool(USERS);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                CountDownLatch ready = new CountDownLatch(1);
                List<Future<Integer>> results = new ArrayList<>();
                for (String name : names) {
                    results.add(pool.submit(() -> {
                        ready.await();
                        return perform(json(post("/api/auth/login"),
                                Map.of("email", name + "@example.com", "password", PASSWORD))).getResponse().getStatus();
                    }));
                }
                ready.countDown();
                for (Future<Integer> result : results) {
                    assertEquals(200, result.get());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theHourlyCleanUpRemovesOnlyExpiredLogins() throws Exception {
        String name = registerUser();
        perform(json(post("/api/auth/login"), Map.of("email", name + "@example.com", "password", PASSWORD)));
        String userId = jdbc.queryForObject("select id from users where username = ?", String.class, name);
        Timestamp past = Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS));
        jdbc.update("insert into user_sessions (id, user_id, token_version, created_at, last_used_at, expires_at)"
                + " select 'expired-session', id, token_version, ?, ?, ? from users where id = ?", past, past, past, userId);
        jdbc.update("insert into refresh_tokens (token_hash, session_id, user_id, token_version, expires_at)"
                + " select 'expired-token', 'expired-session', id, token_version, ? from users where id = ?", past, userId);

        refreshTokens.deleteExpired();

        assertEquals(1, jdbc.queryForObject("select count(*) from user_sessions where user_id = ?", Integer.class, userId));
        assertEquals(1, jdbc.queryForObject("select count(*) from refresh_tokens where user_id = ?", Integer.class, userId));
    }
}
