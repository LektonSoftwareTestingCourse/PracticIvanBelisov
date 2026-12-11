package com.processing.e2e.support;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Чтение состояния из PostgreSQL. Резервы, откаты и счётчики лимитов публичным API не отдаются,
 * а GET /api/notifications не фильтрует по карте, поэтому тест читает эти таблицы напрямую
 */
public final class Db {

    private static final String URL = "jdbc:postgresql://localhost:5432/smp_db";
    private static final String USER = "smp_user";
    private static final String PASSWORD = "smp_password";

    private Db() {
    }

    public static List<Reservation> reservations(String pan) {
        String sql = "SELECT rrn, reservation_amount, status FROM reservations WHERE pan = ? ORDER BY created_at";
        List<Reservation> result = new ArrayList<>();
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, pan);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(new Reservation(rows.getString("rrn"), rows.getBigDecimal("reservation_amount"),
                            rows.getString("status")));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }

    public static long rollbackCount(String pan) {
        return count("SELECT count(*) FROM reservation_rollbacks WHERE pan = ?", pan);
    }

    public static LimitUsage limitUsage(String pan) {
        String sql = "SELECT coalesce(sum(daily_amount), 0), coalesce(sum(monthly_amount), 0) FROM limit_usage WHERE pan = ?";
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, pan);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return new LimitUsage(rows.getBigDecimal(1), rows.getBigDecimal(2));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    public static long notificationCount(String eventType, String pan) {
        return count("SELECT count(*) FROM card_notifications WHERE event_type = ? AND payload ->> 'pan' = ?",
                eventType, pan);
    }

    private static long count(String sql, String... params) {
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setString(i + 1, params[i]);
            }
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(URL, USER, PASSWORD);
    }

    public record Reservation(String rrn, BigDecimal amount, String status) {
    }

    public record LimitUsage(BigDecimal daily, BigDecimal monthly) {
    }
}
