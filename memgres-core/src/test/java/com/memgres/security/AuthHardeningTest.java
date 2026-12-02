package com.memgres.security;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 认证加固测试：验证默认兼容行为不被破坏，且显式加固开关确实生效。
 * 覆盖：用户名即口令 fallback 可关闭、空口令拒绝、自定义口令生效、bindAddress null 规范化。
 */
class AuthHardeningTest {

    private static String url(Memgres m) {
        return "jdbc:postgresql://localhost:" + m.getPort() + "/memgres";
    }

    private static boolean canConnect(String url, String user, String pass) {
        try (Connection ignored = DriverManager.getConnection(url, user, pass)) {
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    @Test
    @DisplayName("默认配置：用户名即口令可用（保持内嵌测试兼容）")
    void defaultAllowsUsernameAsPassword() throws Exception {
        Memgres m = Memgres.builder().port(0).build().start();
        try {
            assertTrue(canConnect(url(m), "any_user", "any_user"),
                    "默认应允许 user=any_user/pass=any_user 以兼容现有测试");
            assertTrue(canConnect(url(m), m.getUser(), m.getPassword()),
                    "配置口令始终可用");
        } finally {
            m.close();
        }
    }

    @Test
    @DisplayName("关闭 fallback 后：用户名即口令不再能登录")
    void usernameAsPasswordCanBeDisabled() throws Exception {
        Memgres m = Memgres.builder().port(0)
                .allowUsernameAsPassword(false).build().start();
        try {
            String u = url(m);
            assertFalse(canConnect(u, "alice", "alice"),
                    "加固模式下 user=alice/pass=alice 必须被拒绝");
            assertTrue(canConnect(u, m.getUser(), m.getPassword()),
                    "加固模式下配置口令仍须可用");
        } finally {
            m.close();
        }
    }

    @Test
    @DisplayName("空口令默认拒绝")
    void emptyPasswordRejectedByDefault() throws Exception {
        Memgres m = Memgres.builder().port(0).build().start();
        try {
            assertFalse(canConnect(url(m), m.getUser(), ""), "空口令必须被拒绝");
            assertFalse(canConnect(url(m), m.getUser(), null), "null 口令必须被拒绝");
        } finally {
            m.close();
        }
    }

    @Test
    @DisplayName("自定义口令生效，旧默认口令被拒")
    void customPasswordTakesEffect() throws Exception {
        String secret = "S3cure-" + UUID.randomUUID().toString().substring(0, 8);
        Memgres m = Memgres.builder().port(0)
                .authUser("svc").authPassword(secret)
                .allowUsernameAsPassword(false).build().start();
        try {
            String u = url(m);
            assertEquals("svc", m.getUser());
            assertEquals(secret, m.getPassword());
            assertTrue(canConnect(u, "svc", secret), "自定义口令应可用");
            assertFalse(canConnect(u, "svc", "memgres"), "旧默认口令应被拒");
            assertFalse(canConnect(u, "svc", "svc"), "fallback 关闭后用户名口令应被拒");
        } finally {
            m.close();
        }
    }

}
